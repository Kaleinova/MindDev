package mlogix.compiler.ir.hir

import arc.struct.ObjectMap
import arc.struct.ObjectSet
import arc.struct.Seq
import mlogix.compiler.core.symbol.DefId
import mlogix.compiler.core.token.Token

/**
 * HIR 声明索引：按 [DefId] 回答「这个定义是函数 / 结构体 / 枚举 / 变体 / 字段 / 方法 / 类型参数」。
 *
 * 这是类型推断与后续 pass 读取声明结构的唯一入口。所有信息都从 HIR 声明节点本身提取，
 * 不依赖符号表上的临时 `values` bag：
 * - 枚举的变体表来自 [HirStmt.Enum.variants]；
 * - 结构体的字段/方法表来自 [HirStmt.Struct.fields] / [HirStmt.Struct.methods]；
 * - 类型参数列表来自各声明的 `typeParams`。
 */
class HirDeclIndex(program: HirProgram) {
    private val typeParamIds = ObjectSet<DefId>()
    private val typeParamCounts = ObjectMap<DefId, Int>()
    private val enumNodes = ObjectMap<DefId, HirStmt.Enum>()
    private val structNodes = ObjectMap<DefId, HirStmt.Struct>()
    private val variantNodes = ObjectMap<DefId, HirStmt.Enum.EnumVariant>()
    private val variantOwners = ObjectMap<DefId, DefId>()
    private val fieldOwners = ObjectMap<DefId, DefId>()
    private val methodOwners = ObjectMap<DefId, DefId>()
    private val enumVariantIds = ObjectMap<DefId, ObjectMap<String, DefId>>()
    private val structFieldIds = ObjectMap<DefId, ObjectMap<String, DefId>>()
    private val structMethodIds = ObjectMap<DefId, ObjectMap<String, DefId>>()

    init {
        for (stmt in program.prelude) collectStmt(stmt)
        for (stmt in program.stmts) collectStmt(stmt)
    }

    // ========== 分类查询 ==========

    fun isTypeParam(defId: DefId): Boolean = typeParamIds.contains(defId)

    fun isEnum(defId: DefId): Boolean = enumNodes.containsKey(defId)

    fun isStruct(defId: DefId): Boolean = structNodes.containsKey(defId)

    fun isEnumVariant(defId: DefId): Boolean = variantOwners.containsKey(defId)

    fun isStructField(defId: DefId): Boolean = fieldOwners.containsKey(defId)

    fun isStructMethod(defId: DefId): Boolean = methodOwners.containsKey(defId)

    // ========== 声明与成员查询 ==========

    fun enumNode(defId: DefId): HirStmt.Enum? = enumNodes.get(defId)

    fun structNode(defId: DefId): HirStmt.Struct? = structNodes.get(defId)

    fun enumVariantNode(defId: DefId): HirStmt.Enum.EnumVariant? = variantNodes.get(defId)

    fun enumVariantIds(enumDefId: DefId): ObjectMap<String, DefId>? = enumVariantIds.get(enumDefId)

    fun structFieldIds(structDefId: DefId): ObjectMap<String, DefId>? = structFieldIds.get(structDefId)

    fun structMethodIds(structDefId: DefId): ObjectMap<String, DefId>? = structMethodIds.get(structDefId)

    fun methodOwnerOf(methodDefId: DefId): DefId? = methodOwners.get(methodDefId)

    fun fieldOwnerOf(fieldDefId: DefId): DefId? = fieldOwners.get(fieldDefId)

    /** 声明的泛型形参个数（函数 / 结构体 / 枚举）；非泛型声明返回 0。 */
    fun typeParamCountOf(defId: DefId): Int = typeParamCounts.get(defId) ?: 0

    // ========== 建立索引 ==========

    private fun collectStmt(stmt: HirStmt?) {
        if (stmt == null) return
        when (stmt) {
            is HirStmt.Block -> for (child in stmt.stmts) collectStmt(child)
            is HirStmt.If -> {
                collectStmt(stmt.thenBranch)
                collectStmt(stmt.elseBranch)
            }

            is HirStmt.Match -> stmt.branches?.forEach { collectStmt(it.body) }
            is HirStmt.Loop -> collectStmt(stmt.body)
            is HirStmt.Fn -> {
                registerFn(stmt)
                collectStmt(stmt.body)
            }

            is HirStmt.Struct -> {
                registerStruct(stmt)
                for (method in stmt.methods) collectStmt(method)
            }

            is HirStmt.Enum -> registerEnum(stmt)
            is HirStmt.Return, is HirStmt.Assign, is HirStmt.SetVar,
            is HirStmt.ExprStmt, is HirStmt.Break, is HirStmt.Continue -> Unit
        }
    }

    private fun registerFn(node: HirStmt.Fn) {
        val defId = node.defId ?: return
        registerTypeParams(node.typeParams)
        typeParamCounts.put(defId, node.typeParams?.size ?: 0)
    }

    private fun registerStruct(node: HirStmt.Struct) {
        val defId = node.defId ?: return
        registerTypeParams(node.typeParams)
        typeParamCounts.put(defId, node.typeParams?.size ?: 0)
        structNodes.put(defId, node)

        val fields = ObjectMap<String, DefId>()
        for (field in node.fields) {
            val fieldDefId = field.defId ?: continue
            val name = identifierName(field.name)
            fields.put(name, fieldDefId)
            fieldOwners.put(fieldDefId, defId)
        }
        structFieldIds.put(defId, fields)

        val methods = ObjectMap<String, DefId>()
        for (method in node.methods) {
            val methodDefId = method.defId ?: continue
            methods.put(identifierText(method.name), methodDefId)
            methodOwners.put(methodDefId, defId)
        }
        structMethodIds.put(defId, methods)
    }

    private fun registerEnum(node: HirStmt.Enum) {
        val defId = node.defId ?: return
        registerTypeParams(node.typeParams)
        typeParamCounts.put(defId, node.typeParams?.size ?: 0)
        enumNodes.put(defId, node)

        val variants = ObjectMap<String, DefId>()
        for (variant in node.variants) {
            val variantDefId = variant.name.defId ?: continue
            variants.put(identifierName(variant.name), variantDefId)
            variantOwners.put(variantDefId, defId)
            variantNodes.put(variantDefId, variant)
        }
        enumVariantIds.put(defId, variants)
    }

    private fun registerTypeParams(typeParams: Seq<HirExpr.Identifier>?) {
        if (typeParams == null) return
        for (typeParam in typeParams) {
            typeParam.defId?.let { typeParamIds.add(it) }
        }
    }

    private fun identifierName(identifier: HirExpr.Identifier): String =
        (identifier.token.literal as? String) ?: identifier.token.type.toString()

    private fun identifierText(token: Token?): String =
        (token?.literal as? String) ?: token?.type?.toString() ?: ""
}
