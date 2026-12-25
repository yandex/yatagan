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
import com.sun.management.OperatingSystemMXBean
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import javax.tools.ToolProvider
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.system.exitProcess

private const val MaxSlotsPerSwitch = "yatagan.experimental.maxSlotsPerSwitch"

/**
 * Compares the compilation of a generated [LargeGraph] with no processing, with KCP and with KSP.
 *
 * Arguments: `[classes] [iterations] [compare with KSP] [every Nth class in Java]`. The last iteration is the most representative
 * one: JIT is warm by then, as it is in the Gradle and Kotlin daemons.
 */
fun main(args: Array<String>) {
    val classes = args.getOrNull(0)?.toInt() ?: 3000
    val iterations = args.getOrNull(1)?.toInt() ?: 5
    val withKsp = args.getOrNull(2)?.toBoolean() ?: true
    val javaEvery = args.getOrNull(3)?.toInt() ?: 4
    val directory = Files.createTempDirectory("yatagan-kcp-benchmark").toFile()
    try {
        Benchmark(directory, classes, withKsp, javaEvery).run(iterations)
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
    private val withKsp: Boolean,
    private val javaEvery: Int,
) {
    private val lib = IncrementalModule(directory.resolve("lib"))
    private val appSources = directory.resolve("app-src")

    fun run(iterations: Int) {
        LargeGraph(classes, javaEvery = javaEvery).writeTo(lib = lib.source(""), app = appSources)
        lib.compileOrFail()

        repeat(iterations) { iteration ->
            val plainModule = app("plain-$iteration", javac = true)
            val plain = measure { plainModule.compileOrFail() }

            val report = directory.resolve("kcp-$iteration.txt")
            val compilerReport = directory.resolve("compiler-$iteration.txt")
            val kcpModule = app(
                name = "kcp-$iteration",
                "-Xplugin=${System.getProperty("com.yandex.yatagan.kcp.pluginJar")}",
                "-P", "plugin:com.yandex.yatagan:yatagan.kcp.timingReport=$report",
                "-P", "plugin:com.yandex.yatagan:$MaxSlotsPerSwitch=100",
                "-Xdump-perf=$compilerReport",
            )
            val kcp = measure { kcpModule.compileOrFail() }

            println("iteration $iteration: plain kotlinc: $plain; kotlinc with KCP: $kcp")
            println(report.readText().prependIndent("    "))
            println(compilerReport.readText().prependIndent("    "))

            if (withKsp) {
                val kspOutput = directory.resolve("ksp-$iteration")
                val ksp = measure { runKsp(kspOutput) }
                val javac = measure { compileGeneratedJava(kspOutput, plainModule) }
                println("iteration $iteration: KSP: $ksp; javac of its output: $javac")
            }

            if (iteration == iterations - 1 && kcpModule.source("bench/Node${classes - 4}.kt").exists()) {
                val sibling = kcpModule.source("bench/Unrelated.kt")
                sibling.writeText("package bench\n\nclass Unrelated")
                measureIncremental("unrelated class added", kcpModule)
                val node = kcpModule.source("bench/Node${classes - 4}.kt")
                node.writeText(node.readText().replace("@Inject constructor(", "@Inject constructor(added: Node0, "))
                measureIncremental("constructor changed", kcpModule)
            }
        }
    }

    private fun measureIncremental(edit: String, module: IncrementalModule) {
        val compiled: Set<String>
        val cost = measure { compiled = module.compileOrFail().compiledSources }
        println("incremental KCP, $edit: $cost, ${compiled.size} files compiled")
    }

    /** CPU time covers all threads, it is less sensitive to other work on the machine than the wall time. */
    private inline fun measure(block: () -> Unit): String {
        contract { callsInPlace(block, InvocationKind.EXACTLY_ONCE) }
        val system = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
        val wall = System.nanoTime()
        val cpu = system.processCpuTime
        block()
        return "${(System.nanoTime() - wall) / 1_000_000} ms (cpu ${(system.processCpuTime - cpu) / 1_000_000} ms)"
    }

    private fun app(name: String, vararg arguments: String, javac: Boolean = false): IncrementalModule {
        val module = IncrementalModule(directory.resolve(name), listOf(lib), arguments.toList(), javac)
        appSources.copyRecursively(module.source(""))
        return module
    }

    private fun IncrementalModule.compileOrFail(): IncrementalModule.Result = compile().also {
        check(it.result == CompilationResult.COMPILATION_SUCCESS) {
            it.log.lineSequence().filter { line -> line.startsWith("e: ") }.joinToString("\n")
        }
    }

    private fun compileGeneratedJava(output: File, app: IncrementalModule) {
        val classpath = lib.outputs + app.outputs + IncrementalModule.libraries
        val exitCode = ToolProvider.getSystemJavaCompiler().run(
            null, null, null,
            "-nowarn", "-proc:none", "--release", "11",
            "-d", output.resolve("classes").apply { mkdirs() }.path,
            "-classpath", classpath.joinToString(File.pathSeparator),
            *output.resolve("java").walkTopDown().filter { it.isFile }.map { it.path }.toList().toTypedArray(),
        )
        check(exitCode == 0) { "javac failed" }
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
            processorOptions = mapOf(MaxSlotsPerSwitch to "100")
        }.build()
        val logger = KspGradleLogger(KspGradleLogger.LOGGING_LEVEL_ERROR)
        val exitCode = KotlinSymbolProcessing(config, listOf(KspYataganProcessorProvider()), logger).execute()
        check(exitCode == KotlinSymbolProcessing.ExitCode.OK) { "KSP failed" }
    }
}
