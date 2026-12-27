package mlogix.compiler.ir

/**
 * 可 dump 的 IR 层。CLI 用 `-dump=hir`（后续可逗号分隔多层）选择。
 */
enum class LayerKind {
    HIR,
    MIR,
    MEM,
    AMIR,
    PIR,
    ASM,
}
