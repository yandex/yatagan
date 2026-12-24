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

@file:OptIn(ExperimentalBuildToolsApi::class)

package com.yandex.yatagan.kcp

import org.assertj.core.api.Assertions.assertThat
import org.jetbrains.kotlin.buildtools.api.CompilationResult
import org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Which edits must bring the file of a root component back to compilation, for a graph class that lives in the module
 * of the component ("app") and in its dependency ("lib"):
 *
 * - any change of the constructors, the annotated members or the annotations the graph reads;
 * - a member that did not exist in the previous build, including one added to a supertype;
 * - an edit that makes the graph invalid, which then fails the build.
 *
 * An edit of a class out of the graph, or of a member the graph does not read, must not recompile the component. Other
 * classes of the graph must not be recompiled because of the component.
 */
@RunWith(Parameterized::class)
class IncrementalCompilationTest(
    private val graphModule: String,
) {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var modules: Map<String, IncrementalModule>

    @Before
    fun setUp() {
        val pluginArguments = listOf("-Xplugin=${System.getProperty("com.yandex.yatagan.kcp.pluginJar")}")
        val lib = IncrementalModule(temporaryFolder.newFolder("lib"), compilerArguments = pluginArguments)
        val app = IncrementalModule(
            temporaryFolder.newFolder("app"),
            dependencies = listOf(lib),
            compilerArguments = pluginArguments,
        )
        modules = mapOf("lib" to lib, "app" to app)

        for ((name, text) in graphSources) {
            write(graphModule, name, text)
        }
        write("app", "AppTarget.kt", """
            package test

            class AppTarget : KotlinTargetBase()
        """)
        write("app", "AppImplementation.kt", """
            package test

            import javax.inject.Inject

            class AppImplementation @Inject constructor() : ImplementationBase()
        """)
        write("app", "AppModule.kt", """
            package test

            import com.yandex.yatagan.Binds
            import com.yandex.yatagan.Module

            @Module
            interface AppModule {
                @Binds fun inheritedApi(implementation: AppImplementation): InheritedApi
            }
        """)
        write("app", "Root.kt", """
            package test

            import com.yandex.yatagan.Component
            import com.yandex.yatagan.Optional

            @Component(
                modules = [KotlinModule::class, JavaModule::class, ObjectModule::class, AppModule::class],
                dependencies = [KotlinDependencies::class],
            )
            interface Root : RootBase {
                val kotlinService: KotlinService
                val javaService: JavaService
                fun inject(target: KotlinTarget)
                fun inject(target: JavaTarget)
                fun inject(target: AppTarget)
                val inheritedApi: InheritedApi
                val conditionalService: Optional<ConditionalService>
                val assistedServiceFactory: AssistedServiceFactory

                @Component.Builder
                interface Builder {
                    fun create(dependencies: KotlinDependencies): Root
                }
            }
        """)

        assertBuilds(compile())
    }

    @Test
    fun `constructor parameter is added to a Kotlin class`() {
        edit("KotlinService.kt", "helper: KotlinHelper", "helper: KotlinHelper, other: JavaHelper")
        assertRootRecompiled()
    }

    @Test
    fun `constructor parameter is added to a Java class`() {
        edit("JavaService.java", "KotlinHelper helper", "KotlinHelper helper, JavaHelper other")
        assertRootRecompiled()
    }

    @Test
    fun `Inject is removed from a Kotlin constructor`() {
        edit("KotlinHelper.kt", "@Inject constructor", "constructor")
        assertRootFails()
    }

    @Test
    fun `Inject is removed from a Java constructor`() {
        edit("JavaHelper.java", "@Inject public", "public")
        assertRootFails()
    }

    @Test
    fun `qualifier is changed on a constructor parameter of a Kotlin class`() {
        edit("KotlinQualified.kt", "@Named(\"used\")", "@Named(\"missing\")")
        assertRootFails()
    }

    @Test
    fun `qualifier is changed on a constructor parameter of a Java class`() {
        edit("JavaQualified.java", "@Named(\"used\")", "@Named(\"missing\")")
        assertRootFails()
    }

    @Test
    fun `scope is added to a Kotlin class`() {
        edit("KotlinHelper.kt", "class", "@Singleton\nclass")
        assertRootFails()
    }

    @Test
    fun `scope is added to a Java class`() {
        edit("JavaHelper.java", "public class", "@Singleton public class")
        assertRootFails()
    }

    @Test
    fun `binding is added to a Kotlin module`() {
        edit("KotlinModule.kt", "// members", "@Provides fun duplicate(): String = \"\"")
        assertRootFails()
    }

    @Test
    fun `binding is added to a Kotlin object module`() {
        edit("ObjectModule.kt", "// members", "@Provides fun duplicate(): String = \"\"")
        assertRootFails()
    }

    @Test
    fun `binding is added to a Java module`() {
        edit("JavaModule.java", "// members", "@Provides public static String duplicate() { return \"\"; }")
        assertRootFails()
    }

    @Test
    fun `binding is added to a supertype of a Kotlin module`() {
        edit("ModuleBase.kt", "// members", "@Provides fun duplicate(): String = \"\"")
        assertRootFails()
    }

    @Test
    fun `binding is removed from a Kotlin module`() {
        edit("KotlinModule.kt", "@Provides fun string(): String = \"\"", "")
        assertRootFails()
    }

    @Test
    fun `field injection is added to a Kotlin class`() {
        edit("KotlinTarget.kt", "// members", "@Inject lateinit var unbound: LongArray")
        assertRootFails()
    }

    @Test
    fun `field injection is added to a Java class`() {
        edit("JavaTarget.java", "// members", "@Inject public long[] unbound;")
        assertRootFails()
    }

    @Test
    fun `field injection is added to a supertype of a Kotlin class`() {
        edit("KotlinTargetBase.kt", "// members", "@Inject lateinit var unbound: LongArray")
        assertRootFails()
    }

    @Test
    fun `field injection is added to a supertype of a Java class`() {
        edit("JavaTargetBase.java", "// members", "@Inject public long[] unbound;")
        assertRootFails()
    }

    @Test
    fun `entry point is added to a supertype of the component`() {
        edit("RootBase.kt", "// members", "val unbound: LongArray")
        assertRootFails()
    }

    @Test
    fun `provision is added to a component dependency`() {
        edit("KotlinDependencies.kt", "// members", "val duplicate: String")
        assertRootFails()
    }

    @Test
    fun `supertype of a bound class loses its interface`() {
        edit("ImplementationBase.kt", " : InheritedApi", "")
        assertRootFails()
    }

    @Test
    fun `Conditional is added to a class`() {
        edit("KotlinHelper.kt", "class", "@OptIn(com.yandex.yatagan.ConditionsApi::class)\n@com.yandex.yatagan.Conditional(KotlinFeature::class)\nclass")
        assertRootFails()
    }

    @Test
    fun `Conditional is removed from a class`() {
        edit("ConditionalService.kt", "@Conditional(KotlinFeature::class)", "")
        assertRootRecompiled()
    }

    @Test
    fun `feature of a conditional class is changed`() {
        edit("ConditionalService.kt", "KotlinFeature::class", "OtherFeature::class")
        assertRootRecompiled()
    }

    @Test
    fun `expression of a feature is changed`() {
        edit("KotlinFeature.kt", "isEnabled", "isMissing")
        assertRootFails()
    }

    @Test
    fun `condition method of a Java class is removed`() {
        edit("JavaFlags.java", "boolean isEnabled", "boolean isRenamed")
        assertRootFails()
    }

    @Test
    fun `condition method of a Kotlin object is removed`() {
        edit("KotlinFlags.kt", "fun isEnabled", "fun isRenamed")
        assertRootFails()
    }

    @Test
    fun `type in the middle of a condition path is changed`() {
        edit("JavaFlags.java", "KotlinSettings getSettings", "Object getSettings")
        assertRootFails()
    }

    @Test
    fun `type of the last member of a condition path is changed`() {
        edit("KotlinSettings.kt", "isAllowed: Boolean = true", "isAllowed: String = \"\"")
        assertRootFails()
    }

    @Test
    fun `member of a condition path is moved to a supertype and changed there`() {
        edit("KotlinSettings.kt", "val isAllowed: Boolean = true", "")
        edit("KotlinSettingsBase.kt", "// members", "val isAllowed: Boolean = true")
        assertRootRecompiled()
        edit("KotlinSettingsBase.kt", "isAllowed: Boolean = true", "isAllowed: String = \"\"")
        assertRootFails()
    }

    @Test
    fun `dependency is added to an assisted constructor`() {
        edit("AssistedService.kt", "helper: KotlinHelper", "helper: KotlinHelper, unbound: LongArray")
        assertRootFails()
    }

    @Test
    fun `assisted parameter is added to a constructor`() {
        edit("AssistedService.kt", "helper: KotlinHelper", "helper: KotlinHelper, @Assisted name: String")
        assertRootFails()
    }

    @Test
    fun `parameter is added to an assisted factory`() {
        edit("AssistedServiceFactory.kt", "number: Int", "number: Int, name: String")
        assertRootFails()
    }

    @Test
    fun `graph class is deleted together with its binding`() {
        edit("KotlinModule.kt", "@Provides fun api(impl: KotlinImplementation): KotlinApi = impl", "")
        delete("KotlinImplementation.kt")
        assertRootFails()
    }

    @Test
    fun `Kotlin class is replaced with a Java class without Inject`() {
        delete("KotlinHelper.kt")
        write(graphModule, "KotlinHelper.java", "package test;\n\npublic class KotlinHelper {}")
        assertRootFails()
    }

    @Test
    fun `class out of the graph is changed`() {
        edit("Outsider.kt", "// members", "fun added() = Unit")
        assertRootNotRecompiled()
    }

    @Test
    fun `method is added to a Kotlin class with an injected constructor`() {
        edit("KotlinService.kt", "// members", "fun added() = Unit")
        assertRootNotRecompiled()
    }

    @Test
    fun `method is added to a Java class with an injected constructor`() {
        // Kotlin does not diff the Java sources of the module being compiled, an edit there affects every user of the class.
        assumeTrue(graphModule == "lib")
        edit("JavaService.java", "// members", "public void added() {}")
        assertRootNotRecompiled()
    }

    @Test
    fun `other graph classes are not recompiled`() {
        edit("KotlinService.kt", "helper: KotlinHelper", "helper: KotlinHelper, other: JavaHelper")
        val result = compile()
        assertBuilds(result)
        // KotlinTarget refers to KotlinService in its source.
        val expected = if (graphModule == "app") arrayOf("KotlinService.kt", "KotlinTarget.kt", "Root.kt") else arrayOf("Root.kt")
        assertThat(result.compiledSources).withFailMessage(result.log).containsOnly(*expected)
    }

    @Test
    fun `invalid graph keeps failing until it is fixed`() {
        edit("KotlinHelper.kt", "@Inject constructor", "constructor")
        assertRootFails()
        assertRootFails()
        edit("KotlinHelper.kt", "constructor", "@Inject constructor")
        assertBuilds(compile())
    }

    private fun assertRootRecompiled() {
        val result = compile()
        assertBuilds(result)
        assertThat(result.compiledSources).withFailMessage(result.log).contains("Root.kt")
    }

    private fun assertRootNotRecompiled() {
        val result = compile()
        assertBuilds(result)
        assertThat(result.compiledSources).withFailMessage(result.log).doesNotContain("Root.kt")
    }

    private fun assertRootFails() {
        val result = compile()
        assertThat(result.result).withFailMessage(result.log).isEqualTo(CompilationResult.COMPILATION_ERROR)
        assertThat(result.log).contains("test.Root")
    }

    private fun assertBuilds(result: IncrementalModule.Result) {
        assertThat(result.result).withFailMessage(result.log).isEqualTo(CompilationResult.COMPILATION_SUCCESS)
    }

    private fun compile(): IncrementalModule.Result {
        assertBuilds(modules.getValue("lib").compile())
        return modules.getValue("app").compile()
    }

    private fun edit(name: String, old: String, new: String) {
        val file = modules.getValue(graphModule).source(name)
        val text = file.readText()
        assertThat(text).contains(old)
        file.writeText(text.replaceFirst(old, new))
    }

    private fun delete(name: String) {
        assertThat(modules.getValue(graphModule).source(name).delete()).isTrue()
    }

    private fun write(module: String, name: String, text: String) {
        modules.getValue(module).source(name).apply { parentFile.mkdirs() }.writeText(text.trimIndent())
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun parameters(): List<String> = listOf("app", "lib")

        private val graphSources = mapOf(
            "KotlinHelper.kt" to """
                package test

                import javax.inject.Inject
                import javax.inject.Singleton

                class KotlinHelper @Inject constructor()
            """,
            "JavaHelper.java" to """
                package test;

                import javax.inject.Inject;
                import javax.inject.Singleton;

                public class JavaHelper {
                    @Inject public JavaHelper() {}
                }
            """,
            "KotlinQualified.kt" to """
                package test

                import javax.inject.Inject
                import javax.inject.Named

                class KotlinQualified @Inject constructor(@Named("used") value: Int)
            """,
            "JavaQualified.java" to """
                package test;

                import javax.inject.Inject;
                import javax.inject.Named;

                public class JavaQualified {
                    @Inject public JavaQualified(@Named("used") int value) {}
                }
            """,
            "KotlinService.kt" to """
                package test

                import javax.inject.Inject

                class KotlinService @Inject constructor(helper: KotlinHelper, qualified: KotlinQualified, api: KotlinApi) {
                    // members
                }
            """,
            "JavaService.java" to """
                package test;

                import javax.inject.Inject;

                public class JavaService {
                    @Inject public JavaService(KotlinHelper helper, JavaQualified qualified, JavaHelper javaHelper) {}
                    // members
                }
            """,
            "KotlinApi.kt" to """
                package test

                interface KotlinApi
            """,
            "KotlinImplementation.kt" to """
                package test

                import javax.inject.Inject

                class KotlinImplementation @Inject constructor() : KotlinApi
            """,
            "InheritedApi.kt" to """
                package test

                interface InheritedApi
            """,
            "ImplementationBase.kt" to """
                package test

                abstract class ImplementationBase : InheritedApi
            """,
            "ModuleBase.kt" to """
                package test

                import com.yandex.yatagan.Provides

                abstract class ModuleBase {
                    // members
                }
            """,
            "KotlinModule.kt" to """
                package test

                import com.yandex.yatagan.Module
                import com.yandex.yatagan.Provides

                @Module
                class KotlinModule : ModuleBase() {
                    @Provides fun string(): String = ""
                    @Provides fun api(impl: KotlinImplementation): KotlinApi = impl
                    // members
                }
            """,
            "ObjectModule.kt" to """
                package test

                import com.yandex.yatagan.Module
                import com.yandex.yatagan.Provides
                import javax.inject.Named

                @Module
                object ObjectModule {
                    @Provides @Named("used") fun number(): Int = 1
                    // members
                }
            """,
            "JavaModule.java" to """
                package test;

                import com.yandex.yatagan.Module;
                import com.yandex.yatagan.Provides;

                @Module
                public class JavaModule {
                    @Provides public static Long number() { return 1L; }
                    // members
                }
            """,
            "KotlinTargetBase.kt" to """
                package test

                import javax.inject.Inject

                abstract class KotlinTargetBase {
                    // members
                }
            """,
            "KotlinTarget.kt" to """
                package test

                import javax.inject.Inject

                class KotlinTarget : KotlinTargetBase() {
                    @Inject lateinit var service: KotlinService
                    // members
                }
            """,
            "JavaTargetBase.java" to """
                package test;

                import javax.inject.Inject;

                public class JavaTargetBase {
                    // members
                }
            """,
            "JavaTarget.java" to """
                package test;

                import javax.inject.Inject;

                public class JavaTarget extends JavaTargetBase {
                    @Inject public JavaService service;
                    // members
                }
            """,
            "RootBase.kt" to """
                package test

                interface RootBase {
                    val string: String
                    // members
                }
            """,
            "KotlinDependencies.kt" to """
                package test

                interface KotlinDependencies {
                    val double: Double
                    // members
                }
            """,
            "KotlinSettingsBase.kt" to """
                package test

                abstract class KotlinSettingsBase {
                    // members
                }
            """,
            "KotlinSettings.kt" to """
                package test

                class KotlinSettings : KotlinSettingsBase() {
                    val isAllowed: Boolean = true
                }
            """,
            "JavaFlags.java" to """
                package test;

                public class JavaFlags {
                    public static boolean isEnabled() { return true; }
                    public static KotlinSettings getSettings() { return null; }
                }
            """,
            "KotlinFlags.kt" to """
                package test

                object KotlinFlags {
                    @JvmStatic fun isEnabled(): Boolean = true
                }
            """,
            "KotlinFeature.kt" to """
                @file:OptIn(com.yandex.yatagan.ConditionsApi::class)

                package test

                import com.yandex.yatagan.ConditionExpression

                @ConditionExpression(
                    "JavaFlags::isEnabled & JavaFlags::getSettings.isAllowed & KotlinFlags::isEnabled",
                    JavaFlags::class, KotlinFlags::class,
                )
                annotation class KotlinFeature
            """,
            "OtherFeature.kt" to """
                @file:OptIn(com.yandex.yatagan.ConditionsApi::class)

                package test

                import com.yandex.yatagan.ConditionExpression

                @ConditionExpression("isEnabled", JavaFlags::class)
                annotation class OtherFeature
            """,
            "ConditionalService.kt" to """
                @file:OptIn(com.yandex.yatagan.ConditionsApi::class)

                package test

                import com.yandex.yatagan.Conditional
                import javax.inject.Inject

                @Conditional(KotlinFeature::class)
                class ConditionalService @Inject constructor()
            """,
            "AssistedService.kt" to """
                package test

                import com.yandex.yatagan.Assisted
                import com.yandex.yatagan.AssistedInject

                class AssistedService @AssistedInject constructor(@Assisted number: Int, helper: KotlinHelper)
            """,
            "AssistedServiceFactory.kt" to """
                package test

                import com.yandex.yatagan.AssistedFactory

                @AssistedFactory
                interface AssistedServiceFactory {
                    fun create(number: Int): AssistedService
                }
            """,
            "Outsider.kt" to """
                package test

                class Outsider {
                    // members
                }
            """,
        )
    }
}
