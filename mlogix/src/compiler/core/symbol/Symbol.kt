package mlogix.compiler.core.symbol

import arc.struct.Seq
import mlogix.compiler.core.span.Span
import mlogix.compiler.core.type.Type
import mlogix.compiler.core.type.TypeScheme

/**
 * 定义记录：以 [DefId] 为句柄，存于 [SymbolTable]。
 *
 * 名称解析（Resolver）与类型推断（TypeInferencer）共享此记录：
 * - Resolver 负责创建记录、绑定 名称 → [DefId]、挂载 [typeScheme]；
 * - TypeInferencer 只通过 [id] 读写 [type]，绝不按名称查表。
 *
 * 这里只保存「定义本身」的稳定信息。声明形状（枚举变体、结构体字段/方法、类型参数个数）
 * 由 HIR 节点与 `HirDeclIndex` 持有；判断某个 DefId 是类型参数/枚举/结构体/成员，
 * 也走 `HirDeclIndex`，不再在 Symbol 上挂无类型的键值袋。
 */
class Symbol(
    val id: DefId,
    val name: String,
    var type: Type,
    /** 符号定义处的位置 */
    val span: Span,
) {
    /** 类型方案（∀ 多态）。泛型函数声明就绪后由 TypeInferencer 填充 [TypeScheme.typeVars]。 */
    var typeScheme: TypeScheme = TypeScheme(Seq(), type)
}
