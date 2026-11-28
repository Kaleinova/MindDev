package mlogix.compiler.core.type

import arc.struct.Seq

/**
 * 类型：不可变的代数结构（对齐 rustc 的 `TyKind` / GHC 的 `Type`）。
 *
 * 设计原则：
 * - **sealed + data class**：结构相等与 hashCode 由编译期生成，`when` 穷尽匹配，
 *   不再靠 String name 或引用相等（`===`）判类型。
 * - **不可变**：字段/方法等附属信息不挂在类型节点上（见 [TypeRegistry] / 未来的类型环境），
 *   类型本身只是纯数据 DAG，可安全缓存、可被多个 Pass 共享。
 * - **[Var] 以 Int 为索引**：指向求解器并查集的槽位，避免 String 分配与字符串哈希。
 * - **[Unknown] 与 [Dummy] 严格分离**：
 *   [Unknown] = "尚未约束，允许继续推断"；[Dummy] = "诊断已报告，后续约束静默通过"（抑制级联错误）。
 */
sealed class Type {

    /** 具名构造类型（内置类型与未来的用户定义类型） */
    data class Con(val name: String) : Type()

    /** 类型变量：index 指向求解器并查集的槽位 */
    data class Var(val index: Int) : Type()

    /** 函数类型 `(params) -> result` */
    data class Func(val params: Seq<Type>, val result: Type) : Type()

    /** 数组类型 `Array<element>`（携带元素类型，不再丢失泛型参数） */
    data class Arr(val element: Type) : Type()

    /** 元组类型 `(T1, T2, ...)` */
    data class TupleType(val elements: Seq<Type>) : Type()

    /**
     * 泛型类型应用 `con<args...>`（如 `Array<Int>`、`Array<Array<T>>`；
     * 未来的用户定义泛型类型同样落在这里）。
     *
     * 说明：
     * - [Arr] 是 `App(Con("Array"), [element])` 的语法糖——数组字面量推断产出的仍是 [Arr]，
     *   合一（[mlogix.compiler.passes.typing.TypeSolver]）中两者互相兼容；
     * - 与 [Func] 一样，`args` 为 [Seq]，结构相等只比较 [con]（具名构造类型），
     *   参数逐元素合一，不依赖 Seq 的值相等。
     */
    data class App(val con: Con, val args: Seq<Type>) : Type()

    /** 未定类型：尚未被约束（允许再次推断） */
    data object Unknown : Type()

    /** 占位类型：错误诊断已报告，抑制级联错误 */
    data object Dummy : Type()

    /**
     * 以 [TypeVisitor] 遍历此类型（默认递归访问子节点）。
     */
    fun accept(visitor: TypeVisitor) {
        visitor.visit(this)
    }

    /**
     * 友好打印类型（用于诊断消息；区别于 data class 自动生成的 `toString`）。
     *
     * 具名类型只打印名字（`Str`、`Option<Int>`、`Point`）：诊断里出现 `Con(Str)`
     * 这种内部表示对使用者毫无意义。类型变量保留内部下标（`Var(3)`），
     * 因为它本来就是「还没推断出来的位置」的内部标识。
     */
    fun pretty(): String = when (this) {
        is Con -> name
        is Var -> "Var($index)"
        is Func -> "(${params.joinToString(", ") { it.pretty() }}) -> ${result.pretty()}"
        is Arr -> "Array<${element.pretty()}>"
        is App -> "${con.name}<${args.joinToString(", ") { it.pretty() }}>"
        is TupleType -> "(${elements.joinToString(", ") { it.pretty() }})"
        Unknown -> "Unknown"
        Dummy -> "Dummy"
    }

    /**
     * 用户可见的类型文本：与 [pretty] 唯一的区别是**未绑定的类型变量**渲染成 `α`。
     *
     * `Var(3)` 是求解器内部下标，出现在面向用户的诊断里只会像编译器 bug
     * （`set n : Num = null` 会报「实际 `Option<Var(22)>`」）；而 `α` 恰好与设计文档里
     * 「`null : Option<α>`」的说法一致。内部表（[mlogix.compiler.core.symbol.SymbolTable.pretty]）
     * 仍用 [pretty]，保留可诊断的下标。
     */
    fun prettyUser(): String = when (this) {
        is Con -> name
        is Var -> "α"
        is Func -> "(${params.joinToString(", ") { it.prettyUser() }}) -> ${result.prettyUser()}"
        is Arr -> "Array<${element.prettyUser()}>"
        is App -> "${con.name}<${args.joinToString(", ") { it.prettyUser() }}>"
        is TupleType -> "(${elements.joinToString(", ") { it.prettyUser() }})"
        Unknown -> "Unknown"
        Dummy -> "Dummy"
    }
}

