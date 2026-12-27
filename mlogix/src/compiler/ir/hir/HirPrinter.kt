package mlogix.compiler.ir.hir

import mlogix.compiler.core.token.Token
import mlogix.compiler.core.token.TokenType
import mlogix.compiler.core.type.BuiltinType

/**
 * HIR 的可读 dump（`-dump=hir`）。
 *
 * 输出是无颜色的稳定文本：每条语句/表达式缩进一层，表达式后附上类型推断写回的
 * [HirExpr.type]。测试与人工都能直接对比，不依赖终端颜色。
 */
object HirPrinter {
    fun print(program: HirProgram) {
        println(render(program))
    }

    fun render(program: HirProgram): String {
        val builder = StringBuilder()
        builder.appendLine("HirProgram")
        for (stmt in program.stmts) renderStmt(builder, stmt, 1)
        return builder.toString()
    }

    private fun renderStmt(builder: StringBuilder, stmt: HirStmt?, depth: Int) {
        val indent = "  ".repeat(depth)
        when (stmt) {
            null -> builder.appendLine("$indent<null>")
            is HirStmt.Block -> {
                builder.appendLine("${indent}Block")
                for (child in stmt.stmts) renderStmt(builder, child, depth + 1)
            }

            is HirStmt.ExprStmt -> builder.appendLine("${indent}Expr ${expr(stmt.expr)}")
            is HirStmt.If -> {
                builder.appendLine("${indent}If ${expr(stmt.condition)}")
                builder.appendLine("${indent}  then:")
                renderStmt(builder, stmt.thenBranch, depth + 2)
                builder.appendLine("${indent}  else:")
                renderStmt(builder, stmt.elseBranch, depth + 2)
            }

            is HirStmt.Match -> {
                builder.appendLine("${indent}Match ${expr(stmt.scrutinee)}")
                stmt.branches?.forEach { branch ->
                    builder.appendLine("${indent}  | ${pattern(branch.pattern)}")
                    renderStmt(builder, branch.body, depth + 2)
                }
            }

            is HirStmt.Loop -> {
                builder.appendLine(
                    "${indent}Loop kind=${stmt.kind}" +
                        (stmt.label?.let { " label=$it" } ?: "")
                )
                stmt.binding?.let { builder.appendLine("${indent}  binding ${expr(it)}") }
                stmt.source?.let { builder.appendLine("${indent}  source ${expr(it)}") }
                stmt.condition?.let { builder.appendLine("${indent}  condition ${expr(it)}") }
                renderStmt(builder, stmt.body, depth + 2)
            }

            is HirStmt.Break -> builder.appendLine("${indent}Break${stmt.target?.let { " $it" } ?: ""}")
            is HirStmt.Continue -> builder.appendLine("${indent}Continue${stmt.target?.let { " $it" } ?: ""}")
            is HirStmt.Fn -> {
                builder.appendLine(
                    "${indent}fn ${stmt.name?.literal ?: "<anonymous>"} def=${stmt.defId ?: -1}" +
                        (stmt.typeParams?.let { " <${it.joinToString(", ") { expr(it) }}>" } ?: "")
                )
                builder.appendLine(
                    "${indent}  params: ${stmt.params?.joinToString("; ") { expr(it) } ?: ""}"
                )
                builder.appendLine(
                    "${indent}  results: ${stmt.results?.joinToString("; ") { expr(it) } ?: ""}"
                )
                renderStmt(builder, stmt.body, depth + 1)
            }

            is HirStmt.Return -> builder.appendLine(
                "${indent}Return${stmt.expr?.let { " ${expr(it)}" } ?: ""}"
            )

            is HirStmt.Assign -> builder.appendLine(
                "${indent}Assign ${expr(stmt.`var`)} ${tokenText(stmt.operator)} ${expr(stmt.value)}"
            )

            is HirStmt.SetVar -> {
                builder.appendLine("${indent}SetVar ${expr(stmt.`var`)}")
                if (stmt.assign != null) renderStmt(builder, stmt.assign, depth + 1)
            }

            is HirStmt.Struct -> {
                builder.appendLine("${indent}struct ${expr(stmt.name)} def=${stmt.defId ?: -1}")
                for (field in stmt.fields) {
                    builder.appendLine(
                        "${indent}  field ${expr(field.name)} def=${field.defId ?: -1}" +
                            (field.type?.let { " : ${expr(it)}" } ?: "") +
                            (field.default?.let { " = ${expr(it)}" } ?: "")
                    )
                }
                for (method in stmt.methods) renderStmt(builder, method, depth + 1)
            }

            is HirStmt.Enum -> {
                builder.appendLine("${indent}enum ${expr(stmt.name)} def=${stmt.defId ?: -1}")
                for (variant in stmt.variants) {
                    val fields = stmt.fieldsOf(variant)
                    builder.appendLine(
                        "${indent}  variant ${expr(variant.name)}" +
                            (if (fields.isEmpty) "" else "(${fields.joinToString(", ") { expr(it) }})")
                    )
                }
            }
        }
    }

    private fun pattern(node: HirPattern): String = when (node) {
        is HirPattern.Wildcard -> "_"
        is HirPattern.Binding -> "${expr(node.name)} def=${node.defId ?: -1}"
        is HirPattern.Null -> "null"
        is HirPattern.Variant ->
            "${expr(node.path)}(${node.args.joinToString(", ") { pattern(it) }})"
    }

    private fun expr(node: HirExpr): String {
        val value = when (node) {
            is HirExpr.Literal ->
                if (node.token.type == TokenType.NULL) "null"
                else node.token.literal?.toString() ?: node.token.type.name
            is HirExpr.Identifier -> {
                val name = node.token.literal ?: node.token.type
                val args = if (node.generics.isEmpty) "" else
                    "<${node.generics.joinToString(", ") { expr(it) }}>"
                "$name@${node.defId ?: -1}$args"
            }

            is HirExpr.SelfRef -> "self@${node.instanceDefId ?: -1}"
            is HirExpr.Tuple -> "(${node.elements.joinToString(", ") { expr(it) }})"
            is HirExpr.TypeAnnotation -> "annotation(${node.types.joinToString(", ") { expr(it) }})"
            is HirExpr.Unary -> "${tokenText(node.operator)}${expr(node.expr)}"
            is HirExpr.Binary -> "(${expr(node.left)} ${tokenText(node.operator)} ${expr(node.right)})"
            is HirExpr.Array -> "[${node.elements.joinToString(", ") { expr(it) }}]"
            is HirExpr.Index -> "${expr(node.list)}[${expr(node.index)}]"
            is HirExpr.Range ->
                "${node.left?.let { expr(it) } ?: ""}${tokenText(node.operator)}${node.right?.let { expr(it) } ?: ""}"

            is HirExpr.Call ->
                "${expr(node.callee)}(${node.args.joinToString(", ") { expr(it) }})"

            is HirExpr.Get -> "${expr(node.obj)}.${expr(node.field)}"
            is HirExpr.Dummy -> "<dummy>"
        }
        return if (node.type == BuiltinType.Unknown) value else "$value : ${node.type.pretty()}"
    }

    private fun tokenText(token: Token): String =
        token.literal?.toString() ?: token.type.toString().trim('`')
}
