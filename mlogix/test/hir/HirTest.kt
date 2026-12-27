package mlogix.compiler.hir

import arc.struct.Seq
import mlogix.compiler.ast.Expr
import mlogix.compiler.ast.Stmt
import mlogix.compiler.core.type.BuiltinType
import mlogix.compiler.ir.hir.HirExpr
import mlogix.compiler.ir.hir.HirPrinter
import mlogix.compiler.ir.hir.HirStmt
import mlogix.compiler.ir.hir.LoopKind
import mlogix.compiler.support.CompilerTestBase
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * L1 HIR 的基础契约：
 * - `use` 不进入 HIR；
 * - `for` / `while` 归一化成 Loop；
 * - 类型推断在 HIR 上运行，并把终态写回表达式；
 * - `-dump=hir` 的输出可读、稳定。
 */
class HirTest : CompilerTestBase() {

    @Test
    fun `desugar drops use and keeps resolved function declarations`() {
        val result = analyzeFile(
            """
            use link.*
            fn add(x: Num, y: Num) -> Num { return x }
            set answer = add(1.0, 2.0)
            """.trimIndent()
        )

        assertEquals(0, result.errorNum(), result.errors.joinToString("\n") { it.message })
        assertEquals(1, result.hir.functions.size)
        val function = result.hir.functions.get(0)
        assertEquals("add", function.name?.literal)
        assertNotNull(function.defId)
        assertEquals(2, result.hir.stmts.size, "use 不应进入 HIR")

        val setVar = result.hir.stmts.firstOrNull { it is HirStmt.SetVar } as? HirStmt.SetVar
        assertNotNull(setVar)
        val call = setVar!!.assign?.value as? HirExpr.Call
        assertNotNull(call)
        assertEquals(BuiltinType.Num, call!!.type)
        val callee = call.callee as? HirExpr.Identifier
        assertNotNull(callee?.defId)
    }

    @Test
    fun `for and while lower to Loop with Break and Continue`() {
        val result = analyzeFile(
            """
            fn loops(n: Num) {
                while n > 0 { break }
                for item in n { continue }
            }
            """.trimIndent()
        )

        assertEquals(0, result.errorNum(), result.errors.joinToString("\n") { it.message })
        val loops = Seq<HirStmt.Loop>()
        collectLoops(result.hir.stmts, loops)
        assertEquals(2, loops.size)
        assertEquals(LoopKind.WHILE, loops.get(0).kind)
        assertEquals(LoopKind.FOR_IN, loops.get(1).kind)
        val whileCondition = loops.get(0).condition
        assertNotNull(whileCondition)
        assertEquals(BuiltinType.Bool, whileCondition!!.type)
    }

    @Test
    fun `hir dump shows inferred expression types`() {
        val result = analyzeFile(
            """
            fn add(x: Num, y: Num) -> Num { return x }
            set total = 1.5 + 2.5
            set answer = add(1.0, 2.0)
            """.trimIndent()
        )
        val dump = HirPrinter.render(result.hir)
        assertTrue(dump.contains("fn add"))
        assertTrue(dump.contains("SetVar"))
        assertTrue(dump.contains("+"))
        assertTrue(dump.contains(": Num") || dump.contains(": Int"))
    }

    @Test
    fun `type inference writes member defIds to HIR without touching the L0 AST`() {
        val result = analyzeFile(
            """
            struct Point { x: Num, y: Num }
            set p = Point(1.0, 2.0)
            set n = p.x
            """.trimIndent()
        )

        assertEquals(0, result.errorNum(), result.errors.joinToString("\n") { it.message })
        val astSetVar = (result.ast as Stmt.Program).stmts.firstOrNull {
            it is Stmt.SetVar && identifierName(it.`var`) == "n"
        } as Stmt.SetVar
        val astField = ((astSetVar.assign?.value as Expr.Get).field as Expr.Identifier)
        assertNull(astField.defId, "类型推断不应再回写 L0 AST")

        val hirSetVar = result.hir.stmts.firstOrNull {
            it is HirStmt.SetVar && identifierName(it.`var`) == "n"
        } as HirStmt.SetVar
        val hirGet = hirSetVar.assign?.value as HirExpr.Get
        assertNotNull((hirGet.field as HirExpr.Identifier).defId)
        assertEquals(BuiltinType.Num, hirGet.type)
    }

    private fun identifierName(expr: Expr): String? {
        val target = when (expr) {
            is Expr.Identifier -> expr
            is Expr.TypeAnnotation -> expr.expr as? Expr.Identifier ?: return null
            else -> return null
        }
        return target.token.literal as? String
    }

    private fun identifierName(expr: HirExpr): String? {
        val target = when (expr) {
            is HirExpr.Identifier -> expr
            is HirExpr.TypeAnnotation -> expr.expr as? HirExpr.Identifier ?: return null
            else -> return null
        }
        return target.token.literal as? String
    }

    private fun collectLoops(stmts: Seq<HirStmt>, result: Seq<HirStmt.Loop>) {
        for (stmt in stmts) collectLoops(stmt, result)
    }

    private fun collectLoops(stmt: HirStmt?, result: Seq<HirStmt.Loop>) {
        when (stmt) {
            null -> Unit
            is HirStmt.Loop -> {
                result.add(stmt)
                collectLoops(stmt.body, result)
            }

            is HirStmt.Block -> collectLoops(stmt.stmts, result)
            is HirStmt.If -> {
                collectLoops(stmt.thenBranch, result)
                collectLoops(stmt.elseBranch, result)
            }

            is HirStmt.Match -> stmt.branches?.forEach { collectLoops(it.body, result) }
            is HirStmt.Fn -> collectLoops(stmt.body, result)
            is HirStmt.Return, is HirStmt.Assign, is HirStmt.SetVar, is HirStmt.ExprStmt -> Unit
            is HirStmt.Struct -> for (method in stmt.methods) collectLoops(method.body, result)
            is HirStmt.Enum, is HirStmt.Break, is HirStmt.Continue -> Unit
        }
    }
}
