package mlogix.compiler.ir

import arc.struct.ObjectMap
import mlogix.compiler.ast.Stmt
import mlogix.compiler.core.symbol.DefId
import mlogix.compiler.core.symbol.Scope
import mlogix.compiler.core.symbol.SymbolTable

/**
 * Resolver 的输出 IR：作用域树 + 符号表（DefId 中心）。
 *
 * 这是解析（PARSING）之后、DESUGAR 之前的中间表示：
 * - [ast]：仍为原始 AST，但其中 `Expr.Identifier`/`Stmt.FnStmt` 已由 Resolver
 *   填上 `defId`（指向 [symbolTable] 中的定义）；
 * - [rootScope]：全局作用域（内置类型预置），可沿 [Scope.parent] 递归查找名称 → DefId；
 * - [symbolTable]：按 [DefId] 查询定义的仓库；DESUGAR 之后，声明结构由 HIR 与
 *   `HirDeclIndex` 提供，类型推断不再读取 Symbol 上的临时元数据。
 */
class ResolutionResult(
    val ast: Stmt,
    val rootScope: Scope,
    val symbolTable: SymbolTable,
    /**
     * 预置 `Option<T>` 的符号句柄：RESOLUTION 分配了 DefId，但它的声明不在源码 AST 里。
     * DESUGAR 用这些 DefId 合成 HIR 的 prelude 枚举，使类型推断对内置与用户枚举走同一条路径。
     */
    val builtinOption: BuiltinOptionInfo? = null,
)

/**
 * 内置 `Option<T>` 的符号句柄（不是声明本身的完整表示）：枚举、类型参数与两个变体的 [DefId]。
 * 完整的 HIR 声明由 DESUGAR 根据这些句柄重建。
 */
class BuiltinOptionInfo(
    val enumDefId: DefId,
    val typeParamDefId: DefId,
    val variantDefIds: ObjectMap<String, DefId>,
)
