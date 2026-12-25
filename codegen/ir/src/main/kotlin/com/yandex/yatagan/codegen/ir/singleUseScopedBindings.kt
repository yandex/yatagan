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

package com.yandex.yatagan.codegen.ir

import com.yandex.yatagan.core.graph.BindingGraph
import com.yandex.yatagan.core.graph.bindings.AssistedInjectFactoryBinding
import com.yandex.yatagan.core.graph.bindings.Binding
import com.yandex.yatagan.core.model.ScopeModel
import com.yandex.yatagan.core.model.component1
import com.yandex.yatagan.core.model.component2

/**
 * Scoped bindings that need no cache: their only usage is a dependency of a binding that is itself created at most once.
 *
 * Follows `AccessStrategyManager.detectDegenerateUsage` of the KAPT/KSP generator, but keeps the cache in two cases
 * where creation in place could happen more than once: a dependency of an assisted factory is requested by every
 * `create()` call, and a condition receiver is requested by every condition literal rooted in it.
 */
internal fun singleUseScopedBindings(graph: BindingGraph): Set<Binding> {
    val singleDependents = HashMap<Binding, Binding?>()
    for (binding in graph.localBindings.keys) {
        for ((node, _) in binding.dependencies) {
            val dependency = graph.resolveBinding(node)
            if (dependency.owner != graph) continue
            singleDependents[dependency] = if (dependency in singleDependents) null else binding
        }
        for (node in binding.nonStaticConditionProviders) {
            singleDependents[graph.resolveBinding(node)] = null
        }
    }

    val results = HashMap<Binding, Boolean>()
    fun isCreatedOnce(binding: Binding): Boolean = results.getOrPut(binding) {
        val usage = graph.localBindings.getValue(binding)
        val dependent = singleDependents[binding]
        when {
            usage.direct + usage.optional + usage.provider + usage.optionalProvider +
                    usage.lazy + usage.optionalLazy != 1 -> false
            dependent == null || dependent is AssistedInjectFactoryBinding -> false
            dependent.scopes.isNotEmpty() ->
                !graph.requiresSynchronizedAccess || ScopeModel.Reusable !in dependent.scopes
            else -> graph.localBindings.getValue(dependent).provider == 0 && isCreatedOnce(dependent)
        }
    }
    return graph.localBindings.keys.filterTo(HashSet()) { it.scopes.isNotEmpty() && isCreatedOnce(it) }
}
