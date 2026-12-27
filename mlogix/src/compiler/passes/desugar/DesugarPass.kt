package mlogix.compiler.passes.desugar

import mlogix.compiler.core.SourceFile
import mlogix.compiler.core.pass.CompilerPass
import mlogix.compiler.core.pass.PassId
import mlogix.compiler.ir.ResolutionResult
import mlogix.compiler.ir.hir.HirProgram

/**
 * L0 → L1：把已解析名字的 AST 降为 HIR。
 *
 * 输入：[ResolutionResult]（AST 上的 DefId 已填好、符号表就绪）；
 * 输出：[HirProgram]（名字全部是 DefId 的语义树）。
 */
class DesugarPass(
    private val desugarer: Desugarer,
) : CompilerPass<ResolutionResult, HirProgram> {
    override val id: PassId = PassId.DESUGAR

    override val dependencies: Set<PassId> = setOf(PassId.RESOLUTION)

    override fun execute(input: ResolutionResult, sourceFile: SourceFile): HirProgram =
        desugarer.lower(input)
}
