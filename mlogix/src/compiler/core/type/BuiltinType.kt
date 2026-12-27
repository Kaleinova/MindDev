package mlogix.compiler.core.type

import arc.struct.Seq
import mlogix.compiler.core.token.TokenType

/**
 * 内置类型常量与字面量 → 类型的映射。
 *
 * 说明：
 * - 所有内置类型都是 [Type.Con]，结构相等，可直接用 `==` 比较；
 * - [toType] **绝不抛异常**（分析代码无 throw 铁律），未知字面量类型返回 [Type.Dummy]；
 * - [Unknown] / [Dummy] 是 [Type.Unknown] / [Type.Dummy] 的别名，便于调用处语义清晰。
 */
object BuiltinType {
    val Num: Type.Con = Type.Con("Num")
    val Int: Type.Con = Type.Con("Int")
    val Str: Type.Con = Type.Con("Str")
    val Bool: Type.Con = Type.Con("Bool")

    /**
     * 可空类型 `Option<T>`（泛型枚举，`Null` / `Some(T)` 两个变体）。
     *
     * 它取代了旧的 `Null` 类型（D28）：语言里只有「`Option` 的无值变体」这一个"空"的概念，
     * `null` 字面量就是它的惯用拼写，`?T` 就是 `Option<T>` 的糖（D33）。
     * 名称注册见 `Resolver.registerBuiltinOption`；声明形状由 DESUGAR 合成到
     * `HirProgram.prelude`，类型推断再按普通枚举分析。
     */
    val Option: Type.Con = Type.Con("Option")

    /** `Option` 的无值变体名（D28：与值 `null` 同词；**不是**类型名） */
    const val OPTION_NULL_VARIANT = "Null"

    /** `Option` 的载荷变体名：`Option.Some(x)` */
    const val OPTION_SOME_VARIANT = "Some"

    /** `Option` 的变体名，按声明顺序（`Null` 在前，穷尽性反例与诊断按此顺序渲染） */
    fun optionVariants(): Seq<String> = Seq.with(OPTION_NULL_VARIANT, OPTION_SOME_VARIANT)

    /** 数组类型名（类型注解 `: Array` 用）；推断出的数组是 [Type.Arr] */
    val Array: Type.Con = Type.Con("Array")
    val Fn: Type.Con = Type.Con("Fn")
    val Ref: Type.Con = Type.Con("Ref")

    /** 未定类型（尚未被约束） */
    val Unknown: Type = Type.Unknown

    /** 错误类型（诊断已报告，抑制级联错误） */
    val Dummy: Type = Type.Dummy

    /** `Option<[arg]>`：`?T` 与 `null` 字面量的构造入口，避免各处手写 [Type.App] */
    fun optionOf(arg: Type): Type = Type.App(Option, Seq.with(arg))

    /**
     * 将给定的 TokenType 转换为对应的 Type。
     *
     * 注意 `NUM` / `COL` 都必须有类型：一旦返回 [Type.Dummy]，求解器会静默通过
     * （见 [mlogix.compiler.passes.typing.TypeSolver]），等于这些字面量在 `Num` 位置上完全不检查。
     * 颜色值按语言文档「底层上是 `Num`」也归入 [Num]；若将来引入独立的 `Col` 类型，改这里即可。
     *
     * `NULL` 不再映射到任何具名类型（`Null` 已删除）：`null` 的类型是 `Option<α>`，
     * 需要一个新鲜的 `α`，只有推断器能创建，因此在
     * `TypeInferencer` 的字面量分支里专门处理；这里返回 [Unknown] 兜底。
     *
     * @return 已知字面量返回对应类型；未知 token 返回 [Type.Dummy]（绝不抛异常）
     */
    fun toType(tokenType: TokenType): Type {
        return when (tokenType) {
            TokenType.INT -> Int
            // 浮点字面量（`1.5`、`1e3`）与颜色字面量都属浮点族
            TokenType.NUM, TokenType.COL -> Num
            TokenType.TRUE, TokenType.FALSE -> Bool
            TokenType.NULL -> Unknown
            TokenType.STR -> Str
            TokenType.FN -> Fn
            TokenType.UNKNOWN -> Unknown
            else -> Dummy
        }
    }
}
