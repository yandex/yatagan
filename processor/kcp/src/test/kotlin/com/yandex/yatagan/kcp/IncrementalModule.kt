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

@file:OptIn(ExperimentalBuildToolsApi::class, DelicateBuildToolsApi::class)

package com.yandex.yatagan.kcp

import com.yandex.yatagan.Component
import org.jetbrains.kotlin.buildtools.api.CompilationResult
import org.jetbrains.kotlin.buildtools.api.DelicateBuildToolsApi
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import org.jetbrains.kotlin.buildtools.api.KotlinLogger
import org.jetbrains.kotlin.buildtools.api.KotlinToolchains
import org.jetbrains.kotlin.buildtools.api.SourcesChanges
import org.jetbrains.kotlin.buildtools.api.getToolchain
import org.jetbrains.kotlin.buildtools.api.jvm.ClassSnapshotGranularity
import org.jetbrains.kotlin.buildtools.api.jvm.JvmPlatformToolchain
import org.jetbrains.kotlin.buildtools.api.jvm.JvmSnapshotBasedIncrementalCompilationConfiguration
import org.jetbrains.kotlin.buildtools.api.jvm.operations.JvmClasspathSnapshottingOperation
import org.jetbrains.kotlin.buildtools.api.jvm.operations.JvmCompilationOperation
import java.io.File
import javax.inject.Inject
import javax.tools.ToolProvider

/**
 * A module compiled incrementally the way Kotlin Gradle plugin does it: sources are diffed against the previous
 * build, dependencies are diffed by their ABI snapshots.
 */
internal class IncrementalModule(
    private val directory: File,
    private val dependencies: List<IncrementalModule> = emptyList(),
    private val compilerArguments: List<String> = emptyList(),
    private val javac: Boolean = true,
) {
    private val sources = directory.resolve("src")
    private val kotlinClasses = directory.resolve("classes-kotlin")
    private val javaClasses = directory.resolve("classes-java")
    val outputs = listOf(kotlinClasses, javaClasses)
    private var snapshots: List<File> = emptyList()

    fun source(name: String): File = sources.resolve(name)

    fun compile(): Result {
        val logger = RecordingLogger()
        val sourceFiles = sources.walkTopDown().filter { it.isFile }.sorted().toList()
        val classpath = dependencies.flatMap { it.outputs } + libraries
        outputs.forEach { it.mkdirs() }

        val builder = jvm.jvmCompilationOperationBuilder(sourceFiles.map { it.toPath() }, kotlinClasses.toPath())
        builder.compilerArguments.applyCommandLineArguments(listOf(
            "-no-stdlib",
            "-no-reflect",
            "-jvm-target", "11",
            "-module-name", directory.name,
            "-classpath", classpath.joinToString(File.pathSeparator),
        ) + compilerArguments)
        builder[JvmCompilationOperation.INCREMENTAL_COMPILATION] = builder.snapshotBasedIcConfigurationBuilder(
            workingDirectory = directory.resolve("caches").toPath(),
            sourcesChanges = SourcesChanges.ToBeCalculated,
            dependenciesSnapshotFiles = (dependencies.flatMap { it.snapshots } + librarySnapshots).map { it.toPath() },
        ).apply {
            this[JvmSnapshotBasedIncrementalCompilationConfiguration.PRECISE_JAVA_TRACKING] = true
        }.build()

        val startedAt = System.nanoTime()
        val result = execute { it.executeOperation(builder.build(), logger = logger) }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
        if (result == CompilationResult.COMPILATION_SUCCESS) {
            if (javac) compileJava(sourceFiles.filter { it.extension == "java" }, classpath)
            snapshots = outputs.map { snapshot(it, directory.resolve("${it.name}.snapshot"), ClassSnapshotGranularity.CLASS_MEMBER_LEVEL) }
        }
        return Result(
            result = result,
            compiledSources = logger.lines.filter { CompileIteration in it }
                .flatMap { it.substringAfter(CompileIteration).split(", ") }
                .mapTo(linkedSetOf()) { File(it).name },
            log = logger.lines.joinToString("\n"),
            elapsedMs = elapsedMs,
        )
    }

    private fun compileJava(javaSources: List<File>, classpath: List<File>) {
        if (javaSources.isEmpty()) return
        val exitCode = ToolProvider.getSystemJavaCompiler().run(
            null, null, null,
            "-nowarn", "-proc:none", "--release", "11",
            "-d", javaClasses.path,
            "-classpath", (classpath + kotlinClasses).joinToString(File.pathSeparator),
            *javaSources.map { it.path }.toTypedArray(),
        )
        check(exitCode == 0) { "javac failed in ${directory.name}" }
    }

    class Result(
        val result: CompilationResult,
        val compiledSources: Set<String>,
        val log: String,
        val elapsedMs: Long,
    )

    private class RecordingLogger : KotlinLogger {
        val lines = mutableListOf<String>()

        override val isDebugEnabled: Boolean get() = true
        override fun error(msg: String, throwable: Throwable?) = log("e: $msg ${throwable?.stackTraceToString().orEmpty()}")
        override fun warn(msg: String, throwable: Throwable?) = log("w: $msg")
        override fun info(msg: String) = log("i: $msg")
        override fun lifecycle(msg: String) = log("l: $msg")
        override fun debug(msg: String) = log("d: $msg")

        private fun log(line: String) {
            lines += line
        }
    }

    companion object {
        private const val CompileIteration = "[KOTLIN] compile iteration: "

        private val toolchains: KotlinToolchains by lazy {
            KotlinToolchains.loadImplementation(
                System.getProperty("com.yandex.yatagan.kcp.buildToolsClasspath")
                    .split(File.pathSeparatorChar)
                    .map { File(it).toPath() },
            )
        }

        private val jvm: JvmPlatformToolchain get() = toolchains.getToolchain()

        val libraries: List<File> = listOf(Component::class.java, Unit::class.java, Inject::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()) }
            .distinct()

        private val librarySnapshots: List<File> by lazy {
            libraries.map { library ->
                val target = File.createTempFile("library", ".snapshot").apply { deleteOnExit() }
                snapshot(library, target, ClassSnapshotGranularity.CLASS_LEVEL)
            }
        }

        private fun snapshot(classpathEntry: File, target: File, granularity: ClassSnapshotGranularity): File {
            val builder = jvm.classpathSnapshottingOperationBuilder(classpathEntry.toPath())
            builder[JvmClasspathSnapshottingOperation.GRANULARITY] = granularity
            execute { it.executeOperation(builder.build()) }.saveSnapshot(target)
            return target
        }

        private fun <T> execute(block: (KotlinToolchains.BuildSession) -> T): T =
            toolchains.createBuildSession().use(block)
    }
}
