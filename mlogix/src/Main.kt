package mlogix

import arc.files.Fi
import arc.util.I18NBundle
import mlogix.compiler.Compiler
import mlogix.compiler.core.CompilationMode
import mlogix.compiler.core.CompilerConfig
import mlogix.compiler.ir.LayerKind
import mlogix.util.I18N
import mlogix.util.Log
import java.util.*

object Main {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            println("未传入参数")
            return
        }

        // 获取当前工作目录
        val userDirectory = Fi.get(System.getProperty("user.dir"))
        initI18N(userDirectory)

        val projectDirectory = userDirectory.child("mlogix_test")

        var debug = false
        val dumpLayers = EnumSet.noneOf(LayerKind::class.java)
        for (index in 1 until args.size) {
            val arg = args[index]
            when {
                arg == "d" -> debug = true
                arg.startsWith("-dump=") || arg.startsWith("dump=") -> {
                    val value = arg.substringAfter("=")
                    for (name in value.split(",")) {
                        val layer = LayerKind.entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
                        if (layer != null) dumpLayers.add(layer)
                    }
                }
            }
        }
        if (debug) Log.level = Log.LogType.DEBUG

        when (args[0]) {
            "c" -> compile(projectDirectory, CompilerConfig(dumpLayers = dumpLayers))
            "t" -> tokenize(projectDirectory)
        }
    }

    fun compile(projectDirectory: Fi, config: CompilerConfig = CompilerConfig()) {
        val compiler = Compiler(projectDirectory, config)
        val result = compiler.compile()
    }

    private fun tokenize(projectDirectory: Fi) {
        val config = CompilerConfig(CompilationMode.TOKENIZATION)
        val compiler = Compiler(projectDirectory, config)
        val result = compiler.compile()
    }

    private fun initI18N(dir: Fi) {
        I18N.bundle = I18NBundle.createBundle(dir.child("assets/bundles/bundle"))
    }
}
