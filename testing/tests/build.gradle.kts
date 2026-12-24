import com.yandex.yatagan.gradle.ClasspathSourceGeneratorTask
import org.gradle.api.tasks.ClasspathNormalizer

plugins {
    id("yatagan.test-only-module")
}

val enableCoverage = extra["enableCoverage"] as Boolean

val versionsToCheckLoaderCompatibility = listOf(
    "1.0.0",
    "1.1.0",
    "1.2.0",
    "1.3.0",
    "1.5.0",
    "1.6.0",
    "1.6.1",
)

val baseTestRuntime = configurations.register("baseTestRuntime")
val dynamicTestRuntime = configurations.register("dynamicTestRuntime") {
    extendsFrom(baseTestRuntime.get())
}
val compiledTestRuntime = configurations.register("compiledTestRuntime") {
    extendsFrom(baseTestRuntime.get())
}
val kcpCompiler = configurations.register("kcpCompiler")
val kcpPlugin = configurations.register("kcpPlugin")

val daggerApi = configurations.register("daggerApi") {
    extendsFrom(compiledTestRuntime.get())
}
val daggerApiWithReflection = configurations.register("daggerApiWithReflection") {
    extendsFrom(daggerApi.get(), dynamicTestRuntime.get())
}
val daggerProcessor = configurations.register("daggerProcessor")

versionsToCheckLoaderCompatibility.forEach { version ->
    configurations.register("kaptForCompatCheck$version")
    configurations.register("apiForCompatCheck$version")
}

@Suppress("UnstableApiUsage")
dependencies {
    api(project(":testing:source-set"))

    // Third-party test dependencies
    implementation(libs.testing.junit4)
    implementation(libs.testing.roomCompileTesting)

    // Base test dependencies
    implementation(project(":processor:common"))
    implementation(project(":core:model:impl"))
    implementation(project(":core:graph:impl"))
    implementation(project(":api:public"))
    implementation(project(":base:impl"))

    // KSP dependencies
    implementation(project(":lang:ksp"))
    implementation(project(":processor:ksp"))

    // KCP dependencies are kept off the test runtime classpath. Room's compile-testing
    // harness embeds an older compiler, so KCP compilations run in an isolated process.
    kcpCompiler(kotlin("compiler-embeddable"))
    kcpPlugin(project(":processor:kcp"))

    // JAP dependencies
    implementation(project(":lang:jap"))
    implementation(project(":processor:jap"))

    // RT dependencies
    implementation(project(":lang:rt"))
    implementation(libs.poets.java)

    // Heavy test dependencies
    testImplementation(project(":testing:procedural"))

    // For strings
    testImplementation(project(":validation:format"))

    dynamicTestRuntime(project(":api:dynamic"))
    compiledTestRuntime(project(":api:public"))

    daggerApi(libs.testing.dagger.api)
    daggerProcessor(libs.testing.dagger.processor)
    daggerProcessor(kotlin("metadata-jvm"))
    daggerApi(kotlin("stdlib"))

    versionsToCheckLoaderCompatibility.forEach { version ->
        add("kaptForCompatCheck$version", "com.yandex.yatagan:processor-jap:$version")
        add("apiForCompatCheck$version", if (version < "2.0.0")
            "com.yandex.yatagan:api-compiled:$version" else "com.yandex.yatagan:api-public:$version")
    }
}

val generateClasspathProperties = tasks.register<ClasspathSourceGeneratorTask>("generateClasspathProperties") {
    packageName.set("com.yandex.yatagan.generated")
    groups {
        register("ClasspathForCompatCheck") {
            properties {
                versionsToCheckLoaderCompatibility.forEach { version ->
                    val versionId = version.replace("[.-]".toRegex(), "_")
                    register("Kapt$versionId") {
                        classpath = configurations.named("kaptForCompatCheck$version")
                    }
                    register("Api$versionId") {
                        classpath = configurations.named("apiForCompatCheck$version")
                    }
                }
            }
        }
        register("CurrentClasspath") {
            properties {
                register("ApiDynamic") { classpath = dynamicTestRuntime }
                register("ApiCompiled") { classpath = compiledTestRuntime }
                register("KcpCompiler") { classpath = kcpCompiler }
                register("KcpPlugin") { classpath = kcpPlugin }
            }
        }
        register("DaggerClasspath") {
            properties {
                register("Api") { classpath = daggerApi }
                register("ApiWithReflection") { classpath = daggerApiWithReflection }
                register("Processor") { classpath = daggerProcessor }
            }
        }
    }
}

tasks.named("compileKotlin") {
    dependsOn(generateClasspathProperties)
}

val updateGoldenFiles = tasks.register<Test>("updateGoldenFiles") {
    group = "tools"
    description = "Launch tests in a special 'regenerate-golden' mode, where they are do not fail, " +
            "but write their *actual* results as *expected*. Use with care after you've changed some error-reporting " +
            "format and need to regenerate the actual results in batch"
    // Pass the resource directory absolute path
    systemProperty("com.yandex.yatagan.updateGoldenFiles",
        sourceSets.test.get().resources.sourceDirectories.singleFile.absolutePath)

    // Kover runs all the `Test` tasks, but we don't need it to run this one, so explicitly disable it.
    enabled = !enableCoverage
}

tasks.test {
    // Needed for "heavy" tests, as they compile a very large Kotlin project in-process.
    shouldRunAfter(updateGoldenFiles)

    // The generated property contains paths only; track the actual compiler-plugin bundle as test input.
    inputs.files(kcpPlugin).withNormalizer(ClasspathNormalizer::class.java)

    // Increasing this will likely get a negative effect on tests performance as kotlin-compilation seems to be shared
    // between compilation invocations and I still haven't found a way to make it in-process.
    maxParallelForks = 1
}

kotlin {
    sourceSets {
        main {
            kotlin.srcDir(generateClasspathProperties.map { it.generatedSourceDir })
        }
    }
}
