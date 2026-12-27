package mlogix.compiler.passes.desugar

import arc.struct.Seq
import mlogix.compiler.ast.Expr
import mlogix.compiler.ast.Pattern
import mlogix.compiler.ast.Stmt
import mlogix.compiler.core.CompilerContext
import mlogix.compiler.core.span.Span
import mlogix.compiler.core.symbol.DefId
import mlogix.compiler.core.token.Token
import mlogix.compiler.core.token.TokenType
import mlogix.compiler.core.type.BuiltinType
import mlogix.compiler.ir.ResolutionResult
import mlogix.compiler.ir.hir.*

/**
 * L0 AST → L1 HIR。
 *
 * 输入必须已经过 RESOLUTION：所有值位置/类型位置的标识符都已带 [mlogix.compiler.core.symbol.DefId]，
 * 本 pass 既不查作用域也不改名字，只做「语法形态归一化 + 建新树」：
 * - 丢弃 `use`（模块导入属于 L0，不进入 HIR）；
 * - `for` / `while` 归一化为 [HirStmt.Loop]，标号变成字符串；
 * - `break` / `continue` 只保留目标标号；
 * - 顶层 `Program` 展平为 [HirProgram.stmts]。
 *
 * 注意：这里**复制** AST 而不是复用节点。类型推断会就地补全嵌套成员访问的 DefId，
 * 若复用节点会把 L0 AST 也改掉；同时保证 HIR 各节点有自己独立的语义字段。
 */
class Desugarer(@Suppress("unused") private val context: CompilerContext) {
    fun lower(result: ResolutionResult): HirProgram {
        val ast = result.ast
        val stmts = when (ast) {
            is Stmt.Program -> lowerStmts(ast.stmts)
            else -> Seq.with(lowerStmt(ast) ?: HirStmt.Block(ast.span, Seq(0)))
        }
        val prelude = Seq<HirStmt>(1)
        lowerBuiltinOption(result)?.let { prelude.add(it) }
        return HirProgram(stmts, ast.span, result.symbolTable, result.rootScope, prelude)
    }

    /**
     * 把 RESOLUTION 分配了 DefId 的内置 `Option<T>` 合成成普通 HIR 枚举。
     *
     * 这样 TYPE_INFERENCE 不需要为内置枚举写特殊分支：`Option` 的泛型形参、变体载荷
     * 与用户声明的 `enum Option<T> { Null, Some(T) }` 走完全相同的分析路径。
     */
    private fun lowerBuiltinOption(result: ResolutionResult): HirStmt.Enum? {
        val info = result.builtinOption ?: return null
        val enumSymbol = result.symbolTable.get(info.enumDefId) ?: return null
        val typeParamSymbol = result.symbolTable.get(info.typeParamDefId) ?: return null
        val typeParam = builtinIdentifier(typeParamSymbol.name, typeParamSymbol.span, typeParamSymbol.id)

        val variants = Seq<HirStmt.Enum.EnumVariant>(BuiltinType.optionVariants().size)
        for (variantName in BuiltinType.optionVariants()) {
            val variantDefId = info.variantDefIds.get(variantName) ?: continue
            val variantSymbol = result.symbolTable.get(variantDefId) ?: continue
            val variant = builtinIdentifier(variantName, variantSymbol.span, variantDefId)
            if (variantName == BuiltinType.OPTION_SOME_VARIANT) {
                val payload = builtinIdentifier(typeParamSymbol.name, typeParamSymbol.span, typeParamSymbol.id)
                variants.add(HirStmt.Enum.EnumVariant.Tuple(variantSymbol.span, variant, Seq.with(payload)))
            } else {
                variants.add(HirStmt.Enum.EnumVariant.Unit(variantSymbol.span, variant))
            }
        }

        val enumName = builtinIdentifier(enumSymbol.name, enumSymbol.span, enumSymbol.id)
        return HirStmt.Enum(enumSymbol.span, enumName, Seq.with(typeParam), variants).also {
            it.defId = enumSymbol.id
        }
    }

    private fun builtinIdentifier(name: String, span: Span, defId: DefId): HirExpr.Identifier {
        val token = Token(span, TokenType.IDENTIFIER, name)
        return HirExpr.Identifier(span, token, Seq(0)).also { it.defId = defId }
    }

    private fun lowerStmts(stmts: Seq<Stmt>): Seq<HirStmt> {
        val result = Seq<HirStmt>(stmts.size)
        for (stmt in stmts) lowerStmt(stmt)?.let { result.add(it) }
        return result
    }

    /** 返回 null 表示该 AST 语句在 HIR 中没有对应节点（目前只有 `use`）。 */
    private fun lowerStmt(stmt: Stmt?): HirStmt? {
        if (stmt == null) return null
        return when (stmt) {
            is Stmt.Program -> HirStmt.Block(stmt.span, lowerStmts(stmt.stmts))
            is Stmt.Use -> null
            is Stmt.Block -> HirStmt.Block(stmt.span, lowerStmts(stmt.stmts))
            is Stmt.ExprStmt -> HirStmt.ExprStmt(stmt.span, lowerExpr(stmt.expr))
            is Stmt.If -> HirStmt.If(
                stmt.span,
                lowerExpr(stmt.condition),
                lowerStmt(stmt.thenBranch),
                lowerStmt(stmt.elseBranch),
            )

            is Stmt.Match -> HirStmt.Match(
                stmt.span,
                lowerExpr(stmt.scrutinee),
                stmt.branches?.let { branches ->
                    val result = Seq<HirStmt.Match.MatchBranch>(branches.size)
                    for (branch in branches) {
                        result.add(
                            HirStmt.Match.MatchBranch(
                                branch.span,
                                lowerPattern(branch.pattern),
                                lowerStmt(branch.body),
                            )
                        )
                    }
                    result
                },
            )

            is Stmt.For -> lowerFor(stmt)
            is Stmt.While -> HirStmt.Loop(
                stmt.span,
                labelName(stmt.flag),
                LoopKind.WHILE,
                null,
                null,
                lowerExpr(stmt.expr),
                lowerStmt(stmt.body),
            )

            is Stmt.Break -> HirStmt.Break(stmt.span, labelName(stmt.flag))
            is Stmt.Continue -> HirStmt.Continue(stmt.span, labelName(stmt.flag))
            is Stmt.Fn -> lowerFn(stmt)
            is Stmt.Return -> HirStmt.Return(stmt.span, stmt.expr?.let { lowerExpr(it) })
            is Stmt.Assign -> HirStmt.Assign(
                stmt.span,
                lowerExpr(stmt.`var`),
                stmt.operator,
                lowerExpr(stmt.value),
            )

            is Stmt.SetVar -> {
                // SetVar.var 与 Assign.var 在 AST 里就是同一个节点：HIR 里也保持共享，
                // 这样类型推断给左值表达式写回的类型对两层都可见（否则会多出一个未解的占位类型）。
                val variable = lowerExpr(stmt.`var`)
                val assign = stmt.assign?.let {
                    HirStmt.Assign(it.span, variable, it.operator, lowerExpr(it.value))
                }
                HirStmt.SetVar(stmt.span, variable, assign)
            }

            is Stmt.Struct -> {
                val name = lowerIdentifier(stmt.name)
                name.defId = stmt.defId
                HirStmt.Struct(
                    stmt.span,
                    name,
                    stmt.typeParams?.let { lowerIdentifiers(it) },
                    lowerStructFields(stmt.fields),
                    lowerMethods(stmt.methods),
                ).also { it.defId = stmt.defId }
            }

            is Stmt.Enum -> {
                val name = lowerIdentifier(stmt.name)
                name.defId = stmt.defId
                HirStmt.Enum(
                    stmt.span,
                    name,
                    stmt.typeParams?.let { lowerIdentifiers(it) },
                    lowerEnumVariants(stmt.variants),
                ).also { it.defId = stmt.defId }
            }

            else -> null
        }
    }

    private fun lowerFor(stmt: Stmt.For): HirStmt.Loop {
        val binding = stmt.varDecl?.let { lowerIdentifier(it) }
        val source = stmt.expr?.let { lowerExpr(it) }
        val kind = when {
            binding != null && source != null -> LoopKind.FOR_IN
            binding != null -> LoopKind.FOR_BINDING
            source != null -> LoopKind.FOR_REPEAT
            else -> LoopKind.FOR_BINDING
        }
        return HirStmt.Loop(
            stmt.span,
            labelName(stmt.flag),
            kind,
            binding,
            source,
            null,
            lowerStmt(stmt.body),
        )
    }

    private fun lowerFn(stmt: Stmt.Fn): HirStmt.Fn {
        val result = HirStmt.Fn(
            stmt.span,
            stmt.name,
            stmt.typeParams?.let { lowerIdentifiers(it) },
            stmt.params?.let { lowerExprs(it) },
            stmt.results?.let { lowerExprs(it) },
            lowerStmt(stmt.body),
        )
        result.defId = stmt.defId
        return result
    }

    private fun lowerMethods(methods: Seq<Stmt.Fn>): Seq<HirStmt.Fn> {
        val result = Seq<HirStmt.Fn>(methods.size)
        for (method in methods) result.add(lowerFn(method))
        return result
    }

    private fun lowerStructFields(fields: Seq<Stmt.Struct.StructField>): Seq<HirStmt.Struct.StructField> {
        val result = Seq<HirStmt.Struct.StructField>(fields.size)
        for (field in fields) {
            val lowered = HirStmt.Struct.StructField(
                field.span,
                lowerIdentifier(field.name),
                field.type?.let { lowerTypeAnnotation(it) },
                field.default?.let { lowerExpr(it) },
            )
            lowered.defId = field.defId
            lowered.name.defId = field.defId
            result.add(lowered)
        }
        return result
    }

    private fun lowerEnumVariants(variants: Seq<Stmt.Enum.EnumVariant>): Seq<HirStmt.Enum.EnumVariant> {
        val result = Seq<HirStmt.Enum.EnumVariant>(variants.size)
        for (variant in variants) {
            result.add(
                when (variant) {
                    is Stmt.Enum.EnumVariant.Unit -> HirStmt.Enum.EnumVariant.Unit(
                        variant.span,
                        lowerIdentifier(variant.name),
                    )

                    is Stmt.Enum.EnumVariant.Tuple -> HirStmt.Enum.EnumVariant.Tuple(
                        variant.span,
                        lowerIdentifier(variant.name),
                        lowerExprs(variant.fields),
                    )

                    is Stmt.Enum.EnumVariant.Struct -> HirStmt.Enum.EnumVariant.Struct(
                        variant.span,
                        lowerIdentifier(variant.name),
                        lowerExprs(variant.fields),
                    )
                }
            )
        }
        return result
    }

    private fun lowerExpr(expr: Expr): HirExpr = when (expr) {
        is Expr.Literal -> HirExpr.Literal(expr.token)
        is Expr.Identifier -> lowerIdentifier(expr)
        is Expr.SelfRef -> HirExpr.SelfRef(expr.span).also { it.instanceDefId = expr.instanceDefId }
        is Expr.Tuple -> HirExpr.Tuple(expr.span, lowerExprs(expr.elements))
        is Expr.TypeAnnotation -> lowerTypeAnnotation(expr)
        is Expr.Unary -> HirExpr.Unary(expr.operator, lowerExpr(expr.expr))
        is Expr.Binary -> HirExpr.Binary(
            lowerExpr(expr.left),
            expr.operator,
            lowerExpr(expr.right),
        )

        is Expr.Array -> HirExpr.Array(expr.span, lowerExprs(expr.elements))
        is Expr.Index -> HirExpr.Index(expr.span, lowerExpr(expr.list), lowerExpr(expr.index))
        is Expr.Range -> HirExpr.Range(
            expr.span,
            expr.left?.let { lowerExpr(it) },
            expr.operator,
            expr.right?.let { lowerExpr(it) },
        )

        is Expr.Call -> HirExpr.Call(expr.span, lowerExpr(expr.callee), lowerExprs(expr.args))
        is Expr.Get -> HirExpr.Get(lowerExpr(expr.obj), lowerExpr(expr.field))
        is Expr.Dummy -> HirExpr.Dummy(expr.span)
        else -> HirExpr.Dummy(expr.span)
    }

    private fun lowerExprs(exprs: Seq<Expr>): Seq<HirExpr> {
        val result = Seq<HirExpr>(exprs.size)
        for (expr in exprs) result.add(lowerExpr(expr))
        return result
    }

    private fun lowerIdentifier(identifier: Expr.Identifier): HirExpr.Identifier {
        val result = HirExpr.Identifier(
            identifier.span,
            identifier.token,
            lowerIdentifiers(identifier.generics),
        )
        result.defId = identifier.defId
        return result
    }

    private fun lowerIdentifiers(identifiers: Seq<Expr.Identifier>?): Seq<HirExpr.Identifier> {
        if (identifiers == null) return Seq(0)
        val result = Seq<HirExpr.Identifier>(identifiers.size)
        for (identifier in identifiers) result.add(lowerIdentifier(identifier))
        return result
    }

    private fun lowerTypeAnnotation(annotation: Expr.TypeAnnotation): HirExpr.TypeAnnotation =
        HirExpr.TypeAnnotation(lowerExpr(annotation.expr), lowerExprs(annotation.types))

    private fun lowerPattern(pattern: Pattern): HirPattern = when (pattern) {
        is Pattern.Wildcard -> HirPattern.Wildcard(pattern.span)
        is Pattern.Binding -> HirPattern.Binding(pattern.span, lowerIdentifier(pattern.name)).also {
            it.defId = pattern.defId
        }

        is Pattern.Variant -> HirPattern.Variant(
            pattern.span,
            lowerExpr(pattern.path) as HirExpr.Get,
            lowerPatterns(pattern.args),
        )

        is Pattern.Null -> HirPattern.Null(pattern.span)
    }

    private fun lowerPatterns(patterns: Seq<Pattern>): Seq<HirPattern> {
        val result = Seq<HirPattern>(patterns.size)
        for (pattern in patterns) result.add(lowerPattern(pattern))
        return result
    }

    private fun labelName(flag: Expr.Identifier?): String? {
        if (flag == null) return null
        return (flag.token.literal as? String) ?: flag.token.type.toString()
    }
}
