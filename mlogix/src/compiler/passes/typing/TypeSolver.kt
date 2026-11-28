package mlogix.compiler.passes.typing

import arc.struct.IntMap
import arc.struct.ObjectMap
import arc.struct.Seq
import mlogix.compiler.core.SourceFile
import mlogix.compiler.core.span.Span
import mlogix.compiler.core.type.BuiltinType
import mlogix.compiler.core.type.Type
import mlogix.compiler.core.type.TypeOrigin
import mlogix.compiler.core.type.TypeVisitor
import mlogix.compiler.diagnostic.DiagHandler
import mlogix.compiler.diagnostic.Diagnostic
import mlogix.util.I18N.bundle

/**
 * Union-Find（并查集）求解器：惰性求解 Equal 约束。
 *
 * 专业化设计：
 * - **[Type.Var] 用 Int 索引**，并查集 parent 用 [IntMap]（原始 int 键），
 *   避免 String id 的分配与哈希开销；
 * - **Occurs check 是结构化遍历**（[TypeVisitor] + visited 集合），
 *   不再用 `toString().contains()` 字符串匹配（旧实现会把 `t1` 与 `t10` 误判为递归）；
 * - **[Type.Dummy] / [Type.Unknown] 静默通过**：错误类型抑制级联错误，
 *   未定类型不与任何具体类型冲突。
 */
class TypeSolver(private val problems: DiagHandler, private val sourceFile: SourceFile) {
    private val parent = IntMap<Int>()
    private val rootType = IntMap<Type>()
    private var counter = 0

    fun freshVar(): Type.Var {
        return Type.Var(counter++)
    }

    private fun find(v: Int): Int {
        val p = parent.get(v) ?: return v
        if (p == v) return v
        val r = find(p)
        parent.put(v, r)
        return r
    }

    private fun unionVars(v1: Int, v2: Int) {
        val r1 = find(v1)
        val r2 = find(v2)
        if (r1 == r2) return
        // attach r2 -> r1
        parent.put(r2, r1)
        val t1 = rootType.get(r1)
        if (t1 == null) rootType.put(r1, rootType.get(r2))
        rootType.remove(r2)
    }

    fun bind(varIndex: Int, ty: Type) {
        rootType.put(find(varIndex), ty)
    }

    fun read(t: Type): Type {
        return walk(t)
    }

    private fun walk(t: Type): Type {
        return when (t) {
            is Type.Var -> {
                val root = find(t.index)
                val rt = rootType.get(root)
                if (rt == null) Type.Var(root) else walk(rt)
            }

            is Type.Func -> {
                val params = t.params.map { walk(it) }
                Type.Func(params, walk(t.result))
            }

            is Type.Arr -> Type.Arr(walk(t.element))

            is Type.App -> {
                val args = t.args.map { walk(it) }
                Type.App(t.con, args)
            }

            is Type.TupleType -> {
                val elements = t.elements.map { walk(it) }
                Type.TupleType(elements)
            }

            is Type.Con, Type.Unknown, Type.Dummy -> t
        }
    }

    /** Normalize a type by walking and replacing any type variables with their solved types. */
    fun normalize(t: Type): Type {
        return walk(t)
    }

    fun solveEqualities(constraints: Seq<Constraint>) {
        for (c in constraints) {
            if (c is Constraint.Equal) {
                unify(c.t1, c.t2, c.pos, c.declPos, c.useOrigin, c.declOrigin)
            }
        }
    }

    /**
     * 合一两个类型。
     *
     * [aOrigin] / [bOrigin] 是与 [a] / [b] 结构对齐的来源树（见 [TypeOrigin]）：
     * 递归拆解子项时一并下钻，报错时用**最精确的那一层**位置——于是
     * `Option.Some("s")` 对 `Option<Int>` 的失配会指向 `"s"` 与 `Int`，
     * 而不是整个实参与整个注解。
     */
    private fun unify(
        a: Type,
        b: Type,
        pos: Span?,
        declPos: Span?,
        aOrigin: TypeOrigin? = null,
        bOrigin: TypeOrigin? = null,
    ) {
        // 每层都把 label 收窄到本层的来源（拿不到就沿用上一层），保证下钻时定位单调变精确
        val usePos = narrow(aOrigin, pos)
        val declSite = narrow(bOrigin, declPos)

        val t1 = walk(a)
        val t2 = walk(b)
        when {
            t1 is Type.Var && t2 is Type.Var -> unionVars(t1.index, t2.index)

            t1 is Type.Var -> {
                if (occurs(t1, t2)) {
                    reportOccurs(t1, usePos, declSite)
                    return
                }
                bind(t1.index, t2)
            }

            t2 is Type.Var -> {
                if (occurs(t2, t1)) {
                    reportOccurs(t2, usePos, declSite)
                    return
                }
                bind(t2.index, t1)
            }

            t1 is Type.Func && t2 is Type.Func -> {
                if (t1.params.size != t2.params.size) {
                    report(
                        bundle.format("diag.arg-count-mismatch", t1.params.size, t2.params.size),
                        usePos,
                        declSite
                    )
                    return
                }
                for ((i, element) in t1.params.withIndex()) {
                    unify(element, t2.params.get(i), usePos, declSite, aOrigin?.childAt(i), bOrigin?.childAt(i))
                }
                // 返回值排在形参之后（见 TypeOrigin 的子项下标约定）
                val resultIndex = t1.params.size
                unify(
                    t1.result,
                    t2.result,
                    usePos,
                    declSite,
                    aOrigin?.childAt(resultIndex),
                    bOrigin?.childAt(resultIndex),
                )
            }

            t1 is Type.Arr && t2 is Type.Arr ->
                unify(t1.element, t2.element, usePos, declSite, aOrigin?.childAt(0), bOrigin?.childAt(0))

            // 泛型类型应用 `con<args...>`：构造器必须同名，实参数量必须一致，随后逐元素合一。
            // 支持嵌套泛型（`Array<Array<T>>` 与 `Array<Array<Int>>` 的合一）。
            t1 is Type.App && t2 is Type.App -> {
                if (t1.con != t2.con) {
                    reportMismatch(t1, t2, usePos, declSite)
                    return
                }
                if (t1.args.size != t2.args.size) {
                    report(
                        bundle.format("diag.type-arg-count", t1.con.name, t1.args.size, t2.args.size),
                        usePos,
                        declSite
                    )
                    return
                }
                for ((i, element) in t1.args.withIndex()) {
                    unify(element, t2.args.get(i), usePos, declSite, aOrigin?.childAt(i), bOrigin?.childAt(i))
                }
            }

            // `Type.Arr` 是 `App(Con("Array"), [element])` 的语法糖（数组字面量推断产物是 Arr，
            // 注解/类型实参是 App），二者合一互相兼容。
            // 来源随位置一起换边，保持「pos ↔ arr、declPos ↔ app」的既有对应。
            t1 is Type.Arr && t2 is Type.App -> unifyArrApp(t1, t2, usePos, declSite, aOrigin, bOrigin)
            t1 is Type.App && t2 is Type.Arr -> unifyArrApp(t2, t1, usePos, declSite, bOrigin, aOrigin)

            t1 is Type.TupleType && t2 is Type.TupleType -> {
                if (t1.elements.size != t2.elements.size) {
                    report(bundle.format("diag.tuple-count-mismatch", t1.elements.size, t2.elements.size), usePos, declSite)
                    return
                }
                for ((i, element) in t1.elements.withIndex()) {
                    unify(element, t2.elements.get(i), usePos, declSite, aOrigin?.childAt(i), bOrigin?.childAt(i))
                }
            }

            // 错误类型 / 未定类型：静默通过（抑制级联错误，允许继续推断）
            t1 is Type.Dummy || t2 is Type.Dummy || t1 is Type.Unknown || t2 is Type.Unknown -> Unit

            t1 != t2 -> reportMismatch(t1, t2, usePos, declSite)
        }
    }

    /**
     * 取更精确的位置：只有来源 span 落在原 label 区间内（同文件、不更宽）时才采用，
     * 否则退回 [fallback]——来源缺失或类型结构漂移时，诊断定位绝不会比原来更差。
     */
    private fun narrow(origin: TypeOrigin?, fallback: Span?): Span? {
        val span = origin?.span ?: return fallback
        if (fallback == null) return span
        if (span.index != fallback.index) return fallback
        if (span.start >= fallback.start && span.end <= fallback.end) return span
        return fallback
    }

    /**
     * `Arr` 与 `App` 的兼容合一：`Type.Arr(element)` ≡ `Type.App(Con("Array"), [element])`。
     * 非 Array 构造器或实参数量不是 1 时报错。
     */
    private fun unifyArrApp(
        arr: Type.Arr,
        app: Type.App,
        pos: Span?,
        declPos: Span?,
        arrOrigin: TypeOrigin?,
        appOrigin: TypeOrigin?,
    ) {
        if (app.con != BuiltinType.Array) {
            reportMismatch(arr, app, pos, declPos)
            return
        }
        if (app.args.size != 1) {
            report(bundle.format("diag.type-arg-count", BuiltinType.Array.name, 1, app.args.size), pos, declPos)
            return
        }
        unify(arr.element, app.args.get(0), pos, declPos, arrOrigin?.childAt(0), appOrigin?.childAt(0))
    }

    /**
     * 结构化 occurs check：检查类型变量 [varT] 是否出现在 [t] 中（避免无限递归绑定）。
     *
     * 用 visited 记录已展开的并查集根，防止通过已绑定变量产生环导致死循环。
     */
    private fun occurs(varT: Type.Var, t: Type): Boolean {
        val visited = ObjectMap<Int, Boolean>()
        val visitor = object : TypeVisitor {
            var found = false

            override fun visit(type: Type) {
                if (found) return
                when (type) {
                    is Type.Var -> {
                        if (type.index == varT.index) {
                            found = true
                            return
                        }
                        // 变量已绑定到具体类型时，继续展开
                        val root = find(type.index)
                        val rt = rootType.get(root) ?: return
                        if (visited.containsKey(root)) return
                        visited.put(root, true)
                        visit(rt)
                    }

                    is Type.Con, Type.Unknown, Type.Dummy -> Unit
                    else -> super.visit(type)
                }
            }
        }
        visitor.visit(t)
        return visitor.found
    }

    private fun reportOccurs(varT: Type.Var, pos: Span?, declPos: Span?) {
        report(bundle.format("diag.occurs-check", varT.index), pos, declPos)
    }

    /**
     * 类型不匹配报错：**同一个 Diagnostic** 下打印双方类型。
     *
     * - 消息正文列出双方：`期望 <声明方类型>, 实际 <使用方类型>`；
     * - [Diagnostic.label] 标记**使用方**（[pos]，实际类型来源处）；
     * - [Diagnostic.label] 标记**声明方**（[declPos]，期望类型声明处，可能为 null）。
     */
    private fun reportMismatch(t1: Type, t2: Type, pos: Span?, declPos: Span?) {
        // 先归一化再渲染：未绑定的类型变量显示成 `α` 而不是内部下标（见 [Type.prettyUser]）
        val actual = read(t1).prettyUser()
        val expected = read(t2).prettyUser()
        val e = Diagnostic.SemanticDiag(
            bundle.format("diag.type-mismatch", actual, expected),
            Diagnostic.DiagLevel.ERROR,
        )
        problems.addError(e)
        e.label(pos ?: Span(sourceFile.index, 0, 0), bundle.format("diag.actual-type", actual))
        if (declPos != null) {
            e.label(declPos, bundle.format("diag.expected-type", expected))
        }
    }

    private fun report(text: String, pos: Span?, declPos: Span?) {
        val e = Diagnostic.SemanticDiag(text, Diagnostic.DiagLevel.ERROR)
        problems.addError(e)
        e.label(pos ?: Span(sourceFile.index, 0, 0), bundle.get("diag.use-site"))
        if (declPos != null) {
            e.label(declPos, bundle.get("diag.decl-site"))
        }
    }
}

