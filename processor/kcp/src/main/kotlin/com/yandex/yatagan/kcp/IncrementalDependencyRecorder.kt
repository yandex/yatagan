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

@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package com.yandex.yatagan.kcp

import com.yandex.yatagan.lang.kcp.KcpLexicalScope
import org.jetbrains.kotlin.backend.jvm.ir.getIoFile
import org.jetbrains.kotlin.incremental.components.LookupTracker
import org.jetbrains.kotlin.incremental.components.Position
import org.jetbrains.kotlin.incremental.components.ScopeKind
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.classId
import org.jetbrains.kotlin.ir.util.fileOrNull
import org.jetbrains.kotlin.ir.util.isAnnotationClass
import org.jetbrains.kotlin.name.SpecialNames
import org.jetbrains.kotlin.resolve.sam.SAM_LOOKUP_NAME

internal class IncrementalDependencyRecorder(
    private val lookupTracker: LookupTracker?,
) {
    /**
     * Tells incremental compilation that this root component file depends on every class its
     * graphs read. The generated implementation lives in the component's own file, yet the file's
     * source references almost none of the graph closure — without these records, editing a
     * binding elsewhere never re-triggers generation and the compiled component goes stale.
     *
     * The records never force lazily loaded members: a change of a class itself (annotations, supertypes, Kotlin
     * constructors) is reported under the name of the class, a change of a Java constructor - under `<init>`, and any
     * added, removed or changed member - under [SAM_LOOKUP_NAME] in the scope of the class.
     */
    fun record(file: IrFile, scope: KcpLexicalScope): Int {
        if (lookupTracker == null) return 0
        val rootPath = file.getIoFile()?.path ?: file.fileEntry.name

        fun recordLookup(scopeFqName: String, scopeKind: ScopeKind, name: String) {
            lookupTracker.record(
                filePath = rootPath,
                position = Position.NO_POSITION,
                scopeFqName = scopeFqName,
                scopeKind = scopeKind,
                name = name,
            )
        }

        val classes = withSupertypes(scope.resolvedClasses)
        for (clazz in classes) {
            if (clazz.fileOrNull == file) continue
            val classId = clazz.classId ?: continue
            recordLookup(
                scopeFqName = (classId.outerClassId?.asSingleFqName() ?: classId.packageFqName).asString(),
                scopeKind = ScopeKind.PACKAGE,
                name = classId.shortClassName.asString(),
            )
            recordLookup(
                scopeFqName = classId.asSingleFqName().asString(),
                scopeKind = ScopeKind.CLASSIFIER,
                name = if (clazz.isAnnotationClass || clazz in scope.classesWithReadMembers) {
                    SAM_LOOKUP_NAME.asString()
                } else {
                    SpecialNames.INIT.asString()
                },
            )
        }
        return classes.size
    }

    private fun withSupertypes(classes: Set<IrClass>): Set<IrClass> = buildSet {
        fun visit(clazz: IrClass) {
            if (!add(clazz)) return
            clazz.superTypes.forEach { superType -> superType.classOrNull?.owner?.let(::visit) }
        }
        classes.forEach(::visit)
    }
}
