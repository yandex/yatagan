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

import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Opt-in report of the time each phase takes, see `yatagan.kcp.timingReport` option. Appended to [file] when the module
 * is done, so that modules may share one file.
 */
internal class TimingReport(
    private val file: File,
    private val moduleName: String,
) {
    private val lines = StringBuilder()

    fun time(subject: String, phase: String, wallNs: Long, cpuNs: Long) {
        line(subject, phase, "wallMs=%.1f cpuMs=%.1f".format(java.util.Locale.ROOT, wallNs / 1e6, cpuNs / 1e6))
    }

    fun count(subject: String, name: String, value: Int) {
        line(subject, name, value.toString())
    }

    fun write() {
        file.absoluteFile.parentFile.mkdirs()
        Files.write(
            file.toPath(), lines.toString().toByteArray(),
            StandardOpenOption.CREATE, StandardOpenOption.APPEND,
        )
    }

    private fun line(subject: String, name: String, value: String) {
        lines.append("yatagan-kcp module=").append(moduleName)
            .append(" subject=").append(subject)
            .append(' ').append(name).append(": ").append(value).append('\n')
    }
}

internal inline fun <T> TimingReport?.measure(subject: String, phase: String, block: () -> T): T {
    if (this == null) return block()
    val threads = ManagementFactory.getThreadMXBean()
    val wallStart = System.nanoTime()
    val cpuStart = threads.currentThreadCpuTime
    try {
        return block()
    } finally {
        time(subject, phase, wallNs = System.nanoTime() - wallStart, cpuNs = threads.currentThreadCpuTime - cpuStart)
    }
}
