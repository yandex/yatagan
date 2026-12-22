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

package com.yandex.yatagan.core.model.impl

import com.yandex.yatagan.core.model.NodeModel
import com.yandex.yatagan.lang.Member
import com.yandex.yatagan.lang.Type
import com.yandex.yatagan.lang.common.scope.LexicalScopeBase
import com.yandex.yatagan.lang.scope.CachingMetaFactory
import com.yandex.yatagan.lang.scope.LexicalScope
import com.yandex.yatagan.validation.MayBeInvalid
import com.yandex.yatagan.validation.Validator
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConditionScopeConcurrencyTest {
    private class TestScope : LexicalScopeBase() {
        init {
            ext[CachingMetaFactory] = object : CachingMetaFactory {
                override fun <T, R> createFactory(delegate: LexicalScope.(T) -> R) = delegate
            }
        }
    }

    private class TestVariable(
        scope: LexicalScope,
        override val pathSource: String,
    ) : VariableBaseImpl(), LexicalScope by scope {
        override val root: NodeModel get() = rootNode
        override val path: List<Member> get() = emptyList()
        override val requiresInstance: Boolean get() = false
        override fun validate(validator: Validator) = Unit
        override fun toString(childContext: MayBeInvalid?) = pathSource
    }

    @Test
    fun `condition scopes of one lexical scope are evaluated from several threads`() {
        val scope = TestScope()
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(THREADS)
        try {
            val results = List(THREADS) { thread ->
                executor.submit {
                    start.await()
                    repeat(ITERATIONS) { iteration ->
                        val a = ConditionScopeImpl(TestVariable(scope, "a_${thread}_$iteration"))
                        val b = ConditionScopeImpl(TestVariable(scope, "b_${thread}_$iteration"))
                        assertTrue(a.and(a.not()).isContradiction())
                        assertTrue(a.or(a.not()).isTautology())
                        assertTrue(a.and(b).implies(a.or(b)))
                        assertFalse(a.or(b).implies(a.and(b)))
                    }
                }
            }
            start.countDown()
            results.forEach { it.get(2, TimeUnit.MINUTES) }
        } finally {
            executor.shutdownNow()
        }
    }

    private companion object {
        const val THREADS = 8
        const val ITERATIONS = 5_000

        val rootNode: NodeModel = stub { method ->
            check(method == "getType") { method }
            stub<Type> { check(it == "toString") { it }; "Features" }
        }

        inline fun <reified T : Any> stub(crossinline handler: (method: String) -> Any): T {
            return Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
                handler(method.name)
            } as T
        }
    }
}
