import com.mindtravel.reduction.buildlogic.HostTools

plugins {
    kotlin("jvm")
    `java-library`
}

description = "CARD"
kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.named("test") { kotlin.setSrcDirs(listOf("test/kotlin")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }
base { archivesName.set("card") }
val webAssets = rootProject.layout.buildDirectory.dir("generated/webAssets")
tasks.withType<Exec>().configureEach {
    dependsOn(rootProject.tasks.named("assembleWebAssets"))
    environment("REDUCTION_WEB_ASSETS", webAssets.get().asFile.absolutePath)
}

val privacyTraceFile = layout.buildDirectory.file("reports/privacy/trace.json")
tasks.test {
    systemProperty("reduction.cardPrivacyTrace", privacyTraceFile.get().asFile.absolutePath)
    outputs.file(privacyTraceFile).withPropertyName("privacyTrace")
}

val verifyChartValues by tasks.registering(Exec::class) {
    group = "verification"
    val testScript = file("test/js/chart-values.test.mjs")
    inputs.files(testScript, file("test/resources/com/mindtravel/reduction/plugin/standard/cards/format/chart-values.json"),
        webAssets.map { it.file("plugins/card/chart-table.js") })
    commandLine("node", "--test", testScript)
}
tasks.check { dependsOn(verifyChartValues) }

val verifyRoutes by tasks.registering(Exec::class) {
    group = "verification"
    description = "Check the CARD route diagram against the production catalogs."
    workingDir(rootProject.projectDir)
    commandLine("node", "plugin/standard/cards/format/routes.mjs")
}
tasks.check { dependsOn(verifyRoutes) }

val verifyPrivacyStates by tasks.registering(Exec::class) {
    group = "verification"
    description = "Check observed CARD privacy projections against the documented state machine."
    dependsOn(tasks.test)
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/checks/plugin/standard/cards/format/card-privacy.mjs", "--trace",
        privacyTraceFile.get().asFile.absolutePath)
}
tasks.check { dependsOn(verifyPrivacyStates) }

val verifyComponentCapabilities by tasks.registering(Exec::class) {
    group = "verification"
    inputs.files("resources/com/mindtravel/reduction/plugin/standard/cards/format/component-capabilities.json",
        webAssets.map { it.file("plugins/card/component-capabilities.js") },
        rootProject.file("dev/build/build-card-capabilities.mjs"))
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/build/build-card-capabilities.mjs", "--check")
}
tasks.check { dependsOn(verifyComponentCapabilities) }

val verifyCardResourceIdentity by tasks.registering(Exec::class) {
    group = "verification"
    inputs.files("resources/com/mindtravel/reduction/plugin/standard/cards/format/card-resource-identity.json",
        rootProject.file("runtime/api/resources/network/loopback-hosts.properties"),
        rootProject.file("plugin/standard/cards/ui/render/resource-address.js"),
        rootProject.file("dev/build/build-card-resource-identity.mjs"))
    workingDir(rootProject.projectDir)
    commandLine("node", "dev/build/build-card-resource-identity.mjs", "--check")
}
tasks.check { dependsOn(verifyCardResourceIdentity) }

val dependencyPreparation = rootProject.file("dev/release/dependency_preparation.py")
val checksDirectory = rootProject.file("dev/checks")
val dependencyPython = providers.environmentVariable("PYTHON").orElse(HostTools.python())
val dependencyNodeVersion = providers.exec { commandLine("node", "--version") }.standardOutput.asText.map { it.trim() }
val dependencyNpmVersion = providers.exec {
    commandLine(HostTools.npm(), "--version")
}.standardOutput.asText.map { it.trim() }

val prepareCardBrowserDependencies by tasks.registering(Exec::class) {
    group = "verification"
    description = "Prepare one verified locked dependency install for standalone CARD and UI checks."
    workingDir(rootProject.projectDir)
    inputs.files(checksDirectory.resolve("package.json"), checksDirectory.resolve("package-lock.json"), dependencyPreparation)
    inputs.property("nodeVersion", dependencyNodeVersion)
    inputs.property("npmVersion", dependencyNpmVersion)
    inputs.property("platform", HostTools.cacheKey())
    outputs.dir(checksDirectory.resolve("node_modules"))
    outputs.upToDateWhen { false }
    commandLine(dependencyPython.get(), dependencyPreparation.absolutePath, "ensure",
        "--package-dir", checksDirectory.absolutePath)
}

val attachmentFixtureFile = layout.buildDirectory.file("card-suite/attachments.json")
val attachmentFixtures by tasks.registering(JavaExec::class) {
    description = "Convert the format test corpus to CARD using the production JVM library."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("com.mindtravel.reduction.plugin.standard.cards.format.CardAttachmentFixtures")
    args(attachmentFixtureFile.get().asFile.absolutePath)
    outputs.file(attachmentFixtureFile)
    outputs.file(layout.buildDirectory.file("card-suite/export-routes-observed.json"))
}

val standaloneCheck by tasks.registering(Exec::class) {
    group = "verification"
    description = "Check CARD formats and editing without launching either device host."
    dependsOn(tasks.check, attachmentFixtures, prepareCardBrowserDependencies)
    // Keep browser timing isolated from concurrently scheduled host and unit-test workers.
    mustRunAfter(":dev:checks:integration:desktop-windows:cardLifecycleCheck", ":platform:windows:check", ":dev:checks:integration:application:test", ":platform:android:testReleaseUnitTest")
    workingDir(rootProject.projectDir)
    val tests = fileTree("test/js") {
        include("*.test.mjs")
        exclude("chart-values.test.mjs") // Already included in :check.
        exclude("export-lifecycle.test.mjs") // Runs against the desktop exporter in :dev:checks:integration:desktop-windows:cardLifecycleCheck.
        exclude("performance.test.mjs") // Wall-clock budgets run in the explicit performanceCheck task.
    }
    val reports = attachmentFixtureFile.get().asFile.parentFile
    commandLine(listOf("node", "--test", "--test-concurrency=1",
        "--test-reporter=spec", "--test-reporter-destination=stdout",
        "--test-reporter=junit", "--test-reporter-destination=" + reports.resolve("browser.xml").absolutePath)
        + rootProject.file("dev/checks/support/model/model.test.mjs").absolutePath
        + tests.files.sortedBy { it.name }.map { it.absolutePath })
    environment("CARD_ATTACHMENT_FIXTURES", attachmentFixtureFile.get().asFile.absolutePath)
    environment("CARD_PERF_REPORT", reports.resolve("performance.json").absolutePath)
}

val performanceCheck by tasks.registering(Exec::class) {
    group = "verification"
    description = "Measure CARD rendering and editing timings; run explicitly, not in the deterministic release gate."
    dependsOn(tasks.check, attachmentFixtures, prepareCardBrowserDependencies)
    mustRunAfter(":dev:checks:integration:desktop-windows:cardLifecycleCheck", ":platform:windows:check", ":dev:checks:integration:application:test", ":platform:android:testReleaseUnitTest")
    workingDir(rootProject.projectDir)
    val reports = attachmentFixtureFile.get().asFile.parentFile
    commandLine("node", "--test", "--test-concurrency=1",
        "--test-reporter=spec", "--test-reporter-destination=stdout",
        "--test-reporter=junit", "--test-reporter-destination=" + reports.resolve("performance.xml").absolutePath,
        file("test/js/performance.test.mjs").absolutePath)
    environment("CARD_ATTACHMENT_FIXTURES", attachmentFixtureFile.get().asFile.absolutePath)
    environment("CARD_PERF_REPORT", reports.resolve("performance.json").absolutePath)
}

tasks.register("modelCheck") {
    group = "verification"
    description = "Verify the test model, all standalone CARD contracts, and the real export lifecycle."
    dependsOn(standaloneCheck, ":dev:checks:integration:desktop-windows:cardLifecycleCheck", ":dev:checks:integration:desktop-windows:cardComponentOperationsCheck")
}

val rendererZip by tasks.registering(Zip::class) {
    group = "build"
    description = "Package the standalone CARD browser renderer and its sanitizer."
    dependsOn(verifyRoutes, rootProject.tasks.named("assembleWebAssets"))
    archiveFileName.set("card-renderer.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    from(webAssets.map { it.dir("plugins/card") }) { exclude("privacy-cli.mjs") }
    from(rootProject.file("LICENSE"))
    from(webAssets.map { it.dir("vendor") }) { include("purify.min.js", "DOMPURIFY-LICENSE.txt") }
    from("renderer.md") { rename { "README.md" } }
    from("privacy.md")
    from("routes.md")
    from("resources") {
        include("**/*-routes.json")
        into("src/main/resources")
    }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
tasks.assemble { dependsOn(rendererZip) }

dependencies {
    implementation(project(":runtime:api"))
    api(fileTree(rootProject.file("dev/build/vendor/markdown")) { include("*.jar") })
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}
