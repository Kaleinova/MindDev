package mlogix.compiler.semantics

import arc.struct.Seq
import mlogix.compiler.core.type.BuiltinType
import mlogix.compiler.core.type.Type
import mlogix.compiler.support.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * `Option<T>` 落地面（设计文档 11.3 / R12）的验收测试。
 *
 * 三条正例（11.3 验收标准）：
 * 1. `fn f(x: ?Num) -> ?Num` 能编译；
 * 2. `Array<?Unit>`（这里用 `Array<?Num>`）能编译——`?` 是任意位置的类型前缀（D33）；
 * 3. `match o { null => …, Option.Some(v) => … }` 能编译。
 *
 * 三条反例：
 * 1. `x: Null` 报错（`Null` 只是 `Option` 的变体，D28）；
 * 2. `A | B` 报错（联合类型不支持，且在 parser 报，D34）；
 * 3. `Option<Option<Num>>` 报错（null-niche 塌陷，D32）。
 */
class OptionTest : CompilerTestBase() {

    private fun optionOf(arg: Type): Type = Type.App(BuiltinType.Option, Seq.with(arg))

    // ========== 正例 ==========

    @Test
    fun `nullable parameter and return type desugar to option`() {
        val result = analyzeFile("""fn f(x: ?Num) -> ?Num { return x }""")
        result.assertNoDiagnostics()
        assertEquals(
            Type.Func(Seq.with(optionOf(BuiltinType.Num)), optionOf(BuiltinType.Num)),
            result.typeOf("f"),
        )
    }

    @Test
    fun `question mark nests inside type arguments`() {
        // `?` 是类型前缀（D33），可以出现在类型实参位置，也可以套在泛型类型外面
        analyzeFile(
            """
            fn f(xs: Array<?Num>) -> ?Array<?Num> { return null }
            """.trimIndent()
        ).assertNoDiagnostics()
    }

    @Test
    fun `null pattern and some arm cover the whole option`() {
        analyzeFile(
            """
            fn unwrapOr(o: ?Num, fallback: Num) -> Num {
                match o {
                    null -> { return fallback }
                    Option.Some(v) -> { return v }
                }
            }
            """.trimIndent()
        ).assertNoDiagnostics()
    }

    @Test
    fun `null literal has the option type`() {
        val result = analyzeFile("""set x : ?Num = null""")
        result.assertNoDiagnostics()
        assertEquals(optionOf(BuiltinType.Num), result.typeOf("x"))
    }

    @Test
    fun `null is a valid payload of an option`() {
        // `null` 是 `Option.Null` 本身，可以直接作为另一个 `Option<T>` 的初值（数值载荷）
        analyzeFile(
            """
            fn f(x: ?Num) -> ?Num { return null }
            set y : ?Num = f(null)
            """.trimIndent()
        ).assertNoDiagnostics()
    }

    @Test
    fun `nullable struct field and variant payload are supported`() {
        // 类型表达式只有一处实现：结构体字段、变体载荷、形参、返回值都走同一条 path
        analyzeFile(
            """
            struct Holder {
                note: ?Str
            }
            enum Maybe<T> {
                Nothing
                Just(?T)
            }
            set h = Holder(null)
            set m = Maybe.Just(null)
            """.trimIndent()
        ).assertNoDiagnostics()
    }

    // ========== 反例 ==========

    @Test
    fun `Null is a variant not a type`() {
        val result = analyzeFile("""fn f(x: Null) -> Int { return 0 }""")
        val error = result.assertSingleError("diag.null-is-variant")
        error.assertLabelSourceTexts(result.source, "Null")
    }

    @Test
    fun `union type is a syntax error`() {
        val result = analyzeFile("""fn f(x: Int | Str) -> Int { return 0 }""")
        val error = result.assertSingleError("diag.union-not-supported")
        error.assertLabelSourceTexts(result.source, "Int | Str")
    }

    @Test
    fun `nested option is rejected`() {
        val result = analyzeFile("""fn f(x: Option<Option<Num>>) -> Int { return 0 }""")
        val error = result.assertSingleError("diag.nested-option")
        error.assertLabelSourceTexts(result.source, "Option<Option<Num>>")
    }

    @Test
    fun `nested option is also rejected through the question mark sugar`() {
        // `?Option<T>` 与 `Option<?T>` 是同一种嵌套，一起拒绝
        analyzeFile("""fn f(x: ?Option<Num>) -> Int { return 0 }""")
            .assertSingleError("diag.nested-option")
        analyzeFile("""fn f(x: Option<?Num>) -> Int { return 0 }""")
            .assertSingleError("diag.nested-option")
    }

    @Test
    fun `question mark needs a type atom`() {
        // `-> ?` 不再表示「可空任意」（`Null` 已删除）：必须写清楚载荷类型
        analyzeFile("""fn f() -> ? { return null }""")
            .assertHasError("diag.miss-type")
    }

    @Test
    fun `option is not a plain number`() {
        // 顺带关掉「`null == 0` 为真」的老洞：`Option<α>` 不能当 `Num` 用。
        // 未绑定的类型变量在诊断里显示成 `α`（不是内部的 `Var(22)`）
        analyzeFile("""set n : Num = null""")
            .assertSingleError("diag.type-mismatch", "Option<α>", "Num")
    }

    @Test
    fun `option cannot be redeclared`() {
        // `Option` 是 prelude 里的内置类型（R16），重复声明在 Resolver 就报错
        analyzeFile("""enum Option<T> { Null, Some(T) }""")
            .assertSingleError("diag.duplicate-definition", "Option")
    }
}
