import java.nio.file.Files
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.LibraryElements
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

sourceSets.main {
    kotlin.setSrcDirs(listOf("src"))
    resources.setSrcDirs(listOf("resources"))
}



sourceSets.test { kotlin.setSrcDirs(listOf("test")) }

dependencies {
    api(project(":runtime:platform"))
    implementation(project(":app:desktop-superagent-host"))
    implementation(project(":logging:runtime-adapter"))
    testImplementation("junit:junit:4.13.2")
    implementation(project(":runtime:api"))
    implementation(project(":runtime:tool"))
    implementation(project(":app:assembly"))
    implementation(project(":runtime:lifecycle"))
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:permissions"))
    implementation(project(":plugin:standard:cards:privacy"))
    implementation(project(":data"))
    implementation(project(":logging"))
    implementation(project(":plugin:standard:chat"))
    implementation(project(":plugin:standard:agent-company"))
    implementation(project(":plugin:standard:cards"))
    implementation(project(":plugin:standard:tasks"))
    implementation(project(":plugin:standard:voice"))
    implementation(project(":plugin:standard:settings"))
    implementation(project(":plugin:model:support"))
    implementation(project(":plugin:device:desktop-capture"))
    runtimeOnly(project(":plugin:model:deepseek"))
    // The host owns the Codex and Dot connections these two vendors are reached through.
    implementation(project(":plugin:model:chatgpt"))
    implementation(project(":plugin:model:chatgpt-dot"))
    implementation(project(":plugin:standard:ui"))
    implementation(project(":plugin:tool:workspace"))
    implementation(project(":plugin:harness:superagent:desktop"))
    implementation(project(":plugin:tool:search"))
    runtimeOnly(project(":plugin:tool:article"))
    runtimeOnly(project(":plugin:tool:calculator"))
    runtimeOnly(project(":plugin:tool:github"))
    implementation(project(":plugin:tool:zhihu"))
    implementation(project(":plugin:tool:wechat"))
    implementation(project(":plugin:tool:email"))
    implementation(project(":plugin:tool:support"))
    implementation(project(":plugin:harness:superagent:host"))
    runtimeOnly(project(":plugin:harness:opencode"))
    runtimeOnly(project(":plugin:device:mika"))
    compileOnly("androidx.annotation:annotation-jvm:1.8.1")
    implementation("org.xerial:sqlite-jdbc:3.46.1.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.json:json:20240303")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation(project(":logging:audit"))
    implementation(project(":plugin:skill"))
    implementation(project(":runtime:workspace"))
    implementation(project(":runtime:chat"))
    implementation(project(":plugin:standard:cards:tools"))
    implementation(project(":plugin:harness:shared"))
}

// The composition entry drives the SuperAgent host through its internal assembly.
val superAgentFriendJars = configurations.compileClasspath.get().incoming.artifactView {
    componentFilter { it is ProjectComponentIdentifier && it.projectPath == ":app:desktop-superagent-host" }
}.files
tasks.named<KotlinCompile>("compileKotlin") {
    dependsOn(superAgentFriendJars)
    compilerOptions.freeCompilerArgs.add(provider {
        "-Xfriend-paths=" + superAgentFriendJars.files.sortedBy { it.path }.joinToString(",") { it.absolutePath }
    })
}

kotlin {
    jvmToolchain(17)
}

tasks.processResources {
    filePermissions { unix("rw-r--r--") }
    from(rootProject.tasks.named("buildReleaseSkins"))
    from(rootProject.tasks.named("buildDocumentCatalog"))
}

tasks.jar { archiveBaseName.set("desktop-host") }


tasks.withType<Test>().configureEach {
    doFirst {
        val profile = Files.createTempDirectory(temporaryDir.toPath(), "profile-").toFile()
        for ((key, child) in mapOf("REDUCTION_CONFIG_DIR" to "config", "REDUCTION_DATA_DIR" to "data",
                "REDUCTION_TOOLS_DIR" to "tools")) {
            environment(key, profile.resolve(child).apply { mkdirs() }.absolutePath)
        }
        systemProperty("user.home", profile.resolve("home").apply { mkdirs() }.absolutePath)
    }
}
