package mlogix.compiler.semantics

import mlogix.compiler.core.token.TokenType
import mlogix.compiler.support.CompilerTestBase
import mlogix.util.I18N
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * match 模式匹配的语义：模式类型检查（绑定/载荷/枚举一致）、
 * 穷尽性（枚举，缺失=错误）、冗余分支（告警）、绑定名撞变体名（告警）。
 *
 * 设计约定（见 `docs/grammar/fast-learning.md` §12）：
 * - 模式只有 `_`、裸标识符绑定、`枚举名.变体(...)` 三种（无字面量模式）；
 * - 裸标识符一律是**绑定**（Rust 风格），要匹配变体必须写全 `枚举名.变体`。
 */
class MatchTest : CompilerTestBase() {

    /**
     * `Option<T> { Null, Some(T) }` 已是**内置枚举**（D26 / R16），测试里不再自己声明
     * （重复声明会报重复定义）。保留这个空串只是让各用例的模板结构不变。
     */
    private val optionEnum = ""

    // ========== 正例 ==========

    @Test
    fun `wildcard and variant arms cover an enum`() {
        assertEquals(
            0,
            errors(
                """
                $optionEnum
                set o = Option.Null
                match o {
                    Option.Null -> { }
                    Option.Some(x) -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `wildcard makes the match exhaustive`() {
        assertEquals(
            0,
            errors(
                """
                $optionEnum
                set o = Option.Some(1)
                match o {
                    Option.Some(x) -> { }
                    _ -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `payload binding gets the payload type`() {
        assertEquals(
            0,
            errors(
                """
                $optionEnum
                set o = Option.Some(1)
                match o {
                    Option.Some(x) -> { set n : Int = x }
                    Option.Null -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `binding pattern is irrefutable and binds the whole value`() {
        assertEquals(
            0,
            errors(
                """
                $optionEnum
                set o = Option.Some(1)
                match o {
                    z -> { set same : Option<Int> = z }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `nested variant patterns are matched recursively`() {
        assertEquals(
            0,
            errors(
                """
                $optionEnum
                set oo = Option.Some(Option.Null)
                match oo {
                    Option.Null -> { }
                    Option.Some(Option.Null) -> { }
                    Option.Some(Option.Some(y)) -> { set n : Int = y }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `non enum scrutinee only needs a fallback arm`() {
        assertEquals(
            0,
            errors(
                """
                set n = 1
                match n {
                    _ -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `struct variant payload binds positionally`() {
        assertEquals(
            0,
            errors(
                """
                enum Shape {
                    Point
                    Rect { width: Int, height: Int }
                }
                set s = Shape.Rect(1, 2)
                match s {
                    Shape.Point -> { }
                    Shape.Rect(w, h) -> { set a : Int = w; set b : Int = h }
                }
                """.trimIndent()
            )
        )
    }

    // ========== 绑定与作用域 ==========

    @Test
    fun `binding is not visible outside its arm`() {
        // 分支体外的 `x` 未声明 → 1 个错误；同时穷尽性满足
        assertEquals(
            1,
            errors(
                """
                $optionEnum
                set o = Option.Some(1)
                match o {
                    Option.Some(x) -> { }
                    Option.Null -> { }
                }
                set n = x
                """.trimIndent()
            )
        )
    }

    @Test
    fun `binding does not leak into the next arm`() {
        assertEquals(
            1,
            errors(
                """
                $optionEnum
                set o = Option.Some(1)
                match o {
                    Option.Some(x) -> { }
                    Option.Null -> { set n = x }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `binding may shadow an outer variable`() {
        assertEquals(
            0,
            errors(
                """
                $optionEnum
                set x = 1
                set o = Option.Some("s")
                match o {
                    Option.Some(x) -> { set s : Str = x }
                    Option.Null -> { }
                }
                """.trimIndent()
            )
        )
    }

    // ========== 模式类型检查 ==========

    @Test
    fun `variant pattern of a different enum is rejected`() {
        // 用户可见的关键行为：错误模式（`Other.Blue` 对 `Color`）只报一条类型不匹配，
        // 不得再因为它叠一条「分支不可达」告警（`Color.Red` 依然是可达的）。
        analyze(
            """
            enum Color {
                Red
            }
            enum Other {
                Blue
            }
            set c = Color.Red
            match c {
                Other.Blue -> { }
                Color.Red -> { }
            }
            """.trimIndent()
        )

        assertEquals(1, context.diagHandler.errorNum(), "应只有类型不匹配一个错误")
        assertEquals(0, context.diagHandler.warningNum(), "不应再有「分支不可达」告警")

        val errors = context.diagHandler.errors.joinToString("\n") { it.message }
        val mismatch = I18N.bundle.format("diag.type-mismatch", "Other", "Color")
        assertTrue(errors.contains(mismatch), "应报类型不匹配，实际:\n$errors")
    }

    @Test
    fun `a variant of a different enum does not cover a same named variant`() {
        // `Other.Blue` 与 `Color.Blue` 只是同名：前者匹配不到 `Color` 的取值，类型检查已就地
        // 报「类型不匹配」。覆盖性分析的前提（每个模式都是本枚举的取值之一）随之被破坏，
        // 因此不得再叠可达性/穷尽性结论——否则同名变体会把 `Color.Blue` 算作已覆盖。
        analyze(
            """
            enum Color {
                Red
                Blue
            }
            enum Other {
                Blue
            }
            set c = Color.Red
            match c {
                Color.Red -> { }
                Other.Blue -> { }
            }
            """.trimIndent()
        )

        assertEquals(1, context.diagHandler.errorNum(), "应只有类型不匹配一个错误")
        assertEquals(0, context.diagHandler.warningNum(), "错误模式不得再触发不可达告警")

        val warnings = context.diagHandler.warnings.joinToString("\n") { it.message }
        assertTrue(
            !warnings.contains(I18N.bundle.get("diag.unreachable-arm")),
            "类型不匹配的模式不应再报「不可达」，实际:\n$warnings",
        )
    }

    @Test
    fun `variant pattern on a non enum value is rejected`() {
        assertEquals(
            1,
            errors(
                """
                $optionEnum
                set n = 1
                match n {
                    Option.Null -> { }
                    _ -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `a mismatched variant nested in a payload suppresses coverage conclusions`() {
        // 错误在载荷里层（`Some(Other.Blue)`）：外层看着没错，判定必须递归到载荷
        analyze(
            """
            enum Color {
                Red
                Blue
            }
            enum Other {
                Blue
            }
            $optionEnum
            set oc = Option.Some(Color.Red)
            match oc {
                Option.Null -> { }
                Option.Some(Other.Blue) -> { }
                Option.Some(Color.Red) -> { }
            }
            """.trimIndent()
        )

        assertEquals(1, context.diagHandler.errorNum(), "应只有载荷里的类型不匹配一个错误")
        val warnings = context.diagHandler.warnings.joinToString("\n") { it.message }
        assertTrue(
            !warnings.contains(I18N.bundle.get("diag.unreachable-arm")),
            "错误模式不应让后面的正常分支变成「不可达」，实际:\n$warnings",
        )
    }

    @Test
    fun `unknown variant in a pattern is rejected`() {
        assertEquals(
            1,
            errors(
                """
                $optionEnum
                set o = Option.Null
                match o {
                    Option.Purple -> { }
                    _ -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `payload pattern count must match the variant`() {
        assertEquals(
            1,
            errors(
                """
                $optionEnum
                set o = Option.Some(1)
                match o {
                    Option.Some -> { }
                    Option.Null -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `pattern on a non enum name is rejected`() {
        assertEquals(
            1,
            errors(
                """
                set c = 1
                match c {
                    c.Red -> { }
                    _ -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `literal pattern is reported as unsupported`() {
        // 消息里带的是 Token 类型名（与 `diag.miss-expression` 等既有报错一致）
        assertErrorMentions(
            """
            set n = 1
            match n {
                1 -> { }
                _ -> { }
            }
            """.trimIndent(),
            "diag.miss-pattern",
            TokenType.INT,
        )
    }

    // ========== 穷尽性（缺失 = 错误，含反例） ==========

    @Test
    fun `missing variant is an error`() {
        assertEquals(
            1,
            errors(
                """
                $optionEnum
                set o = Option.Null
                match o {
                    Option.Null -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `missing variant error names the uncovered variant`() {
        assertErrorMentions(
            """
            $optionEnum
            set o = Option.Null
            match o {
                Option.Null -> { }
            }
            """.trimIndent(),
            "diag.non-exhaustive-match",
            "Option.Some(_)",
        )
    }

    @Test
    fun `empty match on an enum is an error`() {
        assertEquals(
            1,
            errors(
                """
                $optionEnum
                set o = Option.Null
                match o { }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `missing nested case is reported with a nested counterexample`() {
        // `Some(None)` 不覆盖 `Some(Some(_))`：模式矩阵要递归到载荷才能发现
        assertErrorMentions(
            """
            $optionEnum
            set oo = Option.Some(Option.Null)
            match oo {
                Option.Null -> { }
                Option.Some(Option.Null) -> { }
            }
            """.trimIndent(),
            "diag.non-exhaustive-match",
            "Option.Some(Option.Some(_))",
        )
    }

    @Test
    fun `nested arms can be exhaustive without a wildcard`() {
        assertEquals(
            0,
            errors(
                """
                $optionEnum
                set oo = Option.Some(Option.Null)
                match oo {
                    Option.Null -> { }
                    Option.Some(Option.Null) -> { }
                    Option.Some(Option.Some(x)) -> { }
                }
                """.trimIndent()
            )
        )
    }

    // ========== 冗余分支（告警） ==========

    @Test
    fun `duplicate variant arm is unreachable`() {
        assertWarningMentions(
            """
            $optionEnum
            set o = Option.Null
            match o {
                Option.Null -> { }
                Option.Null -> { }
                Option.Some(x) -> { }
            }
            """.trimIndent(),
            "diag.unreachable-arm",
        )
    }

    @Test
    fun `arm after a wildcard is unreachable`() {
        assertEquals(
            1,
            warnings(
                """
                $optionEnum
                set o = Option.Null
                match o {
                    _ -> { }
                    Option.Null -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `arm after a binding is unreachable`() {
        assertEquals(
            1,
            warnings(
                """
                $optionEnum
                set o = Option.Null
                match o {
                    z -> { }
                    Option.Null -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `nested duplicate arm is unreachable`() {
        assertWarningMentions(
            """
            $optionEnum
            set oo = Option.Some(Option.Null)
            match oo {
                Option.Some(Option.Null) -> { }
                Option.Some(Option.Null) -> { }
                _ -> { }
            }
            """.trimIndent(),
            "diag.unreachable-arm",
        )
    }

    // ========== 绑定名撞变体名（告警） ==========

    @Test
    fun `binding named like a variant is warned`() {
        assertWarningMentions(
            """
            $optionEnum
            set o = Option.Null
            match o {
                Null -> { }
            }
            """.trimIndent(),
            "diag.binding-named-like-variant",
            "Null",
            "Option",
        )
    }

    @Test
    fun `null pattern matches the option null variant`() {
        // `null` 与 `Option.Null` 是同一个构造子（D28）：两者一起用同一套覆盖性判定
        assertEquals(
            0,
            errors(
                """
                set o : ?Num = null
                match o {
                    null -> { }
                    Option.Some(v) -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `null pattern does not need the option prefix`() {
        // `null` 已覆盖 `Null` 变体：再写 `Option.Null` 就是不可达分支
        assertWarningMentions(
            """
            set o : ?Num = null
            match o {
                null -> { }
                Option.Null -> { }
                Option.Some(v) -> { }
            }
            """.trimIndent(),
            "diag.unreachable-arm",
        )
    }

    @Test
    fun `null pattern requires an option scrutinee`() {
        // `1` 不是 `Option<α>`：`null` 模式在此是类型错误，不得静默不匹配
        assertEquals(
            1,
            errors(
                """
                set n = 1
                match n {
                    null -> { }
                    _ -> { }
                }
                """.trimIndent()
            )
        )
    }

    @Test
    fun `binding named like a nested variant is warned`() {
        assertWarningMentions(
            """
            $optionEnum
            set oo = Option.Some(Option.Null)
            match oo {
                Option.Some(Null) -> { }
                _ -> { }
            }
            """.trimIndent(),
            "diag.binding-named-like-variant",
            "Null",
            "Option",
        )
    }

    @Test
    fun `binding with an unrelated name is not warned`() {
        assertEquals(
            0,
            warnings(
                """
                $optionEnum
                set o = Option.Null
                match o {
                    value -> { }
                }
                """.trimIndent()
            )
        )
    }
}
