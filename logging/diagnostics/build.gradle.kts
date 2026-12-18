plugins {
    kotlin("jvm")
    `java-library`
}
kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }
base { archivesName.set("diagnostics") }
dependencies {
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}
tasks.test {
    systemProperty("reduction.repository", rootProject.projectDir.absolutePath)
    inputs.files(rootProject.file("docs/logging/diagnostics/README.md"),
        rootProject.file("dev/checks/support/model/model.mjs"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"),
        rootProject.file("dev/checks/logging/diagnostics/diagnostics.mjs"))
}
configurations.configureEach {
    withDependencies {
        check(filterIsInstance<ProjectDependency>().isEmpty()) {
            "Diagnostics is an independent component and cannot depend on business or host modules"
        }
    }
}
