plugins { kotlin("multiplatform") }

apply(from = "prompt-resources.gradle.kts")

base { archivesName.set("core") }
kotlin {
    jvm()
    jvmToolchain(17)
    sourceSets {
        commonMain {
            kotlin.setSrcDirs(listOf("src/common"))
            kotlin.srcDir(tasks.named("generatePromptPack"))
        }
        jvmMain {
            dependencies {
                implementation(project(":runtime:api"))
                implementation(project(":runtime:permissions"))
                compileOnly("org.json:json:20240303")
            }
            kotlin.setSrcDirs(listOf("src/jvm"))
            resources.setSrcDirs(listOf("resources"))
            resources.srcDir(tasks.named("bundleWorkflowDefaults"))
        }
        commonTest { kotlin.setSrcDirs(emptyList<String>()) }
        jvmTest {
            kotlin.setSrcDirs(listOf("test/kotlin"))
            resources.setSrcDirs(listOf("test/resources"))
            dependencies {
                implementation(kotlin("test-junit"))
                implementation(project(":runtime:api"))
            }
        }
    }
}
