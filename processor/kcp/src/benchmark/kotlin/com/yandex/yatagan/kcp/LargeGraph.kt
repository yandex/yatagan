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
import kotlin.random.Random

/**
 * A graph of [classes] injectable classes: a tenth of them in the module of the components, the rest in its dependency.
 * Every [javaEvery]th class is written in Java (none if it is 0) and every fifth one inherits from a type with several hundred members, the way
 * Android views do. There is a conditional class for every two injectable ones.
 */
internal class LargeGraph(
    private val classes: Int,
    private val roots: Int = 3,
    private val javaEvery: Int = 4,
) {
    private val random = Random(42)
    private val modules = classes / 30
    private val subcomponents = classes / 100
    private val features = classes / 20
    private val guarded = classes / 2

    fun writeTo(lib: File, app: File) {
        lib.write("bench/Annotations.kt", """
            package bench
            import javax.inject.*

            @Scope annotation class RootScope
            @Scope annotation class ChildScope
            interface Contribution
            interface Plugin
        """)
        lib.write("bench/HeavyBase.java", buildString {
            appendLine("package bench;\npublic class HeavyBase {")
            for (i in 0 until 400) {
                appendLine("    public static final int CONSTANT_$i = $i;")
                appendLine("    public java.util.List<String> method$i(String first, int second) { return null; }")
                appendLine("    public int getValue$i() { return 0; }\n    public void setValue$i(int value) {}")
            }
            appendLine("}")
        })
        lib.write("bench/HeavyGroup.java", buildString {
            appendLine("package bench;\npublic class HeavyGroup extends HeavyBase {")
            for (i in 0 until 200) {
                appendLine("    @Override public int getValue$i() { return 1; }\n    public void group$i(HeavyBase child) {}")
            }
            appendLine("}")
        })

        for (index in 0 until classes) {
            val directory = if (isInApp(index)) app else lib
            if (isJava(index)) {
                directory.write("bench/Node$index.java", javaNode(index))
            } else {
                directory.write("bench/Node$index.kt", kotlinNode(index))
            }
            lib.write("bench/Api$index.kt", "package bench\n\ninterface Api$index { fun call$index(): String }")
        }
        for (module in 0 until modules) {
            lib.write("bench/Module$module.kt", module(module))
            lib.write("bench/JavaModule$module.java", javaModule(module))
        }
        for (feature in 0 until features) {
            lib.write("bench/Flags$feature.java", """
                package bench;
                public class Flags$feature {
                    public static boolean isEnabled() { return true; }
                    public static Settings$feature getSettings() { return Settings$feature.INSTANCE; }
                }
            """)
            lib.write("bench/Feature$feature.kt", """
                @file:OptIn(ConditionsApi::class)
                package bench
                import com.yandex.yatagan.*

                object Settings$feature { val isAllowed: Boolean get() = true }

                @ConditionExpression("isEnabled & getSettings.isAllowed", Flags$feature::class)
                annotation class Feature$feature
            """)
        }
        for (index in 0 until guarded) {
            lib.write("bench/Guarded$index.kt", guarded(index))
        }
        for (screen in 0 until subcomponents) {
            lib.write("bench/Screen$screen.kt", """
                package bench
                import javax.inject.*

                class Screen$screen : HeavyGroup() {
                    @Inject lateinit var node: Node$screen
                }
            """)
        }
        for (root in 0 until roots) {
            for (child in 0 until subcomponents) {
                app.write("bench/Child${root}_$child.kt", child(root, child))
            }
            app.write("bench/Root$root.kt", root(root))
        }
    }

    private fun isInApp(index: Int) = index >= classes - classes / 10
    private fun isJava(index: Int) = javaEvery > 0 && index % javaEvery == javaEvery - 1
    private fun isHeavy(index: Int) = index % 5 == 2

    private fun dependencies(index: Int): List<Int> =
        if (index < 10) emptyList() else List(3) { random.nextInt(maxOf(0, index - 400), index) }.distinct()

    private fun kotlinNode(index: Int): String {
        val parameters = dependencies(index).joinToString { dependency ->
            val type = when (dependency % 6) {
                0 -> "Lazy<Node$dependency>"
                1 -> "Provider<Node$dependency>"
                2 -> "Api$dependency"
                else -> "Node$dependency"
            }
            "private val p$dependency: $type"
        }
        val scope = if (index % 7 == 0) "@RootScope " else ""
        val supertypes = listOfNotNull("HeavyGroup()".takeIf { isHeavy(index) }, "Api$index", "Contribution").joinToString()
        return """
            package bench
            import com.yandex.yatagan.*
            import javax.inject.*

            ${scope}class Node$index @Inject constructor($parameters) : $supertypes {
                val state$index = mutableMapOf<String, List<Int>>()
                override fun call$index(): String = "node $index"
                fun first$index(value: Int): Int = value + 1
                fun second$index(value: String): List<String> = listOf(value)
                private fun third$index() = Unit
            }
        """
    }

    private fun javaNode(index: Int): String {
        val parameters = dependencies(index).joinToString { dependency ->
            val type = when (dependency % 6) {
                0 -> "Lazy<Node$dependency>"
                1 -> "Provider<Node$dependency>"
                2 -> "Api$dependency"
                else -> "Node$dependency"
            }
            "$type p$dependency"
        }
        val scope = if (index % 7 == 0) "@RootScope " else ""
        val superclass = if (isHeavy(index)) "extends HeavyGroup " else ""
        return """
            package bench;
            import com.yandex.yatagan.*;
            import javax.inject.*;

            ${scope}public class Node$index ${superclass}implements Api$index, Contribution {
                @Inject public Node$index($parameters) {}
                @Override public String call$index() { return "node $index"; }
                public int first$index(int value) { return value + 1; }
                public java.util.List<String> second$index(String value) { return null; }
            }
        """
    }

    private fun module(module: Int): String {
        val bindings = (module until classes step modules).filter { !isInApp(it) }.joinToString("\n") { index ->
            val collected = when (index % 10) {
                4 -> "\n                @Binds @IntoList fun contribute$index(implementation: Node$index): Contribution"
                5 -> "\n                @Binds @IntoMap @StringKey(\"$index\") fun map$index(implementation: Node$index): Contribution"
                else -> ""
            }
            "                @Binds fun bind$index(implementation: Node$index): Api$index$collected"
        }
        return """
            package bench
            import com.yandex.yatagan.*

            @Module
            interface Module$module {
$bindings
                companion object {
                    @Provides @javax.inject.Named("module$module") fun name(): String = "module$module"
                    @Provides @IntoSet fun plugin(node: Node$module): Plugin = object : Plugin {}
                }
            }
        """
    }

    private fun javaModule(module: Int): String = """
        package bench;
        import com.yandex.yatagan.*;
        import com.yandex.yatagan.Module;
        import javax.inject.*;

        @Module
        public class JavaModule$module {
            ${(0 until 8).joinToString("\n            ") {
                "@Provides @Named(\"java$module.$it\") public static String name$it(Node${module + it} node, Api${module + it} api) { return null; }"
            }}
        }
    """

    private fun guarded(index: Int): String {
        val parameters = listOfNotNull(
            "node: Node$index",
            "previous: Optional<Guarded${index - 1}>".takeIf { index > 0 },
            "sibling: Guarded${index - features}".takeIf { index >= features },
        ).joinToString()
        return """
            @file:OptIn(ConditionsApi::class)
            package bench
            import com.yandex.yatagan.*
            import javax.inject.*

            @Conditional(Feature${index % features}::class)
            class Guarded$index @Inject constructor($parameters)
        """
    }

    private fun appBindings() = (classes - classes / 10 until classes).joinToString("\n") { index ->
        "                @Binds fun bind$index(implementation: Node$index): Api$index"
    }

    private fun child(root: Int, child: Int): String = """
        package bench
        import com.yandex.yatagan.*

        @ChildScope
        @Component(isRoot = false)
        interface Child${root}_$child {
            ${(0 until 10).joinToString("\n            ") { "val node$it: Node${random.nextInt(classes)}" }}

            @Component.Builder
            interface Builder {
                fun create(@BindsInstance value: Long): Child${root}_$child
            }
        }
    """

    private fun root(root: Int): String = """
        package bench
        import com.yandex.yatagan.*
        import javax.inject.*

        @Module(subcomponents = [${(0 until subcomponents).joinToString { "Child${root}_$it::class" }}])
        interface RootModule$root {
${appBindings()}
        }

        @RootScope
        @Component(multiThreadAccess = true, modules = [RootModule$root::class, ${(0 until modules).joinToString { "Module$it::class, JavaModule$it::class" }}])
        interface Root$root {
            val contributions: List<Contribution>
            val contributionsByName: Map<String, Contribution>
            val plugins: Set<Plugin>
            ${(root until classes step 2).joinToString("\n            ") { "val node$it: ${if (it % 3 == 0) "Provider<Node$it>" else "Node$it"}" }}
            ${(root until guarded step 3).joinToString("\n            ") { "val guarded$it: Optional<Guarded$it>" }}
            ${(0 until subcomponents).joinToString("\n            ") { "val child$it: Child${root}_$it.Builder" }}
            ${(0 until subcomponents).joinToString("\n            ") { "fun inject(screen: Screen$it)" }}
        }
    """

    private fun File.write(name: String, text: String) =
        resolve(name).apply { parentFile.mkdirs() }.writeText(text.trimIndent())
}
