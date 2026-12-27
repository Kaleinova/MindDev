package mlogix.compiler.passes.typing

import mlogix.compiler.core.SourceFile
import mlogix.compiler.core.pass.CompilerPass
import mlogix.compiler.core.pass.PassId
import mlogix.compiler.ir.hir.HirProgram

/**
 * 类型推断 Pass：将 [TypeInferencer]（约束生成 + 惰性求解）包装为统一 Pass 契约。
 *
 * 输入是 DESUGAR 产出的 HIR；类型推断把 HIR 表达式的终态类型写回
 * [HirProgram] 的各个 [mlogix.compiler.ir.hir.HirExpr] 节点，并把求解结果
 * 写回 [HirProgram.symbolTable]（与 RESOLUTION 共享同一符号表）。
 */
class TypeInferencePass(
    private val inferencer: TypeInferencer,
) : CompilerPass<HirProgram, HirProgram> {

    override val id: PassId = PassId.TYPE_INFERENCE

    override val dependencies: Set<PassId> = setOf(PassId.DESUGAR)

    override fun execute(input: HirProgram, sourceFile: SourceFile): HirProgram {
        inferencer.analyze(input, sourceFile)
        return input
    }
}
