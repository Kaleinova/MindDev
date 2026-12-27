package mlogix.compiler.hir

import mlogix.compiler.ir.hir.HirDeclIndex
import mlogix.compiler.ir.hir.HirStmt
import mlogix.compiler.support.CompilerTestBase
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 声明元数据已经离开 Symbol：类型推断与后续 pass 通过 HIR 节点建立的
 * [HirDeclIndex] 判断 DefId 属于哪类定义，并同时覆盖合成进 prelude 的 `Option<T>`。
 */
class HirDeclIndexTest : CompilerTestBase() {

    @Test
    fun `declaration index is built from HIR nodes and includes the Option prelude`() {
        val result = analyzeFile(
            """
            enum Color { Red, Rgb(Num) }
            struct Point {
                x: Num
                fn get() -> Num { return self.x }
            }
            fn id<T>(x: T) -> T { return x }
            """.trimIndent()
        )
        assertEquals(0, result.errorNum(), result.errors.joinToString("\n") { it.message })

        val decls = HirDeclIndex(result.hir)

        val color = result.hir.enums.get(0)
        assertTrue(decls.isEnum(color.defId!!))
        val red = color.variants.get(0).name.defId!!
        assertTrue(decls.isEnumVariant(red))
        assertNotNull(decls.enumVariantNode(red))

        val struct = result.hir.structs.get(0)
        assertTrue(decls.isStruct(struct.defId!!))
        val field = struct.fields.get(0)
        assertTrue(decls.isStructField(field.defId!!))
        assertEquals(struct.defId, decls.fieldOwnerOf(field.defId!!))
        val method = struct.methods.get(0)
        assertTrue(decls.isStructMethod(method.defId!!))
        assertEquals(struct.defId, decls.methodOwnerOf(method.defId!!))

        val function = result.hir.functions.get(0)
        val typeParam = function.typeParams!!.get(0).defId!!
        assertTrue(decls.isTypeParam(typeParam))
        assertEquals(1, decls.typeParamCountOf(function.defId!!))

        val option = result.hir.prelude.firstOrNull {
            it is HirStmt.Enum && it.name.token.literal == "Option"
        } as? HirStmt.Enum
        assertNotNull(option, "HIR prelude 必须包含合成的 Option<T>")
        assertTrue(decls.isEnum(option!!.defId!!))
    }
}
