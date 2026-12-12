pluginManagement {
    includeBuild("dev/build/gradle")
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    // The plain-JVM Kotlin plugin lives in the same artifact as the Android one.
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id in setOf("org.jetbrains.kotlin.jvm", "org.jetbrains.kotlin.multiplatform") && requested.version != null) {
                useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
            }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Reduction"

// A production module is declared by its own build file; its Gradle identity is its path.
val excludedModuleDirectories = setOf("build", "node_modules", "src", "test", "tests", "testFixtures",
    "resources", "contracts", "libs", "fixtures")
fun registerModules(directory: File) {
    if (!directory.isDirectory || directory.name.startsWith(".")) return
    val module = directory.resolve("build.gradle.kts").isFile || directory.resolve("build.gradle").isFile
    if (module) include(":" + directory.relativeTo(rootDir).invariantSeparatorsPath.replace('/', ':'))
    directory.listFiles().orEmpty().filter { it.isDirectory && it.name !in excludedModuleDirectories &&
        !(module && it.name == "ui") }.sortedBy { it.name }.forEach(::registerModules)
}
listOf("app", "platform", "runtime", "data", "logging", "plugin").forEach { registerModules(file(it)) }
file("dev/checks/integration").listFiles().orEmpty().filter { it.isDirectory &&
    it.resolve("build.gradle.kts").isFile }.sortedBy { it.name }.forEach { registerModules(it) }
