package mlogix.compiler.core

import mlogix.compiler.ir.LayerKind

/**
 * 编译器配置。
 *
 * 当前仅保留最小字段，未来扩展：
 * - 优化级别
 * - 目标版本
 * - 增量编译开关
 */
data class CompilerConfig(
    /** 编译模式 */
    val mode: CompilationMode = CompilationMode.ALL,
    /** 优化级别（0 = 关闭） */
    val optimize: Int = 0,
    /** 目标版本 */
    val target: String = "default",
    /** 需要 dump 的 IR 层（空表示不输出） */
    val dumpLayers: Set<LayerKind> = emptySet(),
)

enum class CompilationMode {
    ALL, TOKENIZATION
}
