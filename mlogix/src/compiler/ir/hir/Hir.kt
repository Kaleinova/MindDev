package mlogix.compiler.ir.hir

import arc.struct.Seq
import mlogix.compiler.core.span.Span
import mlogix.compiler.core.span.Spanned
import mlogix.compiler.core.symbol.DefId
import mlogix.compiler.core.symbol.Scope
import mlogix.compiler.core.symbol.SymbolTable
import mlogix.compiler.core.token.Token
import mlogix.compiler.core.type.BuiltinType
import mlogix.compiler.core.type.Type
import mlogix.compiler.core.type.TypeOrigin

/**
 * L1 HIR：语义层语法树。
 *
 * 与 L0 AST 的边界（见 docs/design/compiler-architecture.md 6.1）：
 * - 所有名字都已由 [mlogix.compiler.passes.resolution.Resolver] 解析成 [DefId]；
 * - `use` 已消失，`for`/`while` 已归一化成 [HirStmt.Loop]；
 * - 方法调用的隐式接收者、裸字段名访问已在 Resolver 中改写为显式 `self`；
 * - 类型标注保留为类型表达式（[HirExpr.TypeAnnotation] / 类型实参），
 *   由类型推断补上每个表达式最终的语义类型（[HirExpr.type]）。
 *
 * M0 阶段沿用现有的 [Type] 作为 HIR 的语义类型载体（包含推断期的
 * [Type.Var]）。这避免了在 M0 中复制一整套类型系统；等泛型单态化
 * （MONOMORPHIZE）落地后，HIR 上的表达式类型都必须是具体类型。
 *
 * 本类同时是「作用域 + 符号表」的携带者：类型推断及后续 pass 通过
 * [symbolTable] 按 DefId 查询定义，不再接触 L0 AST。
 */
class HirProgram(
    /** 顶层语句，保持源码顺序（函数、结构体、枚举、全局 set 等）。 */
    val stmts: Seq<HirStmt>,
    val span: Span,
    val symbolTable: SymbolTable,
    val rootScope: Scope,
    /**
     * 预置声明（当前只有 `Option<T>`）：它们有符号表里的 [DefId]，但不是源文件语句。
     * 类型推断与声明索引按「prelude → stmts」顺序处理。
     */
    val prelude: Seq<HirStmt> = Seq(0),
) {
    /** 顶层函数声明（按源码顺序）。 */
    val functions: Seq<HirStmt.Fn> = collectFns(stmts)

    /** 顶层结构体声明（按源码顺序）。 */
    val structs: Seq<HirStmt.Struct> = collectStructs(stmts)

    /** 顶层枚举声明（按源码顺序）。 */
    val enums: Seq<HirStmt.Enum> = collectEnums(stmts)

    /**
     * 外部链接声明。`extern` 尚未进入语言，M0 固定为空；字段先占位，
     * 供后续 LAYOUT / PARTITION 阶段使用。
     */
    val links: Seq<HirLink> = Seq(0)

    private companion object {
        fun collectFns(stmts: Seq<HirStmt>): Seq<HirStmt.Fn> {
            val result = Seq<HirStmt.Fn>(2)
            for (stmt in stmts) if (stmt is HirStmt.Fn) result.add(stmt)
            return result
        }

        fun collectStructs(stmts: Seq<HirStmt>): Seq<HirStmt.Struct> {
            val result = Seq<HirStmt.Struct>(2)
            for (stmt in stmts) if (stmt is HirStmt.Struct) result.add(stmt)
            return result
        }

        fun collectEnums(stmts: Seq<HirStmt>): Seq<HirStmt.Enum> {
            val result = Seq<HirStmt.Enum>(2)
            for (stmt in stmts) if (stmt is HirStmt.Enum) result.add(stmt)
            return result
        }
    }
}

/** `extern name[: Type]` 的 HIR 形态（parser 尚未实现 `extern`，当前恒为空表）。 */
data class HirLink(
    val span: Span,
    val name: String,
    val type: HirExpr.TypeAnnotation?,
)

/**
 * HIR 语句。
 *
 * 与 AST 的 `Stmt` 相比：没有 `Program`（由 [HirProgram] 承载）、没有 `Use`，
 * 也没有 `For` / `While`（统一降为 [Loop]）。`Break` / `Continue` 的目标已从
 * 标识符归一化为循环标签字符串。
 */
sealed class HirStmt(open val span: Span) : Spanned {
    override fun span(): Span = span

    data class Block(override val span: Span, val stmts: Seq<HirStmt>) : HirStmt(span)

    data class ExprStmt(override val span: Span, val expr: HirExpr) : HirStmt(span)

    data class If(
        override val span: Span,
        val condition: HirExpr,
        val thenBranch: HirStmt?,
        val elseBranch: HirStmt?,
    ) : HirStmt(span)

    data class Match(
        override val span: Span,
        val scrutinee: HirExpr,
        val branches: Seq<MatchBranch>?,
    ) : HirStmt(span) {
        data class MatchBranch(
            val span: Span,
            val pattern: HirPattern,
            val body: HirStmt?,
        ) : Spanned {
            override fun span(): Span = span
        }
    }

    /**
     * 所有循环的统一形态。
     *
     * `while` / `for i in xs` / `for n` / `for i` 在 HIR 里都是同一个
     * [Loop] 节点，仅由 [kind] 区分迭代语义；循环标号保存在 [label]，
     * `break`/`continue` 用标签字符串引用它。
     */
    data class Loop(
        override val span: Span,
        val label: String?,
        val kind: LoopKind,
        /** `for i in xs` / `for i` 的循环变量；`while` 与 `for n` 没有 */
        val binding: HirExpr.Identifier?,
        /** `for i in xs` 的 `xs`，或 `for n` 的 `n`；`while` 没有 */
        val source: HirExpr?,
        /** `while` 的条件；其余循环为 null */
        val condition: HirExpr?,
        val body: HirStmt?,
    ) : HirStmt(span)

    data class Break(override val span: Span, val target: String?) : HirStmt(span)

    data class Continue(override val span: Span, val target: String?) : HirStmt(span)

    data class Fn(
        override val span: Span,
        val name: Token?,
        val typeParams: Seq<HirExpr.Identifier>?,
        val params: Seq<HirExpr>?,
        val results: Seq<HirExpr>?,
        val body: HirStmt?,
    ) : HirStmt(span) {
        var defId: DefId? = null
    }

    data class Return(override val span: Span, val expr: HirExpr?) : HirStmt(span)

    data class Assign(
        override val span: Span,
        val `var`: HirExpr,
        val operator: Token,
        val value: HirExpr,
    ) : HirStmt(span)

    data class SetVar(
        override val span: Span,
        val `var`: HirExpr,
        val assign: Assign?,
    ) : HirStmt(span)

    data class Struct(
        override val span: Span,
        val name: HirExpr.Identifier,
        val typeParams: Seq<HirExpr.Identifier>?,
        val fields: Seq<StructField>,
        val methods: Seq<Fn>,
    ) : HirStmt(span) {
        var defId: DefId? = null

        data class StructField(
            val span: Span,
            val name: HirExpr.Identifier,
            val type: HirExpr.TypeAnnotation?,
            val default: HirExpr?,
        ) : Spanned {
            override fun span(): Span = span

            var defId: DefId? = null

            /** 类型推断后字段的语义类型（构造器检查与成员访问代入使用）。 */
            var semanticType: Type? = null

            /** 字段类型注解的来源树（诊断定位用）。 */
            var typeOrigin: TypeOrigin? = null
        }
    }

    data class Enum(
        override val span: Span,
        val name: HirExpr.Identifier,
        val typeParams: Seq<HirExpr.Identifier>?,
        val variants: Seq<EnumVariant>,
    ) : HirStmt(span) {
        var defId: DefId? = null

        fun fieldsOf(variant: EnumVariant): Seq<HirExpr> = when (variant) {
            is EnumVariant.Unit -> Seq(0)
            is EnumVariant.Tuple -> variant.fields
            is EnumVariant.Struct -> variant.fields
        }

        sealed class EnumVariant(open val span: Span) : Spanned {
            override fun span(): Span = span

            abstract val name: HirExpr.Identifier

            /** 类型推断后变体载荷的字段名与来源树（诊断定位用）。 */
            var payload: VariantPayload? = null

            data class Unit(override val span: Span, override val name: HirExpr.Identifier) : EnumVariant(span)

            data class Tuple(
                override val span: Span,
                override val name: HirExpr.Identifier,
                val fields: Seq<HirExpr>,
            ) : EnumVariant(span)

            data class Struct(
                override val span: Span,
                override val name: HirExpr.Identifier,
                val fields: Seq<HirExpr>,
            ) : EnumVariant(span)
        }
    }
}

/** 循环种类：与 `for`/`while` 的三种源码形态一一对应。 */
enum class LoopKind {
    /** `while cond { ... }` */
    WHILE,

    /** `for item in source { ... }` */
    FOR_IN,

    /** `for repeatCount { ... }` */
    FOR_REPEAT,

    /** `for item { ... }`（无迭代源的循环变量形态） */
    FOR_BINDING,
}

/**
 * HIR 表达式。
 *
 * [type] 在类型推断期间由 [mlogix.compiler.passes.typing.TypeInferencer]
 * 写入（先记录推断期的类型，求解完成后替换为求解终态）。它不参与 data class
 * 的相等性，和 AST 上的 `defId` 一样是「pass 填充的语义字段」。
 */
sealed class HirExpr(open val span: Span) : Spanned {
    override fun span(): Span = span

    var type: Type = BuiltinType.Unknown

    data class Literal(val token: Token) : HirExpr(token.span())

    data class Identifier(
        override val span: Span,
        val token: Token,
        val generics: Seq<Identifier> = Seq(0),
    ) : HirExpr(span) {
        constructor(token: Token) : this(token.span, token)

        var defId: DefId? = null
    }

    data class SelfRef(override val span: Span) : HirExpr(span) {
        var instanceDefId: DefId? = null
    }

    data class Tuple(override val span: Span, val elements: Seq<HirExpr>) : HirExpr(span)

    /**
     * 类型标注（类型位置的表达式，不是运行期算子）。
     *
     * 保留到类型推断，是因为 `?T` / `Array<T>` / 泛型实参的展开需要
     * Resolver 已填好的类型 DefId；推断结束后 HIR 上的每个表达式都有
     * 求解后的类型，后续层不会再读取这个节点。
     */
    data class TypeAnnotation(
        val expr: HirExpr,
        val types: Seq<HirExpr>,
    ) : HirExpr(Span.between(expr, types[types.size - 1]))

    data class Unary(val operator: Token, val expr: HirExpr) : HirExpr(Span.between(operator, expr))

    data class Binary(
        val left: HirExpr,
        val operator: Token,
        val right: HirExpr,
    ) : HirExpr(Span.between(left, right))

    data class Array(override val span: Span, val elements: Seq<HirExpr>) : HirExpr(span)

    data class Index(override val span: Span, val list: HirExpr, val index: HirExpr) : HirExpr(span)

    data class Range(
        override val span: Span,
        val left: HirExpr?,
        val operator: Token,
        val right: HirExpr?,
    ) : HirExpr(span)

    data class Call(
        override val span: Span,
        var callee: HirExpr,
        val args: Seq<HirExpr>,
    ) : HirExpr(span)

    data class Get(val obj: HirExpr, val field: HirExpr) : HirExpr(Span.between(obj, field))

    data class Dummy(override val span: Span) : HirExpr(span)
}

/** HIR 模式：与 Parser/Resolver 之后的模式一一对应，只是名字已换成 DefId。 */
sealed class HirPattern(open val span: Span) : Spanned {
    override fun span(): Span = span

    data class Wildcard(override val span: Span) : HirPattern(span)

    data class Binding(override val span: Span, val name: HirExpr.Identifier) : HirPattern(span) {
        var defId: DefId? = null
    }

    data class Variant(
        override val span: Span,
        val path: HirExpr.Get,
        val args: Seq<HirPattern>,
    ) : HirPattern(span)

    data class Null(override val span: Span) : HirPattern(span)
}
