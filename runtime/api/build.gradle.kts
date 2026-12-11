plugins {
    kotlin("jvm")
    `java-library`
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("testFixtures") { kotlin.setSrcDirs(listOf("testFixtures")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {

    compileOnly("org.json:json:20240303")
}

// Fixed tests remain colocated with the production module after the source-root move.
kotlin { sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) } }
sourceSets.test { resources.srcDir("test/resources") }
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

val bundleModelCatalog by tasks.registering(Sync::class) {
    from(rootProject.layout.projectDirectory.dir("dev/release/config")) {
        include("model-plugins.json")
        into("release")
    }
    val defaults = rootProject.file("dev/release/config/settings.json")
    inputs.file(defaults)
    into(layout.buildDirectory.dir("generated/releaseResources"))
    doLast {
        val settings = groovy.json.JsonSlurper().parse(defaults) as Map<*, *>
        val port = settings["pcPort"] as Int
        require(port in 1..65535)
        destinationDir.resolve("release/ssh-port.txt").writeText(port.toString())
    }
}
sourceSets.main { resources.srcDir(bundleModelCatalog) }


tasks.test {
    systemProperty("reduction.promptCatalogSourceRoot", rootProject.projectDir.absolutePath)
    val resolutionCheck = rootProject.file("dev/checks/plugin/model/model-resolution.mjs")
    val resolutionFixtures = rootProject.file("dev/checks/plugin/standard/settings/fixtures/model-resolution.json")
    systemProperty("reduction.modelResolutionCheck", resolutionCheck.absolutePath)
    systemProperty("reduction.modelResolutionFixtures", resolutionFixtures.absolutePath)
    systemProperty("reduction.modelResolutionTrace", layout.buildDirectory.file("model-resolution-trace.json").get().asFile.absolutePath)
    inputs.files(resolutionCheck, resolutionFixtures, rootProject.file("docs/plugin/standard/settings/model-resolution.md"),
        rootProject.file("dev/checks/support/model/model.mjs"), rootProject.file("dev/checks/support/model/documented-machine.mjs"))
    outputs.file(layout.buildDirectory.file("model-resolution-trace.json"))
}
