package mlogix.compiler.passes.typing

import arc.struct.IntSet
import arc.struct.ObjectMap
import arc.struct.Seq
import mlogix.compiler.ast.Expr
import mlogix.compiler.ast.Pattern
import mlogix.compiler.ast.Stmt
import mlogix.compiler.core.CompilerContext
import mlogix.compiler.core.SourceFile
import mlogix.compiler.core.span.Span
import mlogix.compiler.core.symbol.*
import mlogix.compiler.core.token.Token
import mlogix.compiler.core.token.TokenType
import mlogix.compiler.core.type.*
import mlogix.compiler.diagnostic.Diagnostic
import mlogix.compiler.diagnostic.Diagnostic.SemanticDiag
import mlogix.compiler.ir.ResolutionResult
import mlogix.compiler.passes.exhaustiveness.ExhaustivenessChecker
import mlogix.compiler.passes.exhaustiveness.MatchCoverage
import mlogix.compiler.passes.exhaustiveness.VariantInfo
import mlogix.util.I18N.bundle

/**
 * 类型推断：约束生成 + 惰性求解（HM 风格）。
 *
 * - **DefId 中心**：Resolver 已把每个 `Identifier` 解析为 [mlogix.compiler.core.symbol.DefId]，
 *   本 Pass 只通过 [SymbolTable]（Map<DefId, Symbol>）读写符号类型，绝不按名称查表。
 * - **sealed 类型**：所有类型比较用结构相等（`==`），类型变量为 [Type.Var]（Int 索引）。
 *
 * 一个项目 一次构造；一个文件 一次 [analyze]。
 */
class TypeInferencer(val context: CompilerContext) {
    private lateinit var sourceFile: SourceFile
    private lateinit var symbolTable: SymbolTable
    private lateinit var solver: TypeSolver
    private val constraints = Seq<Constraint>()

    /** 当前函数返回上下文栈：期望返回类型 + 函数声明位置（用于 return 不匹配报错的声明方 label） */
    private val returnContextStack = Seq<ReturnContext>(2)

    /** 类型变量 → 声明位置：形参类型变量登记其注解 span，供调用处报错的声明方 label 使用 */
    private val varDeclSpans = ObjectMap<Int, Span>()

    /**
     * 函数定义 → 形参声明信息（与形参**下标**一一对应）。
     *
     * 两处用途：
     * - 双向检查：把「注解类型 + 其来源」作为 [ExpectedType] 下推给实参（错误就地报在实参上）；
     * - 报错定位：类型不匹配时给出声明方 label（可下钻到 `Option<Int>` 的 `Int`）。
     *
     * 与 [varDeclSpans] 的区别：后者按类型变量索引登记（只有形参类型恰好是变量时才查得到），
     * 这里按下标登记，泛型函数里 `x: Option<T>` 这类非变量形参也能定位。
     */
    private val paramDecls = ObjectMap<DefId, Seq<TypeAnnotation>>()

    /** 泛型函数定义 → 它声明的类型参数变量：下推期望类型时要避开（跨调用点共享，下推会互相污染） */
    private val fnTypeParamVars = ObjectMap<DefId, Seq<Type.Var>>()

    /**
     * 泛型定义（枚举 / 泛型函数）→ 声明的类型参数名。
     * 供「显式类型实参数量不匹配」的 note 说明数量从哪来（`enum Option<T>` / `fn id<T>`）。
     */
    private val declaredTypeParamNames = ObjectMap<DefId, Seq<String>>()

    /** 枚举名 → 枚举符号（同文件）：穷尽性检查要按被匹配类型的名字反查变体表 */
    private val enumSymbols = ObjectMap<String, Symbol>()

    /** 结构体名 → 结构体符号（同文件）：成员（字段/方法）访问要按接收者类型反查成员表 */
    private val structSymbols = ObjectMap<String, Symbol>()

    /** 结构体定义 → 它声明的类型参数变量（按声明顺序）：把成员类型里的 `T` 代入为访问点的类型实参 */
    private val structTypeParamVars = ObjectMap<DefId, Seq<Type.Var>>()

    /** 本次 walk 收集到的 match 覆盖性检查输入（求解后统一检查） */
    private val matchCoverages = Seq<MatchCoverage>(4)

    /** 泛型函数登记表：walk 阶段登记，求解完成后统一重建 TypeScheme（见 [analyze] 末尾） */
    private val genericFns = Seq<GenericFnInfo>(4)

    /** 泛型参数嵌套栈：每帧 = 当前函数声明的类型参数变量；用于泛化时排除外层函数的类型参数 */
    private val typeParamStack = Seq<Seq<Type.Var>>(2)

    // ========== 执行类型推断 ==========
    /**
     * 一个文件 一次分析
     *
     * @param result Resolver 的输出（作用域树 + 符号表），其中 AST 标识符已带 defId
     * @param sourceFile 当前源文件位置映射
     */
    fun analyze(result: ResolutionResult, sourceFile: SourceFile) {
        this.sourceFile = sourceFile
        this.symbolTable = result.symbolTable

        // prepare solver
        solver = TypeSolver(context.diagHandler, sourceFile)
        constraints.clear()
        genericFns.clear()
        typeParamStack.clear()
        paramDecls.clear()
        fnTypeParamVars.clear()
        declaredTypeParamNames.clear()
        enumSymbols.clear()
        structSymbols.clear()
        structTypeParamVars.clear()
        matchCoverages.clear()

        // 内置 `Option<T>` 的变体类型需要一个新鲜类型变量，只有求解器能创建；
        // Resolver 只登记了枚举/变体的**结构**（见 `Resolver.registerBuiltinOption`），这里补类型。
        registerBuiltinOption(result)

        // walk AST and collect constraints
        analyzeStmt(result.ast)

        // solve collected constraints
        solver.solveEqualities(constraints)

        // 穷尽性/冗余检查：需要**求解后**的被匹配值类型，故放在求解之后。
        // 检查逻辑独立在 [ExhaustivenessChecker]（可用 variantsOf 单独喂数据测试）；
        // TODO: 等表达式类型落到 typed IR，移交 PassId.EXHAUSTIVENESS 的独立 pass。
        val checker = ExhaustivenessChecker(context)
        for (coverage in matchCoverages) checker.check(coverage)

        // 泛型函数：求解完成后，基于"已求解的 body"重新泛化。
        // 为什么需要这步：类型方案在 walk 阶段（函数体分析前）暂挂，此时求解器尚未合并任何约束；
        // 若直接使用暂挂的 body（如 `fn f<T>(x: T) { return x }` 的 Func([T], resultVar)），
        // 结果变量 resultVar 未量化、会被所有调用点共享，导致第二次调用类型冲突。
        // 求解后 body 中的 resultVar 已折叠为类型参数 T，泛化只量化真正自由的变量。
        for (info in genericFns) {
            val solvedBody = solver.read(info.symbol.type)
            val generalized = TypeScheme(info.declaredVars, solvedBody).generalize(info.envFreeVars)
            info.symbol.typeScheme = TypeScheme(mergeTypeVars(info.declaredVars, generalized.typeVars), solvedBody)
            info.symbol.type = solvedBody
        }

        // 把求解终态写回符号。
        //
        // walk 阶段写进符号的类型可能是**含未求解变量**的复合结构（`set b = Option.Some("aaa")`
        // 记下的是 `Option<Var(2)>`），终态只有求解器知道，所以这里对每个符号整体
        // [TypeSolver.read] 一次。旧实现只处理「类型本身恰好是变量」的符号，漏掉了复合类型：
        // `b` 的类型于是停在 `Option<Var(2)>`，而不是求解后的 `Option<Str>`。
        for (symbol in symbolTable.all()) {
            // 类型参数符号除外——它的类型必须保持为量化变量，供注解 `x: T` 引用
            if (symbol.values.get(Symbol.TYPE_PARAM_KEY) == true) continue
            // 符号类型仍是 Unknown 时，待求解的类型挂在 "inferred"（`set a` 之后 `a = ...`、
            // 未注解形参等写入该槽）；否则符号自身的类型就是权威来源
            val pending = symbol.values.get("inferred") as? Type
            val current = if (symbol.type == BuiltinType.Unknown && pending != null) pending else symbol.type
            if (current == BuiltinType.Unknown) continue
            // 求解终态仍是类型变量，表示该变量从未被约束（如 `set x = Option.None` 的载荷）：
            // 保持未定类型，交给后续 pass / 后续语句继续推断。
            val final = solver.read(current)
            if (final is Type.Var) continue
            symbol.type = final
            symbol.values.put("final", final)
        }
    }

    /**
     * 内置可空枚举 `Option<T> { Null, Some(T) }` 的类型登记（D26 / R16）。
     *
     * 与 [analyzeEnumStmt] 做的是同一件事，只是没有 AST 可走：Resolver 已把枚举符号、
     * 变体表与变体符号登记好（结构），这里补上类型：
     * - 枚举类型 `Option<α>`；
     * - `Null` 是单元变体，类型就是 `Option<α>`；
     * - `Some` 是 `(α) -> Option<α>`，类型方案量化 `α`，每个访问点实例化成独立的变量
     *   （`Option.Some(1)` 与 `Option.Some("s")` 互不污染）。
     *
     * 同时登记进 [enumSymbols]，让穷尽性检查能按名字 `Option` 反查变体表。
     * 用户自己再写 `enum Option` 会在 Resolver 报重复定义（prelude 已经有它）。
     */
    private fun registerBuiltinOption(result: ResolutionResult) {
        val optionDefId = result.rootScope.lookup(BuiltinType.Option.name) ?: return
        val optionSymbol = symbolTable.get(optionDefId) ?: return

        val payloadVar = solver.freshVar()
        val optionType = BuiltinType.optionOf(payloadVar)
        optionSymbol.type = optionType
        enumSymbols.put(optionSymbol.name, optionSymbol)
        // 诊断用：`Option<Int, Str>` 的 note 要能说明它声明了 1 个类型参数 `T`
        declaredTypeParamNames.put(optionSymbol.id, Seq.with("T"))

        val variants = optionSymbol.values.get(Symbol.ENUM_VARIANTS_KEY) as? EnumVariants ?: return
        for (variantName in variants.names()) {
            val variantSymbol = variants.get(variantName)?.let { symbolTable.get(it) } ?: continue
            val isPayloadVariant = variantName == BuiltinType.OPTION_SOME_VARIANT
            val payloadTypes = Seq<Type>(1)
            if (isPayloadVariant) payloadTypes.add(payloadVar)
            val variantType: Type =
                if (payloadTypes.isEmpty) optionType else Type.Func(payloadTypes, optionType)
            val payloadNames = Seq<String>(payloadTypes.size)
            for (i in 0 until payloadTypes.size) payloadNames.add("")
            val payloadOrigins = Seq<TypeOrigin>(payloadTypes.size)

            variantSymbol.type = variantType
            variantSymbol.typeScheme = TypeScheme(Seq.with(payloadVar), variantType)
            variantSymbol.values.put(Symbol.VARIANT_PAYLOAD_KEY, VariantPayload(payloadNames, payloadOrigins))
        }
    }

    /**
     * `set` 声明：推断初值、做符号类型快速传播，并把**类型注解**接进约束。
     *
     * 此前注解既不转类型也不参与检查（见旧 TODO），于是 `set a : Int = "s"`、
     * `set a : Option<Int> = Option.Some("s")`、`set a : Array<Int> = {"x"}` 全部静默通过。
     * 现在注解就是变量的声明方类型：
     * - `set a : T = 初值` → 期望类型 `T` 下推给初值表达式（双向检查），
     *   错误就地报在写出错误值的子表达式上（`{"x"}` 里报 `"x"`）；
     * - `set a : T`（无初值）→ 变量类型即 T，后续 `a = ...` 按 T 检查。
     *
     * 注解只支持单一枚举值；`set a : Int | Str` 这类多枚举值仍由 [annotationToType] 报 union-not-supported。
     */
    private fun analyzeSetVarStmt(stmt: Stmt.SetVar) {
        val typeAnnotation = stmt.`var` as? Expr.TypeAnnotation
        val declared = typeAnnotation?.let { TypeAnnotation(annotationToType(it), annotationToOrigin(it)) }
        val symbol = unwrapIdentifier(stmt.`var`)?.defId?.let { symbolTable.get(it) }

        val assign = stmt.assign
        if (assign == null) {
            // `set a`：符号保持 Unknown；有注解则以注解为准
            if (declared != null && symbol != null) symbol.type = declared.type
            return
        }

        // 与 Assign 相同的推断，但每个表达式只推断一次并做符号类型快速传播：
        // 递归 analyzeStmt(assign) 会让同一 RHS 被推断两次、其上的错误重复上报。
        val lr = inferExpr(assign.`var`)
        constraints.addAll(lr.constraints)
        val valueR = inferExpr(assign.value, declared?.let { ExpectedType(it.type, it.origin) })
        constraints.addAll(valueR.constraints)

        if (symbol == null) return

        // 变量的权威类型：有注解以注解为准，否则以初值推断出的类型为准。它可能含尚未求解的
        // 类型变量（`set b = Option.Some("aaa")` 得到 `Option<Var(2)>`），所以登记进 "inferred"，
        // 求解后由 [analyze] 末尾的写回阶段读出终态（`Option<Str>`）。
        // 必须在这里覆盖 "inferred"：上面推断**声明左侧标识符**时已在同一槽留下一个只代表
        // 「该变量自身」的占位变量，它与初值/注解没有任何约束相连——留着会让写回阶段读到它，
        // 误判成「该变量仍未解出」而跳过 symbol.type。
        val authoritative = declared?.type ?: valueR.type
        if (authoritative != BuiltinType.Unknown) symbol.values.put("inferred", authoritative)

        if (declared != null) {
            // 初值已就地消费期望类型（字面量/数组字面量/变体构造器）时跳过，避免重复报错。
            // 使用方=初值类型（label 在初值处），声明方=注解类型（label 在注解处，可下钻到 `Int`）。
            if (!valueR.expectedHandled) {
                constraints.add(
                    Constraint.Equal(
                        valueR.type,
                        declared.type,
                        assign.value.span,
                        declared.origin?.span,
                        valueR.origin,
                        declared.origin,
                    )
                )
            }
            // 变量类型以注解为准，后续语句直接按注解类型检查
            symbol.type = declared.type
        } else if (valueR.type != BuiltinType.Unknown) {
            // 快速传播：后续语句读取该变量时能直接看到（推断出的）类型
            // （如 `set a = 1; set b = a` 中 b 能看到 a 已是 Int）
            symbol.type = valueR.type
        }
    }

    // ========== 模式（match 分支） ==========

    /**
     * 模式与被匹配类型的一致性检查（双向检查的「模式侧」）：
     * - `_`：什么都不绑定；
     * - 绑定：把被匹配类型直接写进新符号（绑定必然匹配，不产生约束）；
     * - `null`：匹配 `Option.Null`，要求被匹配类型是 `Option<α>`（α 新鲜，由被匹配值约束）；
     * - 变体模式：变体所属枚举必须等于被匹配类型（`match 1 { Option.Null -> }` 在此报错），
     *   载荷数量必须相符，载荷模式递归检查（声明方 label 用载荷字段的位置与来源）。
     */
    private fun checkPattern(pattern: Pattern, expected: ExpectedType, declSpan: Span?) {
        when (pattern) {
            is Pattern.Wildcard -> Unit

            is Pattern.Null -> {
                // `null` 是 `Option.Null` 的惯用拼写：约束被匹配值必须是 `Option<α>`。
                // 于是 `match 1 { null => }` 会被类型检查挡住，而不是静默不匹配。
                constraints.add(
                    Constraint.Equal(
                        BuiltinType.optionOf(solver.freshVar()),
                        expected.type,
                        pattern.span,
                        declSpan,
                        null,
                        expected.origin,
                    )
                )
            }

            is Pattern.Binding -> {
                pattern.name.defId?.let { defId ->
                    symbolTable.get(defId)?.let { symbol -> symbol.type = expected.type }
                }
            }

            is Pattern.Variant -> {
                val variant = (pattern.path.field as? Expr.Identifier)?.defId?.let { symbolTable.get(it) }
                if (variant == null || variant.values.get(Symbol.ENUM_VARIANT_KEY) != true) {
                    // Resolver 已报错（没有这个变体 / 枚举名写错）：静默跳过，避免级联
                    return
                }
                val constructor = instantiateVariant(variant, pattern.path, null)
                val payloadTypes = (constructor as? Type.Func)?.params ?: Seq<Type>(0)
                val enumType = (constructor as? Type.Func)?.result ?: constructor
                constraints.add(
                    Constraint.Equal(enumType, expected.type, pattern.path.span, declSpan, null, expected.origin)
                )

                val payload = variant.values.get(Symbol.VARIANT_PAYLOAD_KEY) as? VariantPayload
                if (payloadTypes.size != pattern.args.size) {
                    error(
                        bundle.format("diag.pattern-payload-count", variant.name, payloadTypes.size, pattern.args.size)
                    ).label(
                        pattern,
                        bundle.format("diag.pattern-payload-count.help", variant.name, payload?.namesText() ?: ""),
                    )
                }
                for ((i, arg) in pattern.args.withIndex()) {
                    if (i < payloadTypes.size) {
                        checkPattern(arg, ExpectedType(payloadTypes.get(i), payload?.originAt(i)), payload?.spanOf(i))
                    }
                }
            }
        }
    }

    /**
     * 某个类型的构造器集合（枚举变体 + 已按类型实参代入的载荷类型）；不是已知枚举时返回 null。
     *
     * 穷尽性检查据此判定：非枚举类型（整数/字符串/未求解变量）构造器未知 → 不做穷尽判定。
     */
    private fun variantsOf(type: Type): Seq<VariantInfo>? {
        val solved = solver.read(type)
        val con = when (solved) {
            is Type.App -> solved.con
            is Type.Con -> solved
            else -> return null
        }
        val enumSymbol = enumSymbols.get(con.name) ?: return null
        val variants = enumSymbol.values.get(Symbol.ENUM_VARIANTS_KEY) as? EnumVariants ?: return null
        val args = (solved as? Type.App)?.args ?: Seq<Type>(0)

        val names = variants.names()
        val infos = Seq<VariantInfo>(names.size)
        for (name in names) {
            val variantSymbol = variants.get(name)?.let { symbolTable.get(it) } ?: continue
            val constructor = variantSymbol.typeScheme.instantiateWith(args) { solver.freshVar() }
            val payloadTypes = (constructor as? Type.Func)?.params ?: Seq<Type>(0)
            infos.add(VariantInfo(name, payloadTypes))
        }
        return infos
    }

    private fun analyzeStmt(stmt: Stmt?) {
        if (stmt == null) return
        when (stmt) {
            is Stmt.Program -> {
                // program: process each top-level statement
                for (s in stmt.stmts) analyzeStmt(s)
            }

            is Stmt.Use -> {
                // imports / use ignored by current analyzer
            }

            is Stmt.Block -> {
                for (s in stmt.stmts) analyzeStmt(s)
            }

            is Stmt.ExprStmt -> {
                val expr = inferExpr(stmt.expr)
                constraints.addAll(expr.constraints)
            }

            is Stmt.If -> {
                val cond = inferExpr(stmt.condition)
                constraints.addAll(cond.constraints)
                constraints.add(Constraint.Equal(cond.type, BuiltinType.Bool, stmt.condition.span))
                analyzeStmt(stmt.thenBranch)
                analyzeStmt(stmt.elseBranch)
            }

            is Stmt.Match -> {
                val scrutinee = inferExpr(stmt.scrutinee)
                constraints.addAll(scrutinee.constraints)

                stmt.branches?.let { branches ->
                    val arms = Seq<Pattern>(branches.size)
                    val expected = ExpectedType(scrutinee.type, scrutinee.origin)
                    for ((_, pattern, body) in branches) {
                        checkPattern(pattern, expected, stmt.scrutinee.span)
                        arms.add(pattern)
                        analyzeStmt(body)
                    }
                    // 穷尽性/冗余检查需要**求解后**的被匹配类型，故登记待求解后统一检查
                    // （TODO: 表达式类型落到 typed IR 之后，移交 PassId.EXHAUSTIVENESS 独立 pass）
                    matchCoverages.add(
                        MatchCoverage(
                            stmt.span,
                            stmt.scrutinee.span,
                            scrutinee.type,
                            arms,
                            ::variantsOf,
                            { type -> solver.read(type) },
                        )
                    )
                }
            }

            is Stmt.For -> {
                // flag 是循环标签，不是变量，不推断
                stmt.varDecl?.let { val r = inferExpr(it); constraints.addAll(r.constraints) }
                stmt.expr?.let { val r = inferExpr(it); constraints.addAll(r.constraints) }
                analyzeStmt(stmt.body)
            }

            is Stmt.While -> {
                // flag 是循环标签，不推断
                val cond = inferExpr(stmt.expr)
                constraints.addAll(cond.constraints)
                constraints.add(Constraint.Equal(cond.type, BuiltinType.Bool, stmt.expr.span))
                analyzeStmt(stmt.body)
            }

            is Stmt.Break, is Stmt.Continue -> {
                // nothing
            }

            is Stmt.Fn -> {
                analyzeFnStmt(stmt)
            }

            is Stmt.Return -> {
                if (returnContextStack.isEmpty) {
                    stmt.expr?.let { val r = inferExpr(it); constraints.addAll(r.constraints) }
                    return
                }
                val context = returnContextStack.peek()
                // 返回类型可下推时（注解不含本函数自己的类型参数）把期望类型交给返回值推断，
                // 错误就地报在返回表达式上（如 `return Option.Some("s")` 报在 `"s"`）
                val exprR = stmt.expr?.let { inferExpr(it, context.push) }
                exprR?.let { constraints.addAll(it.constraints) }
                if (exprR == null || !exprR.expectedHandled) {
                    // 落空返回（`return` 不带值）没有可推断的类型：交给上下文约束去比较，
                    // 别用某个具体类型占位（`Null` 已删除，`Option<α>` 会把落空返回误判成"可选值"）。
                    val returnType = exprR?.type ?: BuiltinType.Unknown
                    // t1=实际返回类型(使用方)，t2=函数声明返回类型(声明方)，
                    // declPos=返回类型注解处（无注解时为函数名位置）
                    constraints.add(
                        Constraint.Equal(
                            returnType,
                            context.expected,
                            stmt.span,
                            context.declSpan,
                            exprR?.origin,
                            context.expectedOrigin,
                        )
                    )
                }
            }

            is Stmt.Assign -> {
                // analyze both sides
                val lr = inferExpr(stmt.`var`)
                constraints.addAll(lr.constraints)
                val valueR = inferExpr(stmt.value)
                constraints.addAll(valueR.constraints)

                // if left side is a simple identifier, enforce/collect type constraints
                val lhsIdent = unwrapIdentifier(stmt.`var`)
                if (lhsIdent != null) {
                    val defId = lhsIdent.defId
                    if (defId != null) {
                        val symbol = symbolTable.get(defId)
                        if (symbol != null) {
                            // derive a left-side type; if unknown, create a fresh type variable
                            var leftType: Type = symbol.type
                            if (leftType == BuiltinType.Unknown) {
                                leftType = solver.freshVar()
                                symbol.values.put("inferred", leftType)
                            }
                            // 使用方=实际 RHS 类型（label 于 RHS 处），声明方=变量声明类型（label 于符号声明处）
                            constraints.add(Constraint.Equal(valueR.type, leftType, stmt.value.span, symbol.span))
                        }
                    }
                }
                // TODO non-identifier LHS (e.g. indexing, field access): subexpressions already analyzed above.
            }

            is Stmt.SetVar -> {
                analyzeSetVarStmt(stmt)
            }

            is Stmt.Enum -> {
                analyzeEnumStmt(stmt)
            }

            is Stmt.Struct -> {
                analyzeStructStmt(stmt)
            }

            else -> {
                // unhandled statement kinds
            }
        }
    }

    /**
     * 返回值声明（`stmt.results`）→ 声明方信息（类型 + 来源树 + 声明 span）；没有声明时返回 null。
     *
     * 语法与建模的对应关系（返回值声明在解析期已被展平成 [Stmt.Fn.results] 的元素列表）：
     * - 具名结果 `-> r : Int`：元素是 [Expr.TypeAnnotation]，类型取冒号后的类型表达式（`r` 只是结果名，
     *   不参与类型构造）；
     * - 裸写结果 `-> Int`、`-> T`、`-> Array<Int>`：元素本身就是类型表达式（`?` 由解析期合成为
     *   `Null` 标识符，走同一条路）；
     * - **多个结果**（`-> Int, Str`、`-> a: Int, b: Str`）：类型是 [Type.TupleType]，
     *   分量按声明顺序对应。名字**不进入类型**——元组是结构化类型，跨函数同构即相等；
     *   名字只作为声明信息（诊断定位、将来的解构/按名返回），因此不产生无法标注的匿名具名类型。
     *
     * 来源树按 [TypeOrigin] 的下标约定与类型同构：单结果是该结果类型表达式的来源，
     * 多结果是以整段声明为根、各分量为子项的来源树，于是元素级失配能下钻到出错的那个结果上。
     */
    private fun resultDeclarationOf(stmt: Stmt.Fn): ResultDeclaration? {
        val results = stmt.results ?: return null
        if (results.isEmpty) return null

        val types = Seq<Type>(results.size)
        val origins = Seq<TypeOrigin>(results.size)
        for (result in results) {
            if (result is Expr.TypeAnnotation) {
                // 具名结果：类型是冒号后的类型表达式（多个枚举值由 annotationToType 报「暂不支持」）
                types.add(annotationToType(result))
                origins.add(annotationToOrigin(result))
            } else {
                // 裸写结果：整个表达式就是类型表达式
                types.add(variantToType(result))
                origins.add(variantToOrigin(result))
            }
        }

        if (types.size == 1) {
            return ResultDeclaration(types.get(0), origins.get(0), results.get(0).span)
        }
        // 多结果：声明 span 覆盖整段（`Int, Str`），来源树按分量同序
        val span = Span.between(results.get(0), results.get(results.size - 1))
        return ResultDeclaration(Type.TupleType(types), TypeOrigin(span, origins), span)
    }

    /**
     * 函数声明：为函数符号构造 [Type.Func]，绑定形参类型，分析函数体。
     *
     * 泛型形参（`fn foo<T, E>`）：
     * - 每个类型参数分配一个 fresh 类型变量，写入类型参数符号（注解 `x: T` 经符号查得该变量）；
     * - **泛型函数签名直接使用注解类型**（`x: T` → 形参类型就是 T 的变量），不引入中间变量，
     *   保证按调用点实例化时 T 被正确替换、不跨调用点共享；
     * - 暂挂 TypeScheme 时把签名中全部自由变量（类型参数 + 未注解形参/返回值变量）一并量化，
     *   供函数体递归调用实例化；求解完成后在 [analyze] 末尾基于已求解的 body 重新泛化。
     *
     * 非泛型函数维持既有行为：形参为 fresh 变量 + Equal(注解) 约束（调用处声明方 label 定位依赖它）。
     *
     * 形参/返回值类型注解的职责分工：
     * - Resolver 已把注解中的类型名解析为 [DefId]（填在 [Expr.Identifier.defId]）；
     * - 本方法只做「已解析注解表达式 → [Type]」的转换（[annotationToType]）；
     * - [TypeSolver] 只负责求解，不做名字解析、不做类型构造。
     */
    private fun analyzeFnStmt(stmt: Stmt.Fn) {
        val fnSymbol = stmt.defId?.let { symbolTable.get(it) }
        if (fnSymbol == null) {
            // 无名函数或解析失败：仍尝试分析函数体
            analyzeStmt(stmt.body)
            return
        }

        val typeParams = stmt.typeParams
        val isGeneric = typeParams != null && !typeParams.isEmpty

        // 泛型形参：每个类型参数分配 fresh 变量并写入类型参数符号。
        // 声明处嵌套 `E<U>`（高阶类型）已在 Resolver 报错，这里按声明顺序只绑定头部名字。
        val typeParamVars = Seq<Type.Var>(typeParams?.size ?: 0)
        if (typeParams != null && isGeneric) {
            // 登记类型参数名，供「显式类型实参数量不匹配」的 note 指向声明处
            declaredTypeParamNames.put(fnSymbol.id, typeParamNamesOf(typeParams))
            for (typeParam in typeParams) {
                val v = solver.freshVar()
                typeParamVars.add(v)
                // 类型参数自身的声明位置也登记，供调用处报错的声明方 label 使用
                varDeclSpans.put(v.index, typeParam.span)
                typeParam.defId?.let { defId ->
                    symbolTable.get(defId)?.let { paramSymbol -> paramSymbol.type = v }
                }
            }
        }

        // 形参类型（形参声明信息与下标一一对应：注解类型 + 来源，供期望类型下推与声明方 label）
        val paramTypes = Seq<Type>(8)
        val paramDeclInfo = Seq<TypeAnnotation>(stmt.params?.size ?: 0)
        stmt.params?.let { params ->
            for (p in params) {
                if (p is Expr.TypeAnnotation) {
                    val declType = annotationToType(p)
                    paramDeclInfo.add(TypeAnnotation(declType, annotationToOrigin(p)))
                    if (isGeneric) {
                        // 泛型函数：注解类型直接作为形参类型（`x: T` → T 的变量）
                        paramTypes.add(declType)
                        registerVarSpan(declType, p.span)
                    } else {
                        // 非泛型：tv + Equal(变量, 注解类型) 约束（维持既有行为）
                        val tv = solver.freshVar()
                        paramTypes.add(tv)
                        val useSpan = unwrapIdentifier(p)?.span ?: p.span
                        // 登记：该类型变量的声明位置 = 形参注解整体 span（调用处报错的声明方 label 用）
                        varDeclSpans.put(tv.index, p.span)
                        // t1=形参实际类型(使用方)，t2=注解声明的类型(声明方)
                        constraints.add(Constraint.Equal(tv, declType, useSpan, p.span))
                    }
                } else {
                    // 无注解：fresh 变量（泛型函数中它会并入暂挂 scheme 的 typeVars）
                    paramTypes.add(solver.freshVar())
                    paramDeclInfo.add(TypeAnnotation.None)
                }
            }
        }
        // 形参声明按下标登记（不像 varDeclSpans 那样按类型变量索引：泛型函数的形参类型可能不是变量）
        if (!paramDeclInfo.isEmpty) paramDecls.put(fnSymbol.id, paramDeclInfo)
        if (isGeneric) fnTypeParamVars.put(fnSymbol.id, typeParamVars)

        // 返回值类型：无声明 → fresh 变量；有声明 → 声明类型（泛型直接用、非泛型加 Equal 约束）。
        // 多返回值按**元组**建模（`-> Int, Str` ≡ `(Int, Str)`），声明信息见 [resultDeclarationOf]。
        var resultType: Type = solver.freshVar()
        var resultOrigin: TypeOrigin? = null
        // 返回值也可下推期望类型（`return Option.Some("s")` 对 `-> r : Option<Int>`），
        // 但注解含本函数自己的类型参数时不下推（那些变量跨调用点共享）
        var resultPush: ExpectedType? = null
        // 返回类型不匹配时的声明方 label：有声明就指声明本身（`-> r : Int` 的 `r : Int`），
        // 否则退回函数名位置（那里是函数的声明处）
        var resultDeclSpan: Span = stmt.name?.span ?: stmt.span
        val declaredResult = resultDeclarationOf(stmt)
        if (declaredResult != null) {
            resultOrigin = declaredResult.origin
            resultDeclSpan = declaredResult.span
            if (!isGeneric || !mentionsAnyVar(declaredResult.type, typeParamVars)) {
                resultPush = ExpectedType(declaredResult.type, declaredResult.origin)
            }
            if (isGeneric) {
                resultType = declaredResult.type
                registerVarSpan(declaredResult.type, declaredResult.span)
            } else {
                constraints.add(
                    Constraint.Equal(resultType, declaredResult.type, declaredResult.span, declaredResult.span)
                )
            }
        }

        fnSymbol.type = Type.Func(paramTypes, resultType)

        // 泛型函数：暂挂 scheme（供递归调用实例化），并登记到 genericFns，
        // 求解完成后统一重建为"已泛化的 scheme"（见 analyze() 末尾）。
        if (isGeneric) {
            val quantified = mergeTypeVars(
                typeParamVars,
                signatureFreeVars(fnSymbol.type, typeParamVars),
            )
            fnSymbol.typeScheme = TypeScheme(quantified, fnSymbol.type)
            fnSymbol.values.put(Symbol.TYPE_PARAM_COUNT_KEY, typeParamVars.size)
            genericFns.add(GenericFnInfo(fnSymbol, typeParamVars, envFreeVars()))
            typeParamStack.add(typeParamVars)
        }

        // analyze body with parameters bound
        returnContextStack.add(ReturnContext(resultType, resultDeclSpan, resultOrigin, resultPush))
        stmt.params?.let { params ->
            for ((i, p) in params.withIndex()) {
                val ident = unwrapIdentifier(p)
                ident?.defId?.let { defId ->
                    symbolTable.get(defId)?.let { paramSymbol ->
                        paramSymbol.type = paramTypes.get(i)
                    }
                }
            }
        }
        analyzeStmt(stmt.body)
        // pop return context
        returnContextStack.pop()

        if (isGeneric) typeParamStack.pop()
    }

    /**
     * 若 [type] 是类型变量，把其声明位置登记到 [varDeclSpans]（调用处报错的声明方 label 用）。
     */
    private fun registerVarSpan(type: Type, span: Span) {
        if (type is Type.Var) varDeclSpans.put(type.index, span)
    }

    /**
     * 枚举声明：为枚举类型分配类型参数变量，并把每个变体登记为「构造器」类型方案。
     *
     * - 单元变体 `Red` → 类型就是枚举类型（`Color`），它本身就是值；
     * - 元组/结构体变体 `Rgb(Num, Num, Num)` → `(Num, Num, Num) -> Color`，
     *   于是 `Color.Rgb` 是函数值、`Color.Rgb(1.0, 2.0, 3.0)` 是 `Color` 值；
     * - 类型方案 `∀T. (T) -> Option<T>` 让每个访问点实例化出独立的类型变量（多态，
     *   与泛型函数同机制），因此 `Option.Some(1)` 与 `Option.Some("s")` 互不干扰。
     */
    private fun analyzeEnumStmt(stmt: Stmt.Enum) {
        val enumSymbol = stmt.defId?.let { symbolTable.get(it) } ?: return

        // 泛型形参：每个类型参数分配 fresh 变量并写入类型参数符号（与泛型函数一致）
        val typeParams = stmt.typeParams
        val typeParamVars = Seq<Type.Var>(typeParams?.size ?: 0)
        if (typeParams != null) {
            // 登记类型参数名，供「显式类型实参数量不匹配」的 note 指向声明处
            declaredTypeParamNames.put(enumSymbol.id, typeParamNamesOf(typeParams))
            for (typeParam in typeParams) {
                val v = solver.freshVar()
                typeParamVars.add(v)
                varDeclSpans.put(v.index, typeParam.span)
                typeParam.defId?.let { defId ->
                    symbolTable.get(defId)?.let { paramSymbol -> paramSymbol.type = v }
                }
            }
        }

        val enumType: Type
        if (typeParamVars.isEmpty) {
            enumType = Type.Con(enumSymbol.name)
        } else {
            val args = Seq<Type>(typeParamVars.size)
            for (v in typeParamVars) args.add(v)
            enumType = Type.App(Type.Con(enumSymbol.name), args)
        }
        enumSymbol.type = enumType
        // 登记枚举名 → 符号：穷尽性检查按被匹配类型的名字反查变体表
        enumSymbols.put(enumSymbol.name, enumSymbol)

        for (variant in stmt.variants) {
            val variantSymbol = variant.name.defId?.let { symbolTable.get(it) } ?: continue
            val fields = stmt.fieldsOf(variant)
            val payloadTypes = Seq<Type>(fields.size)
            val payloadNames = Seq<String>(fields.size)
            val payloadOrigins = Seq<TypeOrigin>(fields.size)
            for (field in fields) {
                payloadTypes.add(variantFieldToType(field))
                payloadNames.add(variantFieldNameOf(field))
                payloadOrigins.add(variantFieldOrigin(field))
            }

            val variantType: Type =
                if (payloadTypes.isEmpty) enumType else Type.Func(payloadTypes, enumType)

            variantSymbol.type = variantType
            // 类型方案：量化的类型参数在每个访问点实例化为 fresh 变量
            variantSymbol.typeScheme = TypeScheme(typeParamVars, variantType)
            variantSymbol.values.put(Symbol.VARIANT_PAYLOAD_KEY, VariantPayload(payloadNames, payloadOrigins))
        }
    }

    /**
     * 结构体声明：登记结构体类型（`Con` / `App`）、构造器类型方案，并逐个字段建立类型。
     *
     * - **类型**：非泛型 `Point` → [Type.Con]；泛型 `Wrapper<T>` → [Type.App]（与泛型枚举一致）；
     * - **字段类型**：有注解用注解类型；只有默认值时由默认值推断（`struct Point { x = 0 }`
     *   的 `x` 是 `Int`）；两者都缺时 Parser 已报错，这里留 [BuiltinType.Dummy] 抑制级联；
     * - **构造器**：`构造器类型 = (字段类型...) -> 结构体类型`，字段有默认值时该位可省略
     *   （检查发生在调用点，见 [inferStructCall]）；类型方案量化声明的类型参数，
     *   于是 `Wrapper(1)` 与 `Wrapper("s")` 各自实例化、互不污染（与泛型枚举同机制）；
     * - **方法**：类型为 `(接收者, 形参...) -> 结果`（接收者由 Resolver 放在形参首位），
     *   类型方案量化结构体声明的类型参数 + 方法自己的类型参数，调用点实例化。
     */
    private fun analyzeStructStmt(stmt: Stmt.Struct) {
        val structSymbol = stmt.defId?.let { symbolTable.get(it) } ?: return

        // 泛型形参：每个类型参数分配 fresh 变量并写入类型参数符号（与泛型枚举一致）。
        // 字段类型注解里的 `T` 经符号查得该变量，因此字段类型天然带 T。
        val typeParams = stmt.typeParams
        val typeParamVars = Seq<Type.Var>(typeParams?.size ?: 0)
        if (typeParams != null) {
            declaredTypeParamNames.put(structSymbol.id, typeParamNamesOf(typeParams))
            for (typeParam in typeParams) {
                val v = solver.freshVar()
                typeParamVars.add(v)
                varDeclSpans.put(v.index, typeParam.span)
                typeParam.defId?.let { defId ->
                    symbolTable.get(defId)?.let { paramSymbol -> paramSymbol.type = v }
                }
            }
        }
        structTypeParamVars.put(structSymbol.id, typeParamVars)

        val structType: Type = if (typeParamVars.isEmpty) {
            Type.Con(structSymbol.name)
        } else {
            val args = Seq<Type>(typeParamVars.size)
            for (v in typeParamVars) args.add(v)
            Type.App(Type.Con(structSymbol.name), args)
        }
        structSymbol.type = structType
        structSymbols.put(structSymbol.name, structSymbol)

        // 字段：声明信息（名字/DefId/位置/来源）由 Resolver 备好，这里只填类型
        val declaredTable = structSymbol.values.get(Symbol.STRUCT_FIELD_TABLE_KEY) as? StructFieldTable
        val fieldTypes = Seq<Type>(stmt.fields.size)
        val fieldDefaults = Seq<Expr?>(stmt.fields.size)
        val fieldSpans = Seq<Span>(stmt.fields.size)
        val fieldOrigins = Seq<TypeOrigin>(stmt.fields.size)
        for (field in stmt.fields) {
            val (fieldType, fieldOrigin) = analyzeStructField(field)
            fieldTypes.add(fieldType)
            fieldDefaults.add(field.default)
            fieldSpans.add(field.name.span)
            fieldOrigins.add(fieldOrigin)
            field.defId?.let { defId -> symbolTable.get(defId)?.let { it.type = fieldType } }
        }
        structSymbol.values.put(
            Symbol.STRUCT_FIELD_TABLE_KEY,
            StructFieldTable(
                declaredTable?.names ?: Seq(0),
                declaredTable?.defIds ?: Seq(0),
                fieldSpans,
                fieldOrigins,
            ),
        )
        structSymbol.values.put(Symbol.STRUCT_FIELD_TYPES_KEY, StructFieldTypes(fieldTypes, fieldDefaults))

        val constructorType: Type =
            if (fieldTypes.isEmpty) structType else Type.Func(fieldTypes, structType)
        structSymbol.typeScheme = TypeScheme(typeParamVars, constructorType)
        // 类型方案按调用点实例化：声明了几个类型参数就量化几个
        // （`Wrapper(1)` / `Wrapper("s")` 各自实例化，互不污染）
        structSymbol.values.put(Symbol.TYPE_PARAM_COUNT_KEY, typeParamVars.size)
        // 构造器标记：值位置读结构体名时构造器（`set f = Point` 的 `f` 是函数），
        // 而不是结构体本身。**不能**只看类型方案是否量化了变量——非泛型结构体的方案
        // 也可能量化（字段类型含结构体自己声明的 `T` 时），那会把结构体名误判成函数值
        structSymbol.values.put(Symbol.STRUCT_CONSTRUCTOR_KEY, true)

        // 方法：左值（符号）已由 Resolver 登记，这里补类型方案与函数体检查
        for (method in stmt.methods) analyzeStructFnStmt(method, structSymbol, typeParamVars)
    }

    /**
     * 单个字段的类型与来源：有类型注解用注解类型，否则由默认值推断（[TypeSolver.freshVar] + 与默认值相等）。
     *
     * 两者都缺时 Parser 已报「字段需要类型或默认值」，这里返回 [BuiltinType.Dummy] 抑制级联。
     */
    private fun analyzeStructField(field: Stmt.Struct.StructField): Pair<Type, TypeOrigin> {
        field.type?.let { return annotationToType(it) to annotationToOrigin(it) }
        val default = field.default
            ?: return BuiltinType.Dummy to TypeOrigin(field.name.span)
        // 只有默认值：字段类型 = 推断出的默认值类型；把默认值记录为该推断出来的类型
        val variable = solver.freshVar()
        val inferred = inferExpr(default, ExpectedType(variable, TypeOrigin(field.name.span)))
        constraints.addAll(inferred.constraints)
        registerVarSpan(variable, field.name.span)
        return variable to TypeOrigin(field.name.span)
    }

    /**
     * 方法声明：在 [analyzeFnStmt] 的常规函数检查之外，额外把接收者（形参首位）的类型定为
     * 所属结构体类型，并把方法类型方案量化「结构体类型参数 + 方法自己的类型参数」。
     *
     * 与普通函数共用一套检查（形参/返回值/函数体），差别只有三点：
     * - 接收者形参的类型恒为结构体类型（`Point` / `Wrapper<T>`），而不是形状参注解；
     * - 方法体内**直接写字段名**由 Resolver 改写成 `self.字段名`，走同一条成员访问路径；
     * - 方法符号先压栈登记到泛型表，求解后重建类型方案（与泛型函数一致）。
     */
    private fun analyzeStructFnStmt(
        method: Stmt.Fn,
        structSymbol: Symbol,
        structTypeParams: Seq<Type.Var>,
    ) {
        val params = method.params
        val selfParam = params?.firstNotNullOfOrNull { unwrapSelfRef(it) }
        // 接收者的形状与结构体一致，但**实测调用点**要拿到独立的类型实参，故用「该结构体的
        // 类型参数变量」（而不是 Struct App 本身），调用点对接收者做结构合一即可代入
        val selfType: Type = if (structTypeParams.isEmpty) {
            Type.Con(structSymbol.name)
        } else {
            val args = Seq<Type>(structTypeParams.size)
            args.addAll(structTypeParams)
            Type.App(Type.Con(structSymbol.name), args)
        }
        selfParam?.let { it.instanceDefId = structSymbol.id }

        // 声明类型参数名（note 指向声明处）：方法自己声明的类型参数
        val methodTypeParams = method.typeParams
        val methodTypeParamVars = Seq<Type.Var>(methodTypeParams?.size ?: 0)
        if (methodTypeParams != null) {
            for (typeParam in methodTypeParams) {
                val v = solver.freshVar()
                methodTypeParamVars.add(v)
                varDeclSpans.put(v.index, typeParam.span)
                typeParam.defId?.let { defId ->
                    symbolTable.get(defId)?.let { paramSymbol -> paramSymbol.type = v }
                }
            }
        }

        val methodSymbol = method.defId?.let { symbolTable.get(it) }
        if (methodSymbol == null) {
            // 解析失败（如方法名重复）：仍分析函数体，避免漏报体内错误
            analyzeStmt(method.body)
            return
        }
        // 类型参数：结构体的 + 方法自己的，方法签名与函数体都能引用
        val allTypeParamVars = Seq<Type.Var>(structTypeParams.size + methodTypeParamVars.size)
        allTypeParamVars.addAll(structTypeParams)
        allTypeParamVars.addAll(methodTypeParamVars)

        // 形参类型：接收者位用 selfType，其余按注解转换（与 analyzeFnStmt 同一套规则）
        val paramTypes = Seq<Type>(8)
        val paramDeclInfo = Seq<TypeAnnotation>(params?.size ?: 0)
        val isGeneric = !allTypeParamVars.isEmpty
        params?.let { paramList ->
            for (p in paramList) {
                val selfRef = unwrapSelfRef(p)
                if (selfRef != null) {
                    paramTypes.add(selfType)
                    paramDeclInfo.add(TypeAnnotation(selfType, TypeOrigin(p.span)))
                    continue
                }
                if (p is Expr.TypeAnnotation) {
                    val declType = annotationToType(p)
                    paramDeclInfo.add(TypeAnnotation(declType, annotationToOrigin(p)))
                    if (isGeneric) {
                        paramTypes.add(declType)
                        registerVarSpan(declType, p.span)
                    } else {
                        val tv = solver.freshVar()
                        paramTypes.add(tv)
                        val useSpan = unwrapIdentifier(p)?.span ?: p.span
                        varDeclSpans.put(tv.index, p.span)
                        constraints.add(Constraint.Equal(tv, declType, useSpan, p.span))
                    }
                } else {
                    paramTypes.add(solver.freshVar())
                    paramDeclInfo.add(TypeAnnotation.None)
                }
            }
        }
        if (!paramDeclInfo.isEmpty) paramDecls.put(methodSymbol.id, paramDeclInfo)

        // 返回值类型：与 analyzeFnStmt 同规则（见 [resultDeclarationOf]，多返回值同样是元组）
        var resultType: Type = solver.freshVar()
        var resultOrigin: TypeOrigin? = null
        var resultPush: ExpectedType? = null
        var resultDeclSpan: Span = method.name?.span ?: method.span
        val declaredResult = resultDeclarationOf(method)
        if (declaredResult != null) {
            resultOrigin = declaredResult.origin
            resultDeclSpan = declaredResult.span
            if (!isGeneric || !mentionsAnyVar(declaredResult.type, allTypeParamVars)) {
                resultPush = ExpectedType(declaredResult.type, declaredResult.origin)
            }
            if (isGeneric) {
                resultType = declaredResult.type
                registerVarSpan(declaredResult.type, declaredResult.span)
            } else {
                constraints.add(
                    Constraint.Equal(resultType, declaredResult.type, declaredResult.span, declaredResult.span)
                )
            }
        }

        methodSymbol.type = Type.Func(paramTypes, resultType)
        if (isGeneric) {
            val quantified = mergeTypeVars(
                allTypeParamVars,
                signatureFreeVars(methodSymbol.type, allTypeParamVars),
            )
            methodSymbol.typeScheme = TypeScheme(quantified, methodSymbol.type)
            methodSymbol.values.put(Symbol.TYPE_PARAM_COUNT_KEY, methodTypeParamVars.size)
            genericFns.add(GenericFnInfo(methodSymbol, allTypeParamVars, envFreeVars()))
            typeParamStack.add(allTypeParamVars)
        }

        returnContextStack.add(ReturnContext(resultType, resultDeclSpan, resultOrigin, resultPush))
        params?.let { paramList ->
            for ((i, p) in paramList.withIndex()) {
                val ident = unwrapIdentifier(p)
                ident?.defId?.let { defId ->
                    symbolTable.get(defId)?.let { paramSymbol -> paramSymbol.type = paramTypes.get(i) }
                }
            }
        }
        analyzeStmt(method.body)
        returnContextStack.pop()
        if (isGeneric) typeParamStack.pop()
    }

    /**
     * 标识符推断（不含期望类型消费；消费由 [inferExpr] 统一包装）。
     *
     * 变量的来源就是它的使用位置：作为「使用方」下钻到最里层时，label 指向这里的引用。
     */
    private fun inferIdentifier(expr: Expr.Identifier): InferResult {
        val origin = TypeOrigin(expr.span)
        val defId = expr.defId
        if (defId == null) {
            // Resolver 已报 diag.undeclared-identifier（名称解析归它管），
            // 这里静默降级为 Dummy，避免同一错误重复上报。
            return InferResult(BuiltinType.Dummy, Seq(0), origin)
        }
        val symbol = symbolTable.get(defId) ?: return InferResult(BuiltinType.Unknown, Seq(0), origin)
        if (symbol.values.get(Symbol.TYPE_PARAM_KEY) == true) {
            // 类型参数只能出现在类型位置（注解/类型实参），不能作为值使用
            error(bundle.format("diag.type-param-as-value", symbol.name))
                .label(expr, "")
            return InferResult(BuiltinType.Dummy, Seq(0), origin)
        }
        if (symbol.values.get(Symbol.ENUM_KEY) == true) {
            // 枚举类型名只能用来访问变体（`Color.Red`），不能当值；变体的类型就是枚举类型
            error(bundle.format("diag.enum-as-value", symbol.name))
                .label(expr, bundle.format("diag.enum-as-value.help", symbol.name))
            return InferResult(BuiltinType.Dummy, Seq(0), origin)
        }
        if (symbol.values.get(Symbol.STRUCT_CONSTRUCTOR_KEY) == true) {
            // 结构体名在值位置是**构造器**：`set f = Point` 得到函数值，`Point(1.0, 2.0)` 得到实例。
            // 每个访问点独立实例化：`Wrapper(1)` 与 `Wrapper("s")` 互不污染。
            //
            // 无字段结构体（`struct None`）的构造器是**常量**（结果类型就是它自己），
            // 允许它当值等于允许把类型名当值用（`set p = None` 与 `set p : None = None` 都成立），
            // 也就绕过了「构造必须显式写出来」的一致性——故这里报错，要求写 `None()`
            if (structFieldTypesOf(symbol).count == 0) {
                error(bundle.format("diag.struct-unit-as-value", symbol.name))
                    .label(expr, bundle.format("diag.struct-unit-as-value.help", symbol.name))
                return InferResult(BuiltinType.Dummy, Seq(0), origin)
            }
            return InferResult(
                symbol.typeScheme.instantiateWith(Seq(0)) { solver.freshVar() },
                Seq(0),
                origin,
            )
        }
        // 泛型函数（或值位置携带显式类型实参）：按调用点实例化类型方案，
        // 每次引用得到独立的类型变量（多态）。
        val explicitGenerics = expr.generics
        val hasExplicit = !explicitGenerics.isEmpty
        val declaredCount = symbol.values.get(Symbol.TYPE_PARAM_COUNT_KEY) as? Int ?: 0
        if (!symbol.typeScheme.typeVars.isEmpty || declaredCount != 0 || hasExplicit) {
            return InferResult(instantiateScheme(symbol, expr, declaredCount), Seq(0), origin)
        }
        var ty = symbol.type
        if (ty == BuiltinType.Unknown) {
            // create type variable to be inferred
            ty = solver.freshVar()
            symbol.values.put("inferred", ty)
        }
        return InferResult(ty, Seq(0), origin)
    }

    /**
     * 叶子表达式就地消费期望类型：加一条「实际 = 期望」的约束（双方都带来源，便于收窄 label），
     * 并标记 [InferResult.expectedHandled]，调用方不再重复加约束。
     */
    private fun withExpectedCheck(result: InferResult, expected: ExpectedType, span: Span): InferResult {
        val combined = Seq<Constraint>(result.constraints.size + 1)
        combined.addAll(result.constraints)
        combined.add(
            Constraint.Equal(result.type, expected.type, span, expected.span, result.origin, expected.origin)
        )
        return InferResult(result.type, combined, result.origin, true)
    }

    /** 期望类型是数组时的元素期望（`Array<T>` / `Arr(T)`）；不是数组则为 null */
    private fun expectedElementOf(expected: ExpectedType): ExpectedType? = when (val type = expected.type) {
        is Type.Arr -> ExpectedType(type.element, expected.origin?.childAt(0))
        is Type.App ->
            if (type.con == BuiltinType.Array && type.args.size == 1) {
                ExpectedType(type.args.get(0), expected.origin?.childAt(0))
            } else {
                null
            }

        else -> null
    }

    /**
     * 期望类型能否安全下推给被调用方的实参：注解类型已知，且**不含**被调用函数自己量化的类型参数
     * （那些变量跨调用点共享，下推会让不同调用互相污染；此时退回原有的约束式检查）。
     */
    private fun pushableExpected(decl: TypeAnnotation?, calleeDefId: DefId?): ExpectedType? {
        if (decl == null || !decl.isPresent) return null
        val typeParams = calleeDefId?.let { fnTypeParamVars.get(it) }
        if (typeParams != null && mentionsAnyVar(decl.type, typeParams)) return null
        return ExpectedType(decl.type, decl.origin)
    }

    /** [type] 中是否出现 [vars] 里的任一类型变量 */
    private fun mentionsAnyVar(type: Type, vars: Seq<Type.Var>): Boolean {
        if (vars.isEmpty) return false
        val wanted = ObjectMap<Int, Boolean>()
        for (v in vars) wanted.put(v.index, true)
        var found = false
        type.accept(object : TypeVisitor {
            override fun visitVar(type: Type.Var) {
                if (wanted.containsKey(type.index)) found = true
            }
        })
        return found
    }


    /**
     * 变体载荷字段的类型来源（与 [variantFieldToType] 同构）：
     * 结构体变体取冒号后类型表达式的来源（`height: Num` → `Num`），元组变体取类型表达式本身。
     */
    private fun variantFieldOrigin(field: Expr): TypeOrigin = when (field) {
        is Expr.TypeAnnotation -> annotationToOrigin(field)
        else -> variantToOrigin(field)
    }

    /**
     * 变体载荷字段 → [Type]：
     * - 结构体变体字段是 `名称 : 类型` 注解 → [annotationToType]；
     * - 元组变体字段本身就是类型表达式 → [typeArgToType]。
     */
    private fun variantFieldToType(field: Expr): Type = when (field) {
        is Expr.TypeAnnotation -> annotationToType(field)
        is Expr.Identifier -> typeArgToType(field)

        is Expr.Tuple -> {
            val elements = Seq<Type>(field.elements.size)
            for (element in field.elements) elements.add(variantFieldToType(element))
            Type.TupleType(elements)
        }

        else -> Type.Dummy
    }

    /** 变体载荷字段名（仅诊断用）；元组变体字段没有名字 */
    private fun variantFieldNameOf(field: Expr): String = when (field) {
        is Expr.TypeAnnotation -> (field.expr as? Expr.Identifier)?.let { identifierNameOf(it) } ?: ""
        is Expr.Identifier -> identifierNameOf(field)
        else -> ""
    }

    private fun identifierNameOf(identifier: Expr.Identifier): String =
        (identifier.token.literal as? String) ?: identifier.token.type.toString()

    /** 声明的类型参数名（`enum Option<T, E>` → `[T, E]`），供诊断说明声明处 */
    private fun typeParamNamesOf(typeParams: Seq<Expr.Identifier>): Seq<String> {
        val names = Seq<String>(typeParams.size)
        for (typeParam in typeParams) names.add(identifierNameOf(typeParam))
        return names
    }

    /**
     * 若 [expr] 是「枚举名.变体」访问（`field` 的 [DefId] 由 Resolver 填为变体符号），返回变体符号。
     */
    private fun enumVariantSymbolOf(expr: Expr?): Symbol? {
        val get = expr as? Expr.Get ?: return null
        val fieldIdent = get.field as? Expr.Identifier ?: return null
        val symbol = fieldIdent.defId?.let { symbolTable.get(it) } ?: return null
        return if (symbol.values.get(Symbol.ENUM_VARIANT_KEY) == true) symbol else null
    }

    /** [expr] 是解析到枚举类型符号的标识符时返回该符号 */
    private fun enumTypeSymbolOf(expr: Expr?): Symbol? {
        val ident = expr as? Expr.Identifier ?: return null
        val symbol = ident.defId?.let { symbolTable.get(it) } ?: return null
        return if (symbol.values.get(Symbol.ENUM_KEY) == true) symbol else null
    }

    /**
     * 按访问点实例化变体构造器：类型实参来自 `枚举名<T, ...>.变体`。
     * 数量不符时复用 [diag.explicit-type-arg-count] 并回退为全推断（继续编译）。
     */
    private fun instantiateVariant(variantSymbol: Symbol, at: Expr, explicitArgs: Seq<Expr.Identifier>?): Type {
        val declaredCount = variantSymbol.typeScheme.typeVars.size
        val argCount = explicitArgs?.size ?: 0
        if (argCount != 0 && argCount != declaredCount) {
            // label 只圈住写出类型实参的那一段（`Option<Int, Str>`），
            // 而不是整个变体访问（`Option<Int, Str>.Some`）
            val typeArgSite: Expr = (at as? Expr.Get)?.obj ?: at
            val ownerDefId = (typeArgSite as? Expr.Identifier)?.defId
            val diagnostic = error(bundle.format("diag.explicit-type-arg-count", declaredCount, argCount))
                .label(typeArgSite, bundle.format("diag.explicit-type-arg-count.help", declaredCount))
            noteTypeParamSource(diagnostic, ownerDefId, declaredCount)
            labelExtraTypeArgs(diagnostic, explicitArgs, declaredCount)
            return variantSymbol.typeScheme.instantiateWith(Seq<Type>(0)) { solver.freshVar() }
        }
        if (argCount == 0) {
            return variantSymbol.typeScheme.instantiateWith(Seq<Type>(0)) { solver.freshVar() }
        }
        val argTypes = Seq<Type>(argCount)
        for (arg in explicitArgs!!) argTypes.add(typeArgToType(arg))
        return variantSymbol.typeScheme.instantiateWith(argTypes) { solver.freshVar() }
    }

    /**
     * 给「显式类型实参数量不匹配」补上**逐个多余实参**的修复建议
     * （对应 rustc E0107 的 `help: remove this generic argument`）：
     * 一条 `help` 带若干删除 label，渲染成可照着改的 `-` 标记。
     *
     * 多余实参（下标 ≥ 声明数量）各挂一个次级 label，直接指出哪个实参是多余的；
     * 它必然与主 label（整个类型表达式）重叠，由渲染器分行渲染（见
     * [mlogix.compiler.diagnostic.Diagnostic.renderLine]）；另有一条 `help` 带删除 label，
     * 渲染成可照着改的 `-` 标记（机器可应用的修复）。
     *
     * 实参不足时**不**给代码建议：本语言没有 `_` 类型占位符，插入任何写法都会引入新错误，
     * 只在主 label 的文案里提示「传恰好 N 个，或不传以全部推断」。
     */
    private fun labelExtraTypeArgs(
        diagnostic: Diagnostic,
        explicitArgs: Seq<Expr.Identifier>?,
        declaredCount: Int,
    ) {
        if (explicitArgs == null) return
        val extras = Seq<Expr.Identifier>(0)
        for ((i, arg) in explicitArgs.withIndex()) {
            if (i >= declaredCount) extras.add(arg)
        }
        if (extras.isEmpty) return

        for (extra in extras) {
            diagnostic.label(extra, bundle.get("diag.explicit-type-arg-count.extra"))
        }
        val help = diagnostic.help(bundle.format("diag.explicit-type-arg-count.remove-extra", extras.size))
        for (extra in extras) help.delete(extra)
    }

    /**
     * 给「显式类型实参数量不匹配」补一条 note：泛型定义在哪儿、声明了几个（哪些）类型参数。
     *
     * 对应 rustc 的 `note: struct defined here, with 1 generic parameter: T`：
     * note 自带 label，渲染成指向声明处的代码片段。
     *
     * @param ownerDefId 泛型定义的 [DefId]（枚举 / 泛型函数）；拿不到来源时不加 note
     */
    private fun noteTypeParamSource(diagnostic: Diagnostic, ownerDefId: DefId?, declaredCount: Int) {
        val owner = ownerDefId?.let { symbolTable.get(it) } ?: return
        val names = declaredTypeParamNames.get(owner.id) ?: return
        val namesText = names.joinToString(", ") { "`$it`" }
        val noted = diagnostic
            .note(bundle.format("diag.explicit-type-arg-count.note", owner.name, declaredCount, namesText))
        // 内置类型（`Option`）没有源码声明处：只有文字说明，不画一条指不到任何字符的 label
        if (owner.span.len > 0) noted.label(owner.span, "")
    }

    // ========== 结构体成员（构造 / 字段 / 方法） ==========

    /** 结构体符号的「自我类型」：`Point` 或 `Wrapper<T>`（T 是它声明的类型参数变量） */
    private fun selfTypeOf(structSymbol: Symbol): Type {
        val typeParams = structTypeParamVars.get(structSymbol.id)
        if (typeParams == null || typeParams.isEmpty) return Type.Con(structSymbol.name)
        val args = Seq<Type>(typeParams.size)
        args.addAll(typeParams)
        return Type.App(Type.Con(structSymbol.name), args)
    }

    /**
     * 若 [callee] 是「结构体类型名」标识符（`Point(...)`、`None()`、`Wrapper<Int>(...)`），
     * 返回该结构体符号。
     *
     * 无字段结构体（`struct None`）同样有构造器：`None()` 是零实参构造，产出该结构体的值。
     */
    private fun structConstructorOf(callee: Expr?): Symbol? {
        val ident = callee as? Expr.Identifier ?: return null
        val symbol = ident.defId?.let { symbolTable.get(it) } ?: return null
        if (symbol.values.get(Symbol.STRUCT_KEY) != true) return null
        return symbol
    }

    /**
     * 具名类型（`App(Con(N), args)` / `Con(N)`）的类型名；不是具名类型时返回 null。
     */
    private fun typeNameOf(type: Type): String? = when (type) {
        is Type.App -> type.con.name
        is Type.Con -> type.name
        else -> null
    }

    /** 具名类型实参（`Wrapper<Int>` 的 `[Int]`）；非 `App` 时为空 */
    private fun typeArgsOf(type: Type): Seq<Type> = (type as? Type.App)?.args ?: Seq(0)

    /**
     * 把结构体成员类型里的类型参数代入为 [structTypeName] 这个具体类型实例的类型实参。
     *
     * `Wrapper<Int>` 的成员 `v: T` → `Int`；非泛型结构体（没有类型参数）原样返回。
     */
    private fun substituteStructMember(
        structTypeName: String,
        memberType: Type,
        structType: Type,
    ): Type {
        val structSymbol = structSymbols.get(structTypeName) ?: return memberType
        val declaredParams = structTypeParamVars.get(structSymbol.id)
        if (declaredParams == null || declaredParams.isEmpty) return memberType
        val actualArgs = typeArgsOf(structType)
        val substitution = ObjectMap<Int, Type>()
        for ((i, param) in declaredParams.withIndex()) {
            substitution.put(param.index, if (i < actualArgs.size) actualArgs.get(i) else solver.freshVar())
        }
        return substituteTypeVars(memberType, substitution)
    }

    /** 按「类型变量索引 → 类型」的映射做**直接**替换（不展开已绑定的变量，只替换字面出现的变量） */
    private fun substituteTypeVars(type: Type, substitution: ObjectMap<Int, Type>): Type = when (type) {
        is Type.Var -> substitution.get(type.index) ?: type
        is Type.Con -> type

        is Type.Func -> {
            val params = Seq<Type>(type.params.size)
            for (param in type.params) params.add(substituteTypeVars(param, substitution))
            Type.Func(params, substituteTypeVars(type.result, substitution))
        }

        is Type.Arr -> Type.Arr(substituteTypeVars(type.element, substitution))

        is Type.App -> {
            val args = Seq<Type>(type.args.size)
            for (arg in type.args) args.add(substituteTypeVars(arg, substitution))
            Type.App(type.con, args)
        }

        is Type.TupleType -> {
            val elements = Seq<Type>(type.elements.size)
            for (element in type.elements) elements.add(substituteTypeVars(element, substitution))
            Type.TupleType(elements)
        }

        Type.Unknown, Type.Dummy -> type
    }

    /** 结构体的字段类型与默认值（按声明顺序）；不是已分析的结构体时为空表 */
    private fun structFieldTypesOf(structSymbol: Symbol): StructFieldTypes {
        return structSymbol.values.get(Symbol.STRUCT_FIELD_TYPES_KEY) as? StructFieldTypes
            ?: StructFieldTypes(Seq(0), Seq(0))
    }

    /**
     * 成员符号（字段 / 方法）是否是**实例成员**访问（`p.x`、`p.dist`）。
     *
     * 判定只依赖「成员符号带结构体成员标记」——Resolver 只会在「左侧是值」或方法体内隐式接收者
     * 这两种情况下填这种 DefId；类型名上的成员（`Point.x`）已在 Resolver 报错。
     */
    private fun instanceMemberOf(memberExpr: Expr?): Symbol? {
        val fieldIdent = ((memberExpr as? Expr.Get)?.field as? Expr.Identifier) ?: return null
        val defId = fieldIdent.defId ?: return null
        // 已按接收者类型查过、确认不是成员：不再当成员，也不再重查（见 [resolveInstanceMember]）
        if (defId == ALREADY_RESOLVED_MEMBER) return null
        val symbol = symbolTable.get(defId) ?: return null
        val isMember = symbol.values.get(Symbol.STRUCT_FIELD_KEY) == true ||
                symbol.values.get(Symbol.STRUCT_METHOD_KEY) == true
        return if (isMember) symbol else null
    }

    /** 若 [callee] 是实例方法（`p.dist`），返回该方法符号；字段或非成员返回 null */
    private fun instanceMethodOf(callee: Expr?): Symbol? {
        val member = instanceMemberOf(callee) ?: return null
        return if (member.values.get(Symbol.STRUCT_METHOD_KEY) == true) member else null
    }

    /**
     * 接收者类型未知（嵌套成员访问 `a.b.c` 的里层没被 Resolver 解析）时，按**接收者类型**补解析成员：
     * 接收者是结构体实例就在它的成员表里查，查不到报「没有这个成员」。
     *
     * @return 解析出的成员符号；无法解析（接收者不是结构体 / 成员不存在）时返回 null
     */
    private fun resolveInstanceMember(get: Expr.Get): Symbol? {
        val memberIdent = get.field as? Expr.Identifier ?: return null
        // 已经查过一次（含「不是成员」的负标记）：不重查、不重复报错
        if (memberIdent.defId != null) return null
        val memberName = identifierNameOf(memberIdent)
        val objectType = solver.read(inferExpr(get.obj).type)
        val structSymbol = structSymbols.get(typeNameOf(objectType) ?: return null)
        if (structSymbol == null) {
            // 接收者不是结构体实例（`1.0 .x`、`"s".get()`）：成员不可能存在。
            // 类型变量/错误类型下静默（还没解出来或已经报过错，避免级联）
            if (objectType !is Type.Var && objectType !is Type.Dummy && objectType !is Type.Unknown) {
                error(bundle.format("diag.member-on-non-struct", memberName, objectType.pretty()))
                    .label(memberIdent, bundle.get("diag.member-on-non-struct.help"))
                memberIdent.defId = ALREADY_RESOLVED_MEMBER
            }
            return null
        }
        val fields = structSymbol.values.get(Symbol.STRUCT_FIELDS_KEY) as? StructFields
        val methods = structSymbol.values.get(Symbol.STRUCT_METHODS_KEY) as? StructMethods
        val memberDefId = fields?.get(memberName) ?: methods?.get(memberName)
        if (memberDefId != null) {
            memberIdent.defId = memberDefId
            return symbolTable.get(memberDefId)
        }
        error(bundle.format("diag.no-such-member", structSymbol.name, memberName))
            .label(
                memberIdent,
                bundle.format("diag.no-such-member.help", structSymbol.name, memberNamesText(fields, methods)),
            )
        // 标记「已按接收者类型查过」：同一节点可能被推断两次（如方法调用先解析被调用者、
        // 再推断整条调用），打上「非成员」的负标记后第二次不再重复报错
        memberIdent.defId = ALREADY_RESOLVED_MEMBER
        return null
    }

    /** 「已按接收者类型查过、但不是任何结构体成员」的负标记（见 [resolveInstanceMember]） */
    private val ALREADY_RESOLVED_MEMBER = DefId(-1)

    /** 结构体全部成员名（字段在前、方法在后），用于「没有这个成员」的诊断 */
    private fun memberNamesText(fields: StructFields?, methods: StructMethods?): String {
        val names = Seq<String>((fields?.names()?.size ?: 0) + (methods?.names()?.size ?: 0))
        fields?.names()?.let { names.addAll(it) }
        methods?.names()?.let { names.addAll(it) }
        return names.toString(", ")
    }

    /**
     * 字段读取（`p.x`）/ 方法引用（`p.dist` 作函数值）的类型。
     *
     * 字段：接收者类型必须是同名结构体实例（`p: Point`），字段类型按接收者的类型实参代入
     * （`Wrapper<Int>` 的 `v` 是 `Int`）。接收者类型不是该结构体（如 `1 .x`）时报
     * [diag.member-on-non-struct]——这类错误 Resolver 看不出来（它不知道值的类型）。
     */
    /**
     * `枚举名.变体(实参...)`：按变体载荷检查实参并产出枚举类型。
     * `结构体名(实参...)`：按字段检查实参并产出结构体类型。
     *
     * 规则（与用户确认过的语义一致）：
     * - 实参按字段**声明顺序**位置对应，不能具名、不能乱序；
     * - 有默认值的字段可省略，且省略只能发生在尾部（`Point(1)`：x=1、y 用默认值）；
     * - 无默认值的字段必须写出来，缺了报 [diag.struct-missing-field]；
     * - 实参数量超过字段数报 [diag.struct-field-count]；
     * - 双向检查：期望类型与本结构体同类（`Wrapper<Int>` 对 `Wrapper(...)`）时采用期望类型，
     *   并把期望的类型实参下推到对应字段实参，于是错误就地报在出错的那个实参上。
     */
    private fun inferStructCall(
        call: Expr.Call,
        structSymbol: Symbol,
        expected: ExpectedType?,
    ): InferResult {
        val explicitArgs = (call.callee as? Expr.Identifier)?.generics
        val constructorType = instantiateScheme(
            structSymbol,
            call.callee as Expr.Identifier,
            structSymbol.values.get(Symbol.TYPE_PARAM_COUNT_KEY) as? Int ?: 0,
        )
        val parameterTypes = (constructorType as? Type.Func)?.params ?: Seq(0)
        val structType = (constructorType as? Type.Func)?.result ?: constructorType
        val fieldInfo = structFieldTypesOf(structSymbol)
        val fieldTypes = fieldInfo.types
        val fieldTable = structSymbol.values.get(Symbol.STRUCT_FIELD_TABLE_KEY) as? StructFieldTable

        val structApp = structType as? Type.App
        val expectedApp = expected?.type as? Type.App
        val adoptedTypeArgs: Seq<Type>? =
            if (structApp != null && expectedApp != null &&
                expectedApp.con == structApp.con && expectedApp.args.size == structApp.args.size
            ) {
                expectedApp.args
            } else {
                null
            }
        val resultType = adoptedTypeArgs?.let { expected?.type ?: structType } ?: structType

        val combined = Seq<Constraint>(0)
        if (call.args.size > fieldTypes.size) {
            error(bundle.format("diag.struct-field-count", structSymbol.name, fieldTypes.size, call.args.size))
                .label(call, bundle.format("diag.struct-fields", structSymbol.name, fieldTable?.namesText() ?: ""))
        }
        // 缺字段：只有「无默认值」的字段必须写出来；有默认值的字段可按尾部省略
        var missingReported = false
        for (i in 0 until fieldInfo.count) {
            if (i >= call.args.size && fieldInfo.defaultAt(i) == null) {
                if (!missingReported) {
                    error(
                        bundle.format(
                            "diag.struct-missing-field",
                            structSymbol.name,
                            fieldTable?.names?.get(i) ?: "",
                        )
                    ).label(
                        call,
                        bundle.format(
                            "diag.struct-fields",
                            structSymbol.name,
                            fieldTable?.namesText() ?: "",
                        ),
                    )
                    missingReported = true
                }
            }
        }

        val argOrigins = Seq<TypeOrigin>(call.args.size)
        for ((i, arg) in call.args.withIndex()) {
            val declaredType = if (i < parameterTypes.size) parameterTypes.get(i) else BuiltinType.Dummy
            val fieldIndex = if (i < fieldTypes.size) i else -1
            val pushed = if (adoptedTypeArgs != null && structApp != null && fieldIndex >= 0) {
                directPayloadExpectation(fieldTypes, fieldIndex, structApp.args, adoptedTypeArgs, expected?.origin)
            } else {
                null
            }
            val r = inferExpr(arg, pushed)
            combined.addAll(r.constraints)
            argOrigins.add(r.origin ?: TypeOrigin.Unknown)
            if (i < parameterTypes.size && !r.expectedHandled) {
                val declType = pushed?.type ?: declaredType
                val declSpan = pushed?.span ?: fieldTable?.spanOf(i)
                val declOrigin = pushed?.origin ?: fieldTable?.originAt(i)
                combined.add(Constraint.Equal(r.type, declType, arg.span, declSpan, r.origin, declOrigin))
            }
        }

        // 采用期望类型后，结构体自身的类型实参也要与期望对齐（漏报了这一段会漏掉
        // 「期望 `Wrapper<Int>`、构造时没传 Int」这类错误）
        if (adoptedTypeArgs != null && structApp != null) {
            for ((j, typeArg) in structApp.args.withIndex()) {
                val expectedOrigin = expected?.origin?.childAt(j)
                combined.add(
                    Constraint.Equal(
                        typeArg,
                        adoptedTypeArgs.get(j),
                        call.span,
                        expectedOrigin?.span,
                        null,
                        expectedOrigin,
                    )
                )
            }
        }

        return InferResult(
            resultType,
            combined,
            structCallOrigin(structType, fieldTypes, call, argOrigins),
            adoptedTypeArgs != null,
        )
    }

    /**
     * 构造结果的来源树：把「结构体类型实参」映射回写出它的那个字段实参
     * （与 [enumCallOrigin] 同构，见其注释）。
     */
    private fun structCallOrigin(
        structType: Type,
        fieldTypes: Seq<Type>,
        call: Expr.Call,
        argOrigins: Seq<TypeOrigin>,
    ): TypeOrigin {
        val typeArgs = (structType as? Type.App)?.args ?: return TypeOrigin(call.span)
        val children = Seq<TypeOrigin>(typeArgs.size)
        for (typeArg in typeArgs) {
            var child = TypeOrigin.Unknown
            for ((i, fieldType) in fieldTypes.withIndex()) {
                if (fieldType == typeArg && i < argOrigins.size) {
                    child = argOrigins.get(i)
                    break
                }
            }
            children.add(child)
        }
        return TypeOrigin(call.span, children)
    }

    /**
     * 字段读取（`p.x`）/ 方法引用（`set f = p.dist`）的类型。
     *
     * 字段：接收者类型必须是同名结构体实例（`p: Point`），字段类型按接收者的类型实参代入
     * （`Wrapper<Int>` 的 `v` 是 `Int`）。接收者类型不是该结构体（如 `1 .x`）时报
     * [diag.member-on-non-struct]——这类错误 Resolver 看不出来（它不知道值的类型）。
     *
     * 方法引用：类型为 `(接收者, 形参...) -> 结果`，接收者位按访问点的实际类型代入。
     */
    private fun inferInstanceMember(get: Expr.Get, member: Symbol): InferResult {
        val objectResult = inferExpr(get.obj)
        val combined = Seq<Constraint>(objectResult.constraints.size + 1)
        combined.addAll(objectResult.constraints)
        val objectType = solver.read(objectResult.type)
        val isStructInstance = structSymbols.get(typeNameOf(objectType) ?: "") != null

        if (member.values.get(Symbol.STRUCT_METHOD_KEY) == true) {
            return InferResult(methodReferenceType(member, objectType), combined)
        }
        if (!isStructInstance) {
            error(bundle.format("diag.member-on-non-struct", member.name, objectType.pretty()))
                .label(get.field, bundle.get("diag.member-on-non-struct.help"))
            return InferResult(BuiltinType.Dummy, combined)
        }
        val fieldType = substituteStructMember(typeNameOf(objectType)!!, member.type, objectType)
        return InferResult(fieldType, combined)
    }

    /**
     * `接收者.方法(实参...)`：按方法签名 `(接收者, 形参...) -> 结果` 检查实参。
     *
     * 与普通调用不同：接收者位由调用点提供（不是普通实参），因此
     * - 接收者类型直接代入签名首位（不再单独加一条「接收者 = self 型」的约束：
     *   结构合一会在类型不符时给出同样的「类型不匹配」，且不会把结构体的类型参数
     *   跨调用点绑死，见 [methodSignatureFor]）；
     * - 实参数 = 方法形参数 - 1，数量不符报 [diag.struct-method-arg-count]；
     * - 方法自己声明的类型实参（`p.get<Int>()`）写在**成员名**上（Resolver 挂在 field 标识符上）。
     */
    private fun inferInstanceMethodCall(
        call: Expr.Call,
        memberGet: Expr.Get,
        member: Symbol,
        expected: ExpectedType?,
    ): InferResult {
        val objectResult = inferExpr(memberGet.obj)
        val combined = Seq<Constraint>(objectResult.constraints.size + 8)
        combined.addAll(objectResult.constraints)

        val structSymbol = member.values.get(Symbol.STRUCT_METHOD_OWNER_KEY) as? Symbol
            ?: return InferResult(BuiltinType.Dummy, combined)

        val explicitArgs = (memberGet.field as? Expr.Identifier)?.generics
        if (explicitArgs != null && !explicitArgs.isEmpty) {
            error(bundle.get("diag.method-type-args-not-supported"))
                .label(memberGet.field, "")
        }
        val methodType = methodSignatureFor(member, solver.read(objectResult.type))
        val signatureParams = (methodType as? Type.Func)?.params ?: Seq(0)
        val resultType = (methodType as? Type.Func)?.result ?: methodType
        // 形参里首位是接收者，实际实参数 = 形参数 - 1。方法写成 `fn m { }`（连括号都没有）时
        // 签名里没有接收者位，这里按「没有可传的实参」处理，避免报出 -1 个实参这种数字
        val declaredArgCount = maxOf(signatureParams.size - 1, 0)

        if (declaredArgCount != call.args.size) {
            error(
                bundle.format(
                    "diag.struct-method-arg-count",
                    member.name,
                    declaredArgCount,
                    call.args.size,
                )
            ).label(call, "")
        }

        val memberDecls = paramDecls.get(member.id)
        for ((i, arg) in call.args.withIndex()) {
            val paramIndex = i + 1
            val declared = memberDecls?.let { if (paramIndex < it.size) it.get(paramIndex) else null }
            val pushed = pushableExpected(declared, member.id)
            val r = inferExpr(arg, pushed)
            combined.addAll(r.constraints)
            if (paramIndex < signatureParams.size && !r.expectedHandled) {
                val declType = pushed?.type ?: signatureParams.get(paramIndex)
                val declSpan = memberDecls?.let { if (paramIndex < it.size) it.get(paramIndex).origin?.span else null }
                combined.add(
                    Constraint.Equal(r.type, declType, arg.span, declSpan ?: member.span, r.origin, pushed?.origin)
                )
            }
        }

        return InferResult(resultType, combined)
    }

    /**
     * 方法**引用**（`set g = p.get`）的类型：接收者已绑定在 `p` 上，
     * 所以签名里去掉了接收者位（`() -> Num`，而不是 `(Point) -> Num`），
     * 之后 `g()` 就是一次普通的零实参调用。
     */
    private fun methodReferenceType(member: Symbol, objectType: Type): Type {
        val signature = methodSignatureFor(member, objectType)
        if (signature !is Type.Func) return signature
        if (signature.params.isEmpty) return signature
        val params = Seq<Type>(signature.params.size - 1)
        for (i in 1 until signature.params.size) params.add(signature.params.get(i))
        return Type.Func(params, signature.result)
    }

    /**
     * 方法在**某个接收者类型**上的签名 `(接收者类型, 形参...) -> 结果`。
     *
     * 结构体声明的类型参数（`Wrapper<T>` 的 `T`）按接收者的类型实参代入
     * （`w: Wrapper<Num>` → 方法签名的 `T` 全部是 `Num`），方法**自己**声明的类型参数
     * 则每次实例化为 fresh 变量。
     *
     * 这里**不**把接收者与「结构体自我类型」加约束合一：那会把结构体的类型参数变量绑死，
     * 使第一次访问点（`w: Wrapper<Num>`）决定后续所有访问点的类型实参。
     * 改为直接把接收者的实际类型放进签名首位，由调用处的结构合一按次检查类型。
     */
    private fun methodSignatureFor(member: Symbol, objectType: Type): Type {
        val structSymbol = member.values.get(Symbol.STRUCT_METHOD_OWNER_KEY) as? Symbol ?: return member.type
        // 用符号当前类型（`(self, 形参...) -> 结果`，[analyzeStructFnStmt] 写入）而不是 typeScheme.body：
        // 非泛型方法的类型方案是声明处的占位（Resolver 挂的 `Fn`），不是可用的签名
        val substituted = substituteStructMember(structSymbol.name, member.type, objectType)
        if (substituted !is Type.Func) return substituted
        if (substituted.params.isEmpty) return substituted
        val replaced = Seq<Type>(substituted.params.size)
        replaced.add(objectType)
        for (i in 1 until substituted.params.size) replaced.add(substituted.params.get(i))
        // 方法自己声明的类型参数已在 [analyzeStructFnStmt] 里作为自由变量留在签名中，
        // 调用点每次访问都重新按接收者代入一次，互不共享
        return Type.Func(replaced, substituted.result)
    }

    /**
     * `枚举名.变体(实参...)`：按变体载荷检查实参并产出枚举类型。
     *
     * 与普通调用不同：载荷类型就是构造器形参，不需要「结构链接」再逐实参约束，
     * 因此数量不符能给出变体专属报错，类型不符能带上字段声明方位置（声明方 label）。
     *
     * 双向检查：若 [expected] 与本变体同属一个枚举（`Option<Int>` 对 `Option.Some(...)`），
     * 则**采用期望类型作为结果**，并把期望的类型实参按「直接出现」的映射下推到对应载荷实参，
     * 于是 `Option.Some("s")` 对 `Option<Int>` 的错误就报在 `"s"` 上（不再依赖事后收窄）。
     */
    private fun inferEnumVariantCall(
        call: Expr.Call,
        variantSymbol: Symbol,
        expected: ExpectedType?,
    ): InferResult {
        val explicitArgs = (call.callee as? Expr.Get)?.let { (it.obj as? Expr.Identifier)?.generics }
        val constructorType = instantiateVariant(variantSymbol, call.callee, explicitArgs)
        val payloadTypes = (constructorType as? Type.Func)?.params ?: Seq<Type>(0)
        val enumType = (constructorType as? Type.Func)?.result ?: constructorType
        val payload = variantSymbol.values.get(Symbol.VARIANT_PAYLOAD_KEY) as? VariantPayload

        val enumApp = enumType as? Type.App
        val expectedApp = expected?.type as? Type.App
        // 期望类型与本变体同属一个枚举、且类型实参数量一致时：采用期望作为结果，并把期望的类型实参下推
        val adoptedTypeArgs: Seq<Type>? =
            if (enumApp != null && expectedApp != null &&
                expectedApp.con == enumApp.con && expectedApp.args.size == enumApp.args.size
            ) {
                expectedApp.args
            } else {
                null
            }
        val resultType = adoptedTypeArgs?.let { expected?.type ?: enumType } ?: enumType

        val combined = Seq<Constraint>(0)
        if (payloadTypes.size != call.args.size) {
            error(
                bundle.format(
                    "diag.enum-variant-field-count",
                    variantSymbol.name,
                    payloadTypes.size,
                    call.args.size,
                )
            ).label(
                call,
                bundle.format("diag.enum-variant-fields", variantSymbol.name, payload?.namesText() ?: ""),
            )
        }

        val argOrigins = Seq<TypeOrigin>(call.args.size)
        for ((i, arg) in call.args.withIndex()) {
            // 载荷位 → 对应的枚举类型实参（直接出现）→ 该位实参的期望类型
            val pushed = if (adoptedTypeArgs != null && enumApp != null) {
                directPayloadExpectation(payloadTypes, i, enumApp.args, adoptedTypeArgs, expected?.origin)
            } else {
                null
            }
            val r = inferExpr(arg, pushed)
            combined.addAll(r.constraints)
            // 下标对齐地收集实参来源，供构造结果的来源树把类型实参映射回实参表达式
            argOrigins.add(r.origin ?: TypeOrigin.Unknown)
            // 实参内部已消费期望时不再重复加约束（那次比较已在实参里完成）
            if (i < payloadTypes.size && !r.expectedHandled) {
                // 有期望可下推时按**期望类型**比较（否则实参没消费期望就会漏检，见下方 adopted 说明）
                val declType = pushed?.type ?: payloadTypes.get(i)
                val declSpan = pushed?.span ?: payload?.spanOf(i)
                val declOrigin = pushed?.origin ?: payload?.originAt(i)
                combined.add(Constraint.Equal(r.type, declType, arg.span, declSpan, r.origin, declOrigin))
            }
        }

        // 采用期望类型后，枚举自身的类型实参也要与期望对齐：结果类型已经**就是**期望类型，
        // 调用方不会再比较一次，所以「未下推」的位置（如 `Cons(T, List<T>)` 里的 T、
        // 或载荷类型不含该实参的变体）必须在这里兜底，否则这些位置的不匹配会漏报。
        if (adoptedTypeArgs != null && enumApp != null) {
            for ((j, typeArg) in enumApp.args.withIndex()) {
                val expectedOrigin = expected?.origin?.childAt(j)
                combined.add(
                    Constraint.Equal(
                        typeArg,
                        adoptedTypeArgs.get(j),
                        call.span,
                        expectedOrigin?.span,
                        null,
                        expectedOrigin,
                    )
                )
            }
        }

        return InferResult(
            resultType,
            combined,
            enumCallOrigin(enumType, payloadTypes, call, argOrigins),
            adoptedTypeArgs != null,
        )
    }

    /**
     * 载荷第 [payloadIndex] 位的期望类型：仅当该载荷类型**正好等于**某个枚举类型实参
     * （`Some(T)` 这种直接出现）时才下推；更深嵌套（`Cons(T, List<T>)` 里的 T）不下推，
     * 由原有的粗载荷约束兜底。
     */
    private fun directPayloadExpectation(
        payloadTypes: Seq<Type>,
        payloadIndex: Int,
        enumTypeArgs: Seq<Type>,
        expectedTypeArgs: Seq<Type>,
        expectedOrigin: TypeOrigin?,
    ): ExpectedType? {
        if (payloadIndex >= payloadTypes.size) return null
        val payloadType = payloadTypes.get(payloadIndex)
        for ((j, typeArg) in enumTypeArgs.withIndex()) {
            if (typeArg == payloadType && j < expectedTypeArgs.size) {
                return ExpectedType(expectedTypeArgs.get(j), expectedOrigin?.childAt(j))
            }
        }
        return null
    }

    /**
     * 变体构造结果的来源树：把「枚举类型实参」映射回写出它的那个载荷实参。
     *
     * 只映射**直接出现**的类型参数（`Some(T)`：载荷类型正好等于某个枚举类型实参）——
     * 这样 `Option<Int>` × `Option.Some("s")` 下钻到最内层时，使用方 label 能落到 `"s"`。
     * 更深的嵌套（`Cons(T, List<T>)` 里的 T）与单元变体（类型实参没有对应源码）用
     * [TypeOrigin.Unknown] 占位，保证下标对齐，求解器遇到它时保持上一层定位。
     */
    private fun enumCallOrigin(
        enumType: Type,
        payloadTypes: Seq<Type>,
        call: Expr.Call,
        argOrigins: Seq<TypeOrigin>,
    ): TypeOrigin {
        val typeArgs = (enumType as? Type.App)?.args ?: return TypeOrigin(call.span)
        val children = Seq<TypeOrigin>(typeArgs.size)
        for (typeArg in typeArgs) {
            var child = TypeOrigin.Unknown
            for ((i, payloadType) in payloadTypes.withIndex()) {
                if (payloadType == typeArg && i < argOrigins.size) {
                    child = argOrigins.get(i)
                    break
                }
            }
            children.add(child)
        }
        return TypeOrigin(call.span, children)
    }

    /**
     * 收集 [fnType]（泛型函数签名）中出现的、不在 [declared] 中的自由类型变量
     * （未注解形参/返回值引入的变量）。暂挂 scheme 时把这些变量一并量化，
     * 实例化时统一替换为 fresh 变量，避免跨调用点共享。
     */
    private fun signatureFreeVars(fnType: Type, declared: Seq<Type.Var>): Seq<Type.Var> {
        val declaredSet = ObjectMap<Int, Boolean>()
        for (v in declared) declaredSet.put(v.index, true)
        val result = Seq<Type.Var>()
        val seen = ObjectMap<Int, Boolean>()
        fnType.accept(object : TypeVisitor {
            override fun visitVar(type: Type.Var) {
                if (!declaredSet.containsKey(type.index) && !seen.containsKey(type.index)) {
                    seen.put(type.index, true)
                    result.add(type)
                }
            }
        })
        return result
    }

    /**
     * 推断一个表达式。
     *
     * @param expected 自上而下的期望类型（双向检查，见 [ExpectedType]）；为 null 表示纯自下而上推断。
     *   能结构化消费期望的分支（字面量/标识符/数组字面量/变体构造器）会就地完成比较并置
     *   [InferResult.expectedHandled]，调用方据此跳过重复的兜底约束。
     */
    private fun inferExpr(expr: Expr?, expected: ExpectedType? = null): InferResult {
        if (expr == null) return InferResult(BuiltinType.Unknown, Seq<Constraint>(0))

        return when (expr) {
            is Expr.Literal -> {
                // `null` 就是 `Option.Null` 的惯用拼写（D28）：类型是 `Option<α>`，α 新鲜，
                // 由上下文约束（`set x : Option<Num> = null` 把它定成 Num）。
                // 因此它**不能**参与算术，也不会再出现「`null == 0` 为真」这类类型洞。
                val type = if (expr.token.type == TokenType.NULL) {
                    BuiltinType.optionOf(solver.freshVar())
                } else {
                    BuiltinType.toType(expr.token.type)
                }
                val result = InferResult(type, Seq(0), TypeOrigin(expr.span))
                if (expected == null) result else withExpectedCheck(result, expected, expr.span)
            }

            is Expr.Identifier -> {
                val result = inferIdentifier(expr)
                if (expected == null) result else withExpectedCheck(result, expected, expr.span)
            }

            is Expr.SelfRef -> {
                // 隐式接收者：方法体内由 Resolver 构造，类型恒为方法所属结构体
                val symbol = expr.instanceDefId?.let { symbolTable.get(it) }
                if (symbol == null) {
                    InferResult(BuiltinType.Dummy, Seq(0), TypeOrigin(expr.span))
                } else {
                    InferResult(selfTypeOf(symbol), Seq(0), TypeOrigin(expr.span))
                }
            }

            is Expr.Tuple -> {
                // 元组：逐元素推断，产出 Type.TupleType；子项来源按下标对齐（元组元素失配时能指向具体元素）
                val combined = Seq<Constraint>(0)
                val elementTypes = Seq<Type>(0)
                val elementOrigins = Seq<TypeOrigin>(expr.elements.size)
                for (e in expr.elements) {
                    val r = inferExpr(e)
                    combined.addAll(r.constraints)
                    elementTypes.add(r.type)
                    elementOrigins.add(r.origin ?: TypeOrigin.Unknown)
                }
                InferResult(Type.TupleType(elementTypes), combined, TypeOrigin(expr.span, elementOrigins))
            }

            is Expr.TypeAnnotation -> {
                val r = inferExpr(expr.expr, expected)
                InferResult(r.type, r.constraints, r.origin, r.expectedHandled)
            }

            is Expr.Unary -> {
                val r = inferExpr(expr.expr)
                InferResult(BuiltinType.Unknown, r.constraints)
            }

            is Expr.Binary -> {
                val l = inferExpr(expr.left)
                val r = inferExpr(expr.right)
                val combined = Seq<Constraint>(0)
                combined.addAll(l.constraints)
                combined.addAll(r.constraints)

                val resultType = if (expr.operator.type in setOf(
                        TokenType.GREATER,
                        TokenType.GREATER_EQ,
                        TokenType.LESS,
                        TokenType.LESS_EQ,
                        TokenType.EQ_EQ,
                        TokenType.BANG_EQ
                    )
                ) {
                    BuiltinType.Bool
                } else if (l.type != BuiltinType.Unknown && r.type != BuiltinType.Unknown) {
                    getResultType(expr.operator, l.type, r.type)
                } else {
                    solver.freshVar()
                }

                InferResult(resultType, combined)
            }

            is Expr.Array -> {
                // 数组字面量：所有元素统一为一个元素类型，产出 Type.Arr(elementType)。
                // 期望是数组（`Array<T>` / `Arr(T)`）时元素类型**直接取期望的元素类型**，
                // 于是元素错误就地报在出错的那个元素上（而不是整个数组字面量）。
                val expectedElement = expected?.let { expectedElementOf(it) }
                val elementType = expectedElement?.type ?: solver.freshVar()
                val combined = Seq<Constraint>(0)
                for (e in expr.elements) {
                    val r = inferExpr(e, expectedElement)
                    combined.addAll(r.constraints)
                    // 元素内部已消费期望时不再重复加元素约束
                    if (!r.expectedHandled) {
                        combined.add(
                            Constraint.Equal(
                                r.type,
                                elementType,
                                e.span,
                                expectedElement?.span,
                                r.origin,
                                expectedElement?.origin,
                            )
                        )
                    }
                }
                InferResult(Type.Arr(elementType), combined, null, expectedElement != null)
            }

            is Expr.Index -> {
                // 索引：list 必须是 Array<result>，index 必须是 Int
                val l = inferExpr(expr.list)
                val index = inferExpr(expr.index)
                val combined = Seq<Constraint>(0)
                combined.addAll(l.constraints)
                combined.addAll(index.constraints)
                val elemVar = solver.freshVar()
                combined.add(Constraint.Equal(l.type, Type.Arr(elemVar), expr.list.span))
                combined.add(Constraint.Equal(index.type, BuiltinType.Int, expr.index.span))
                InferResult(elemVar, combined)
            }

            is Expr.Range -> {
                val combined = Seq<Constraint>(0)
                expr.left?.let { combined.addAll(inferExpr(it).constraints) }
                expr.right?.let { combined.addAll(inferExpr(it).constraints) }
                InferResult(BuiltinType.Unknown, combined)
            }

            is Expr.Call -> {
                // 成员调用（实例字段/方法）：成员 DefId 可能还没填（Resolver 不知道接收者的类型），
                // 先按接收者类型补解析一次，再决定走哪条分支
                val memberGet = expr.callee as? Expr.Get
                // `枚举名.变体(...)`：变体构造器调用，直接按载荷检查实参
                val variantSymbol = enumVariantSymbolOf(expr.callee)
                if (variantSymbol != null) return inferEnumVariantCall(expr, variantSymbol, expected)
                // `结构体名(...)`：构造器调用，直接按字段检查实参
                val structSymbol = structConstructorOf(expr.callee)
                if (structSymbol != null) return inferStructCall(expr, structSymbol, expected)
                // 实例方法调用（`p.method(...)`）：方法符号可能还没解析，先按接收者类型补解析。
                // 注意顺序：枚举/结构体构造器要在前面判掉，否则 `Option.Some("s")` 会被当成
                // 「在类型名 `Option` 上取成员」而报「枚举类型不能作为值使用」
                val member = instanceMemberOf(expr.callee) ?: (memberGet?.let { resolveInstanceMember(it) })
                if (member != null && memberGet != null && member.values.get(Symbol.STRUCT_METHOD_KEY) == true) {
                    return inferInstanceMethodCall(expr, memberGet, member, expected)
                }

                val callee = inferExpr(expr.callee)
                val combined = Seq<Constraint>(0)
                combined.addAll(callee.constraints)
                // 类型实参挂在 callee 的 Identifier 上（`foo<Int>(...)`），由 inferExpr(Identifier)

                // 若 callee 是已知具名函数：取形参声明位置与声明信息（后者用于期望类型下推）
                val calleeInfo = paramDeclSpansOf(expr.callee)
                val calleeDecls = paramDeclsOf(expr.callee)
                val calleeDefId = (expr.callee as? Expr.Identifier)?.defId

                // 实参：逐个推断；注解类型已知时把「期望类型」下推，错误就地报在实参子表达式上
                val argResults = Seq<InferResult>(expr.args.size)
                for ((i, a) in expr.args.withIndex()) {
                    val declared = if (calleeDecls != null && i < calleeDecls.size) calleeDecls.get(i) else null
                    val ar = inferExpr(a, pushableExpected(declared, calleeDefId))
                    combined.addAll(ar.constraints)
                    argResults.add(ar)
                }

                // 1) 结构链接：callee 必须是「实参数量对应的函数类型」。
                //    每个形参用 fresh 变量占位，等待与实参逐一约束。
                //    t1=调用处合成的函数类型（使用方/实际），t2=函数声明类型（声明方/期望）。
                val paramVars = Seq<Type>(argResults.size)
                repeat(argResults.size) { paramVars.add(solver.freshVar()) }
                val resVar = solver.freshVar()
                val fnType = Type.Func(paramVars, resVar)
                combined.add(Constraint.Equal(fnType, callee.type, expr.callee.span, calleeInfo?.first))

                // 2) 逐实参约束：使用方=实参自身 span（label），声明方=形参注解位置（label）。
                //    这样每个不匹配的实参单独报错，而不是整个 Call 一个错误。
                //    实参已消费期望类型时跳过（那次比较在实参内部已完成，避免重复报错）。
                val paramDeclSpans = calleeInfo?.second
                val declSpanCount = paramDeclSpans?.size ?: 0
                val declCount = calleeDecls?.size ?: 0
                for ((i, ar) in argResults.withIndex()) {
                    if (ar.expectedHandled) continue
                    // 实参数量可能超过形参声明数量（结构链接约束会另行报「参数数量不匹配」），
                    // 越界的实参没有对应形参声明位置 → declSpan 取 null（退化为仅使用方 label）。
                    val declSpan = if (i < declSpanCount) paramDeclSpans?.get(i) else null
                    val declOrigin = if (i < declCount) calleeDecls?.get(i)?.origin else null
                    combined.add(
                        Constraint.Equal(
                            ar.type,
                            paramVars[i],
                            expr.args[i].span,
                            declSpan,
                            ar.origin,
                            declOrigin,
                        )
                    )
                }

                InferResult(resVar, combined)
            }

            is Expr.Get -> {
                // `枚举名.变体`：变体访问；单元变体得到枚举类型，带载荷变体得到构造器函数
                val variantSymbol = enumVariantSymbolOf(expr)
                if (variantSymbol != null) {
                    val explicitArgs = (expr.obj as? Expr.Identifier)?.generics
                    return InferResult(instantiateVariant(variantSymbol, expr, explicitArgs), Seq(0))
                }
                // `枚举名.xxx` 中 xxx 不是变体：Resolver 已报「没有这个变体」，这里静默降级
                if (enumTypeSymbolOf(expr.obj) != null) return InferResult(BuiltinType.Dummy, Seq(0))

                // 成员访问（字段读取 / 方法引用）：member 的 DefId 由 Resolver 按接收者类型填好，
                // 嵌套成员访问（`a.b.c` 的里层）则由这里补解析
                val member = instanceMemberOf(expr) ?: resolveInstanceMember(expr)
                if (member != null) return inferInstanceMember(expr, member)

                val ot = inferExpr(expr.obj)
                val combined = Seq<Constraint>(0)
                combined.addAll(ot.constraints)
                val fieldName = if (expr.field is Expr.Identifier) (expr.field.token.literal as? String) else null
                if (ot.type is Type.Arr && fieldName == "length") {
                    InferResult(BuiltinType.Int, combined)
                } else {
                    InferResult(BuiltinType.Unknown, combined)
                }
            }

            is Expr.Dummy -> InferResult(BuiltinType.Unknown, Seq(0))
            else -> InferResult(BuiltinType.Unknown, Seq(0))
        }
    }

    // region tools

    // 根据操作符和操作数类型确定结果类型
    private fun getResultType(operator: Token, leftType: Type?, rightType: Type?): Type {
        when (operator.type) {
            TokenType.PLUS, TokenType.MINUS, TokenType.STAR, TokenType.SLASH -> {
                if (leftType == BuiltinType.Num || rightType == BuiltinType.Num) {
                    return BuiltinType.Num
                }
                return BuiltinType.Int
            }

            TokenType.GREATER, TokenType.GREATER_EQ, TokenType.LESS, TokenType.LESS_EQ, TokenType.EQ_EQ, TokenType.BANG_EQ -> return BuiltinType.Bool
            else -> return BuiltinType.Unknown
        }
    }

    /**
     * 形参/返回值类型注解 → [Type]。
     *
     * 职责边界（Resolver / TypeSolver 分工）：
     * - Resolver 只做「类型名 → [DefId]」的名称解析（填在 [Expr.Identifier.defId]），
     *   本方法**不做任何名字解析**，只查 [SymbolTable] 完成「注解表达式 → Type」的转换；
     * - 生成的 [Constraint.Equal] 由 [TypeSolver] 统一求解。
     *
     * 当前限制：注解语法是**单一类型表达式**（`a: Int`、`r: (Num, Str)`、`x: ?Num`）；
     * 联合类型 `A | B` 已在 parser 报错（D34），因此 [Expr.TypeAnnotation.types] 在合法代码里恒为
     * 1 个元素——这里对长度做防御性断言，不重复报同一条错。
     *
     * @param typeAnnotation 形参/返回值的 `Expr.TypeAnnotation` 节点（内部注解即类型表达式列表）
     * @return 注解对应的类型；无注解/无法转换时返回相应占位类型
     */
    private fun annotationToType(typeAnnotation: Expr.TypeAnnotation): Type {
        val variants = typeAnnotation.types
        if (variants.isEmpty) return BuiltinType.Unknown
        if (variants.size != 1) return Type.Dummy
        return variantToType(variants[0])
    }

    /**
     * 单个枚举值表达式 → [Type]。
     * - 标识符：经 [DefId] 查 [SymbolTable] 得符号类型；支持嵌套泛型注解（`Array<Int>`、`Array<T>`），
     *   转换细节见 [typeArgToType]；
     * - 元组：递归转换元素，产出 [Type.TupleType]；
     * - 无法转换（defId 缺失 / 符号不存在 / 其它表达式）：返回 [Type.Dummy]。
     */
    private fun variantToType(expr: Expr): Type {
        return when (expr) {
            is Expr.Identifier -> typeArgToType(expr)

            is Expr.Tuple -> {
                val elements = Seq<Type>(0)
                for (e in expr.elements) elements.add(variantToType(e))
                Type.TupleType(elements)
            }

            else -> Type.Dummy
        }
    }

    /**
     * 类型注解 → 来源树（与 [annotationToType] 同构，纯诊断用途，见 [TypeOrigin]）。
     *
     * 多个枚举值（`A | B`）已由 [annotationToType] 报「暂不支持」，这里退化为整体注解、不参与下钻。
     */
    private fun annotationToOrigin(typeAnnotation: Expr.TypeAnnotation): TypeOrigin {
        val variants = typeAnnotation.types
        if (variants.size != 1) return TypeOrigin(typeAnnotation.span)
        return variantToOrigin(variants[0])
    }

    /**
     * 单个枚举值表达式 → 来源树（与 [variantToType] 同构）：
     * 根 span 是**类型表达式本身**（`x: Option<Int>` 里是 `Option<Int>`，不含形参名与冒号），
     * 子项依类型实参展开。
     */
    private fun variantToOrigin(expr: Expr): TypeOrigin = when (expr) {
        is Expr.Identifier -> identifierOrigin(expr)
        is Expr.Tuple -> TypeOrigin(expr.span, expr.elements.map { variantToOrigin(it) })
        else -> TypeOrigin(expr.span)
    }

    /**
     * 类型标识符 → 来源树：根 span = 该类型表达式（`Array<Int>`），
     * 子项 = 各类型实参的来源（`Array<Int>` 的 `Int`），与 `Type.App` 的子项同序。
     *
     * 裸 `Array` 会被转成 `App(Array, [?])`（多一个子项而无源码可指），
     * 下钻时子项越界 → 求解器退化为根 span，即 `Array` 本身。
     */
    private fun identifierOrigin(expr: Expr.Identifier): TypeOrigin {
        val args = expr.generics
        if (args.isEmpty) return TypeOrigin(expr.span)
        return TypeOrigin(expr.span, args.map { identifierOrigin(it) })
    }

    /**
     * 类型实参表达式 → [Type]（支持嵌套泛型：`Int`、`Array<Int>`、`Array<Array<T>>`）。
     *
     * 裸标识符：
     * - 类型参数（`T`）→ 其类型变量（由 [analyzeFnStmt] 写入符号）；
     * - 内置/已知类型（`Int`）→ 符号类型；
     * - 裸 `Array` → 宽松视为 `Array<?>`（元素类型由后续约束推断，与旧行为一致）；
     * - 解析失败（defId 缺失）→ [Type.Dummy]（Resolver 已报"未声明的类型名"）。
     *
     * 嵌套应用 `Head<Args...>`：
     * - 头部为 `Array` → [Type.App]（实参数量必须是 1）；
     * - 头部为类型参数 → 高阶类型（kind `* -> *`），报错（TODO）；
     * - 其它 → 报"不接受类型实参"。
     */
    private fun typeArgToType(expr: Expr.Identifier): Type {
        if(expr.defId == null) return Type.Dummy

        val symbol = expr.defId?.let { symbolTable.get(it) }
        val nestedArgs = expr.generics
        if (!nestedArgs.isEmpty) {
            // 嵌套应用 `Head<Args...>`
            if (symbol?.values?.get(Symbol.TYPE_PARAM_KEY) == true) {
                // TODO: 支持高阶类型（对类型参数应用类型实参 `T<U>`，kind `* -> *`）后移除
                error(bundle.format("diag.hkt-not-supported", expr.token.literal))
                    .label(expr, bundle.get("diag.hkt-not-supported.help"))
                return Type.Dummy
            }
            val argTypes = Seq<Type>(nestedArgs.size)
            for (a in nestedArgs) argTypes.add(typeArgToType(a))
            if (symbol?.values?.get(Symbol.ENUM_KEY) == true) {
                return enumAppType(symbol, argTypes, nestedArgs, expr)
            }
            if (symbol?.values?.get(Symbol.STRUCT_KEY) == true) {
                return structAppType(symbol, argTypes, nestedArgs, expr)
            }
            return if (symbol?.type == BuiltinType.Array) {
                if (nestedArgs.size != 1) {
                    val diagnostic = error(
                        bundle.format("diag.type-arg-count", BuiltinType.Array.name, 1, nestedArgs.size)
                    ).label(expr, bundle.format("diag.explicit-type-arg-count.help", 1))
                    // `Array` 是内置类型，没有声明处可指；只标出多余的类型实参
                    labelExtraTypeArgs(diagnostic, nestedArgs, 1)
                    Type.Dummy
                } else {
                    Type.App(BuiltinType.Array, argTypes)
                }
            } else {
                val diagnostic = error(bundle.format("diag.type-not-generic", symbol?.name ?: expr.token.literal))
                    .label(expr.token, "")
                // 不接受任何类型实参：凡写了的都是多余的
                labelExtraTypeArgs(diagnostic, nestedArgs, 0)
                Type.Dummy
            }
        }
        // 裸标识符
        if (symbol?.values?.get(Symbol.ENUM_KEY) == true) {
            // 裸写 `Option`：类型实参全部待推断（与裸 `Array` 的宽松处理一致）
            return enumAppType(symbol, Seq<Type>(0), null, expr)
        }
        if (symbol?.values?.get(Symbol.STRUCT_KEY) == true) {
            // 裸写 `Wrapper`：类型实参全部待推断
            return structAppType(symbol, Seq<Type>(0), null, expr)
        }
        return when {
            symbol == null -> Type.Dummy
            symbol.values.get(Symbol.TYPE_PARAM_KEY) == true -> symbol.type
            symbol.type == BuiltinType.Array ->
                // 裸 `Array`：宽松视为 `Array<Unknown>`
                Type.App(BuiltinType.Array, Seq.with(solver.freshVar()))

            else -> symbol.type
        }
    }

    /**
     * 枚举类型应用 `Option<Int>`。
     *
     * - 非泛型枚举 `Color`：`Type.Con("Color")`；写类型实参（`Color<Int>`）报「不接受类型实参」；
     * - 泛型枚举 `Option<T>`：实参数量必须等于声明的类型参数数量（否则 [diag.type-arg-count]）；
     *   [argTypes] 为空（裸写 `Option`）时按「全部待推断」补 fresh 变量。
     *
     * 两个错误都按 rustc E0107 的口径补全诊断：主 label 带修复提示、多余实参逐个标出并给可应用的
     * 删除建议、note 指向枚举声明处（[writtenArgs] 为写出来的类型实参 AST，供定位使用）。
     */
    private fun enumAppType(
        symbol: Symbol,
        argTypes: Seq<Type>,
        writtenArgs: Seq<Expr.Identifier>?,
        at: Expr.Identifier,
    ): Type = namedTypeApp(symbol, Symbol.ENUM_TYPE_PARAM_COUNT_KEY, argTypes, writtenArgs, at)

    /**
     * 结构体类型应用 `Wrapper<Int>`（泛型 struct 与泛型 enum 走同一套数量检查与诊断）。
     */
    private fun structAppType(
        symbol: Symbol,
        argTypes: Seq<Type>,
        writtenArgs: Seq<Expr.Identifier>?,
        at: Expr.Identifier,
    ): Type = namedTypeApp(symbol, Symbol.STRUCT_TYPE_PARAM_COUNT_KEY, argTypes, writtenArgs, at)

    /**
     * 具名泛型类型应用（枚举 / 结构体共用）：`名字<实参...>` 或裸写 `名字`。
     *
     * - 声明了 0 个类型参数：写出任何类型实参都报 [diag.type-not-generic]；
     * - [argTypes] 为空（裸写 `Option` / `Wrapper`）：按「全部待推断」补 fresh 变量；
     * - 数量不符：报 [diag.type-arg-count] 并补 note 指向声明处、逐个标出多余实参。
     *
     * 两个错误都按 rustc E0107 的口径补全诊断（[writtenArgs] 为写出来的类型实参 AST，供定位使用）。
     */
    private fun namedTypeApp(
        symbol: Symbol,
        paramCountKey: String,
        argTypes: Seq<Type>,
        writtenArgs: Seq<Expr.Identifier>?,
        at: Expr.Identifier,
    ): Type {
        val declaredCount = symbol.values.get(paramCountKey) as? Int ?: 0
        if (declaredCount == 0) {
            if (!argTypes.isEmpty) {
                val diagnostic = error(bundle.format("diag.type-not-generic", symbol.name))
                    .label(at.token, "")
                // 不接受任何类型实参：凡写了的都是多余的
                labelExtraTypeArgs(diagnostic, writtenArgs, 0)
                return Type.Dummy
            }
            return Type.Con(symbol.name)
        }
        if (argTypes.isEmpty) {
            val args = Seq<Type>(declaredCount)
            repeat(declaredCount) { args.add(solver.freshVar()) }
            return Type.App(Type.Con(symbol.name), args)
        }
        if (argTypes.size != declaredCount) {
            val diagnostic = error(bundle.format("diag.type-arg-count", symbol.name, declaredCount, argTypes.size))
                .label(at, bundle.format("diag.explicit-type-arg-count.help", declaredCount))
            noteTypeParamSource(diagnostic, symbol.id, declaredCount)
            labelExtraTypeArgs(diagnostic, writtenArgs, declaredCount)
            return Type.Dummy
        }
        // `Option<Option<T>>`（含 `?Option<T>` / `Option<?T>`）直接报错（D32）：
        // null-niche 表示下 `Some(Null)` 与 `Null` 不可分，语义会静默塌陷。
        // 只检查**直接嵌套**：`Option<Array<Option<T>>>` 里的内层 Option 位于对象载荷中，不塌陷。
        if (symbol.name == BuiltinType.Option.name && argTypes.any { isOptionApp(it) }) {
            error(bundle.get("diag.nested-option"))
                .label(at, bundle.get("diag.nested-option.help"))
            return Type.Dummy
        }
        return Type.App(Type.Con(symbol.name), argTypes)
    }

    /** [type] 是否就是 `Option<...>`（`App(Option, args)` 或裸 `Con(Option)`） */
    private fun isOptionApp(type: Type): Boolean = when (type) {
        is Type.App -> type.con == BuiltinType.Option
        is Type.Con -> type == BuiltinType.Option
        else -> false
    }

    /**
     * 按调用点实例化泛型函数的类型方案。
     *
     * - 无显式实参：全部 fresh 变量（全推断）；
     * - 有显式实参：数量必须等于声明的类型参数数量（[diag.explicit-type-arg-count]），
     *   按序替换；数量不一致时报错并回退为全推断，继续编译。
     *
     * @param declaredCount 声明的类型参数数量（区别于 [TypeScheme.typeVars] 的运行时大小——
     *   scheme 求解后可能并入额外的泛化变量，显式实参只对声明的参数计数）
     */
    private fun instantiateScheme(symbol: Symbol, expr: Expr.Identifier, declaredCount: Int): Type {
        val explicitArgs = expr.generics
        val argCount = explicitArgs.size
        if (argCount != 0 && argCount != declaredCount) {
            val diagnostic = error(bundle.format("diag.explicit-type-arg-count", declaredCount, argCount))
                .label(expr, bundle.format("diag.explicit-type-arg-count.help", declaredCount))
            noteTypeParamSource(diagnostic, symbol.id, declaredCount)
            labelExtraTypeArgs(diagnostic, explicitArgs, declaredCount)
            // 回退以继续编译：非泛型符号 → 返回原符号类型（占位 scheme 不能用作实际类型）；
            // 泛型函数 → 全推断（fresh 变量）。
            return if (declaredCount == 0) {
                symbol.type
            } else {
                symbol.typeScheme.instantiateWith(Seq<Type>(0)) { solver.freshVar() }
            }
        }
        if (argCount == 0) {
            return symbol.typeScheme.instantiateWith(Seq<Type>(0)) { solver.freshVar() }
        }
        val argTypes = Seq<Type>(argCount)
        for (a in explicitArgs) argTypes.add(typeArgToType(a))
        return symbol.typeScheme.instantiateWith(argTypes) { solver.freshVar() }
    }

    /**
     * 当前泛型参数嵌套栈中所有类型参数索引的并集（泛化时排除外层函数已量化的变量）。
     * 返回副本，随栈变化不受影响。
     */
    private fun envFreeVars(): IntSet {
        val set = IntSet()
        for (frame in typeParamStack) {
            for (v in frame) set.add(v.index)
        }
        return set
    }

    /**
     * 合并声明的类型参数与泛化出的额外变量：声明的在前（保持声明顺序，显式实参按此计数），
     * 泛化出的新变量追加在后；按索引去重。
     */
    private fun mergeTypeVars(declared: Seq<Type.Var>, generalized: Seq<Type.Var>): Seq<Type.Var> {
        val seen = ObjectMap<Int, Boolean>()
        val merged = Seq<Type.Var>(declared.size + generalized.size)
        for (v in declared) {
            if (!seen.containsKey(v.index)) {
                seen.put(v.index, true)
                merged.add(v)
            }
        }
        for (v in generalized) {
            if (!seen.containsKey(v.index)) {
                seen.put(v.index, true)
                merged.add(v)
            }
        }
        return merged
    }

    // 从 `Identifier` 或 `TypeAnnotation(Identifier, ...)` 中取出标识符
    private fun unwrapIdentifier(expr: Expr): Expr.Identifier? {
        return when (expr) {
            is Expr.Identifier -> expr
            is Expr.TypeAnnotation -> expr.expr as? Expr.Identifier
            else -> null
        }
    }

    /** 从 `SelfRef` 或 `Annotation(SelfRef, ...)` 中取出隐式接收者标记 */
    private fun unwrapSelfRef(expr: Expr): Expr.SelfRef? {
        return when (expr) {
            is Expr.SelfRef -> expr
            is Expr.TypeAnnotation -> expr.expr as? Expr.SelfRef
            else -> null
        }
    }

    /**
     * 若 [calleeExpr] 是已知具名函数，返回其形参声明信息（与形参**下标**一一对应，见 [paramDecls]）；
     * 不是具名函数、或无任何声明信息时返回 `null`（调用处退化为只用 span 定位、不下推期望类型）。
     */
    private fun paramDeclsOf(calleeExpr: Expr): Seq<TypeAnnotation>? {
        val ident = calleeExpr as? Expr.Identifier ?: return null
        val defId = ident.defId ?: return null
        return paramDecls.get(defId)
    }

    /**
     * 若 [calleeExpr] 是已知具名函数（Identifier 且符号类型为 [Type.Func]），
     * 返回 `函数名位置` 与 `形参声明位置列表`（与形参类型变量一一对应），
     * 供调用处报错的声明方 label 定位。
     *
     * 形参位置取自 [varDeclSpans]（形参类型变量 → 注解 span，在 [analyzeFnStmt] 登记）；
     * 无注解的形参没有「期望类型声明处」，对应位置为 null。
     *
     * @return null 表示 callee 不是已知具名函数（如 lambda、方法引用），
     *         调用处报错将退化为只有使用方 label、没有声明方 label。
     */
    private fun paramDeclSpansOf(calleeExpr: Expr): Pair<Span, Seq<Span?>>? {
        val ident = calleeExpr as? Expr.Identifier ?: return null
        val symbol = ident.defId?.let { symbolTable.get(it) } ?: return null
        val fnType = symbol.type as? Type.Func ?: return null
        val spans = Seq<Span?>(fnType.params.size)
        for (p in fnType.params) {
            val v = p as? Type.Var
            spans.add(if (v == null) null else varDeclSpans.get(v.index))
        }
        return symbol.span to spans
    }

    // 错误
    private fun error(name: String): SemanticDiag {
        val e = SemanticDiag(name, Diagnostic.DiagLevel.ERROR)
        context.diagHandler.addError(e)
        return e
    }

    // 警告
    private fun warning(name: String): SemanticDiag {
        val w = SemanticDiag(name, Diagnostic.DiagLevel.WARNING)
        context.diagHandler.addWarning(w)
        return w
    }

    // 当前函数返回上下文：期望返回类型 + 返回类型注解位置（不匹配报错的声明方 label 用）
    private data class ReturnContext(
        val expected: Type,
        val declSpan: Span,
        /** 返回值注解的类型来源：把声明方 label 收窄到出错子项（如 `Array<Int>` 的 `Int`） */
        val expectedOrigin: TypeOrigin?,
        /** 可下推给 `return` 表达式的期望类型（注解含本函数类型参数时为 null） */
        val push: ExpectedType?,
    )

    /**
     * 类型注解的声明信息：注解类型 + 类型来源。
     *
     * 形参、`set` 变量、返回值都用它承载「声明方类型」：既用于双向检查下推 [ExpectedType]，
     * 也用于类型不匹配时的声明方 label。
     *
     * @param type 注解类型；无注解时为 [BuiltinType.Unknown]（[isPresent] 为假）
     * @param origin 类型表达式（`Option<Int>`）的来源树
     */
    private class TypeAnnotation(val type: Type, val origin: TypeOrigin?) {
        val isPresent: Boolean get() = type != BuiltinType.Unknown

        companion object {
            /** 无注解 */
            val None = TypeAnnotation(BuiltinType.Unknown, null)
        }
    }

    /**
     * 返回值声明的声明方信息（见 [resultDeclarationOf]）。
     *
     * @param type 声明类型：单结果是该结果类型，多结果是由各结果类型构成的 [Type.TupleType]
     * @param origin 与 [type] 同构的来源树（单结果 = 该类型表达式；多结果 = 以整段声明为根、分量为子项）
     * @param span 声明方 label 的位置：单结果是该结果声明本身（`r : Int` / `Int`），多结果是整段声明
     */
    private class ResultDeclaration(val type: Type, val origin: TypeOrigin?, val span: Span)

    /**
     * 泛型函数登记信息：求解完成后基于已求解的 body 重建 TypeScheme。
     *
     * @param declaredVars 声明处按序分配的类型参数变量（显式实参按此计数/替换）
     * @param envFreeVars 泛化时需排除的外层类型参数索引（声明处的嵌套栈快照）
     */
    private class GenericFnInfo(
        val symbol: Symbol,
        val declaredVars: Seq<Type.Var>,
        val envFreeVars: IntSet,
    )

    // endregion
}