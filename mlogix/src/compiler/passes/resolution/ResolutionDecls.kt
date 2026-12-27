package mlogix.compiler.passes.resolution

import arc.struct.ObjectMap
import arc.struct.Seq
import mlogix.compiler.core.symbol.DefId

/**
 * Resolver 的临时声明表：`变体名 → 变体 [DefId]`。
 *
 * 这是 RESOLUTION 阶段内部的名称解析辅助结构，生命周期仅限 Resolver 一次运行；
 * 类型推断与后续 pass 不再读取这里——声明结构由 HIR 节点和 `HirDeclIndex` 提供。
 */
class EnumVariants {
    private val variants = ObjectMap<String, DefId>()
    private val order = Seq<String>(4)

    fun contains(name: String): Boolean = variants.containsKey(name)

    fun get(name: String): DefId? = variants.get(name)

    fun put(name: String, defId: DefId) {
        if (!variants.containsKey(name)) order.add(name)
        variants.put(name, defId)
    }

    fun names(): Seq<String> {
        val result = Seq<String>(order.size)
        result.addAll(order)
        return result
    }

    fun namesText(): String {
        val builder = StringBuilder()
        for (name in order) {
            if (builder.isNotEmpty()) builder.append(", ")
            builder.append(name)
        }
        return builder.toString()
    }
}

/**
 * Resolver 的临时声明表：`字段名 → 字段 [DefId]`。
 *
 * 字段名不进入外层作用域（只能经 `实例.字段名` 访问，方法体内由 Resolver 预绑定成隐式
 * 接收者 `self.字段名`），因此这张表就是解析成员名时的唯一定义处。
 */
class StructFields {
    private val fields = ObjectMap<String, DefId>()
    private val order = Seq<String>(4)

    fun contains(name: String): Boolean = fields.containsKey(name)

    fun get(name: String): DefId? = fields.get(name)

    fun put(name: String, defId: DefId) {
        if (!fields.containsKey(name)) order.add(name)
        fields.put(name, defId)
    }

    fun names(): Seq<String> {
        val result = Seq<String>(order.size)
        result.addAll(order)
        return result
    }

    fun namesText(): String {
        val builder = StringBuilder()
        for (name in order) {
            if (builder.isNotEmpty()) builder.append(", ")
            builder.append(name)
        }
        return builder.toString()
    }
}

/**
 * Resolver 的临时声明表：`方法名 → 方法 [DefId]`。
 *
 * 与 [StructFields] 分开存：字段是数据位，方法是可调用成员，两者在解析时走不同路径。
 */
class StructMethods {
    private val methods = ObjectMap<String, DefId>()
    private val order = Seq<String>(4)

    fun contains(name: String): Boolean = methods.containsKey(name)

    fun get(name: String): DefId? = methods.get(name)

    fun put(name: String, defId: DefId) {
        if (!methods.containsKey(name)) order.add(name)
        methods.put(name, defId)
    }

    fun names(): Seq<String> {
        val result = Seq<String>(order.size)
        result.addAll(order)
        return result
    }

    fun namesText(): String {
        val builder = StringBuilder()
        for (name in order) {
            if (builder.isNotEmpty()) builder.append(", ")
            builder.append(name)
        }
        return builder.toString()
    }
}
