/*
 * Copyright 2026 Yandex LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.yandex.yatagan.kcp

import com.google.devtools.ksp.impl.KotlinSymbolProcessing
import com.google.devtools.ksp.processing.KSPJvmConfig
import com.google.devtools.ksp.processing.KspGradleLogger
import com.yandex.yatagan.processor.ksp.KspYataganProcessorProvider
import org.jetbrains.kotlin.buildtools.api.CompilationResult
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import java.io.File
import java.nio.file.Files
import kotlin.system.exitProcess

/**
 * Compares the compilation of a generated [LargeGraph] with no processing, with KCP and with KSP.
 *
 * Arguments: `[classes] [iterations]`. The last iteration is the most representative one: JIT is warm by then, as it is
 * in the Gradle and Kotlin daemons.
 */
fun main(args: Array<String>) {
    val classes = args.getOrNull(0)?.toInt() ?: 3000
    val iterations = args.getOrNull(1)?.toInt() ?: 5
    val directory = Files.createTempDirectory("yatagan-kcp-benchmark").toFile()
    try {
        Benchmark(directory, classes).run(iterations)
    } finally {
        directory.deleteRecursively()
    }
    // KSP leaves non-daemon threads behind.
    exitProcess(0)
}

@OptIn(ExperimentalBuildToolsApi::class)
private class Benchmark(
    private val directory: File,
    private val classes: Int,
) {
    private val lib = IncrementalModule(directory.resolve("lib"))
    private val appSources = directory.resolve("app-src")

    fun run(iterations: Int) {
        LargeGraph(classes).writeTo(lib = lib.source(""), app = appSources)
        lib.compileOrFail()

        repeat(iterations) { iteration ->
            val plain = app("plain-$iteration").compileOrFail().elapsedMs

            val report = directory.resolve("kcp-$iteration.txt")
            val kcpModule = app(
                name = "kcp-$iteration",
                "-Xplugin=${System.getProperty("com.yandex.yatagan.kcp.pluginJar")}",
                "-P", "plugin:com.yandex.yatagan:yatagan.kcp.timingReport=$report",
            )
            val kcp = kcpModule.compileOrFail().elapsedMs

            val ksp = System.nanoTime()
            runKsp(directory.resolve("ksp-$iteration"))
            val kspMs = (System.nanoTime() - ksp) / 1_000_000

            println("iteration $iteration: plain kotlinc $plain ms, with KCP $kcp ms (+${kcp - plain}), KSP alone $kspMs ms")
            println(report.readText().prependIndent("    "))

            if (iteration == iterations - 1) {
                val sibling = kcpModule.source("bench/Unrelated.kt")
                sibling.writeText("package bench\n\nclass Unrelated")
                println("incremental, unrelated class added: ${kcpModule.compileOrFail().run { "$elapsedMs ms, $compiledSources" }}")
                val node = kcpModule.source("bench/Node${classes - 4}.kt")
                node.writeText(node.readText().replace("@Inject constructor(", "@Inject constructor(added: Node0, "))
                val edited = kcpModule.compileOrFail()
                println("incremental, constructor changed: ${edited.elapsedMs} ms, ${edited.compiledSources.size} files compiled")
            }
        }
    }

    private fun app(name: String, vararg arguments: String): IncrementalModule {
        val module = IncrementalModule(directory.resolve(name), listOf(lib), arguments.toList(), javac = false)
        appSources.copyRecursively(module.source(""))
        return module
    }

    private fun IncrementalModule.compileOrFail(): IncrementalModule.Result = compile().also {
        check(it.result == CompilationResult.COMPILATION_SUCCESS) {
            it.log.lineSequence().filter { line -> line.startsWith("e: ") }.joinToString("\n")
        }
    }

    private fun runKsp(output: File) {
        val config = KSPJvmConfig.Builder().apply {
            moduleName = "app"
            sourceRoots = listOf(appSources)
            javaSourceRoots = listOf(appSources)
            libraries = lib.outputs + IncrementalModule.libraries
            jdkHome = File(System.getProperty("java.home"))
            projectBaseDir = directory
            outputBaseDir = output
            cachesDir = output.resolve("caches")
            classOutputDir = output.resolve("classes")
            kotlinOutputDir = output.resolve("kotlin")
            javaOutputDir = output.resolve("java")
            resourceOutputDir = output.resolve("resources")
            languageVersion = "2.3"
            apiVersion = "2.3"
            jvmTarget = "11"
        }.build()
        val logger = KspGradleLogger(KspGradleLogger.LOGGING_LEVEL_ERROR)
        val exitCode = KotlinSymbolProcessing(config, listOf(KspYataganProcessorProvider()), logger).execute()
        check(exitCode == KotlinSymbolProcessing.ExitCode.OK) { "KSP failed" }
    }
}
