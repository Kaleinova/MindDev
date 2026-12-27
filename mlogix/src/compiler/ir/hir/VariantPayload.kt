package mlogix.compiler.ir.hir

import arc.struct.Seq
import mlogix.compiler.core.span.Span
import mlogix.compiler.core.type.TypeOrigin

/**
 * 枚举变体载荷的声明信息（挂在 [HirStmt.Enum.EnumVariant.payload] 上）：
 * 字段名（结构体变体用）与每个字段的类型来源（诊断定位用）。
 *
 * @param names 每个载荷字段的名字；元组变体的字段没有名字（空串）
 * @param origins 每个载荷字段的类型来源树（[TypeOrigin]）：
 *   声明方 label 取它的 `span`，类型不匹配时求解器还会下钻到更精确的子项（如 `Array<Int>` 的 `Int`）
 */
class VariantPayload(val names: Seq<String>, val origins: Seq<TypeOrigin>) {
    val count: Int get() = names.size

    /** 字段名列表文本（如 `width, height`），用于诊断 */
    fun namesText(): String = names.toString(", ")

    /** 第 [index] 个载荷字段的声明位置；越界或缺来源时为 null */
    fun spanOf(index: Int): Span? {
        if (index < 0 || index >= origins.size) return null
        return origins.get(index).span
    }

    /** 第 [index] 个载荷字段的类型来源；越界时为 null */
    fun originAt(index: Int): TypeOrigin? {
        if (index < 0 || index >= origins.size) return null
        return origins.get(index)
    }
}
