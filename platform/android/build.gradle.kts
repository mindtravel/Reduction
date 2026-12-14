import com.mindtravel.reduction.buildlogic.GenerateWebAssets
import com.mindtravel.reduction.buildlogic.StageWebAssets
import com.mindtravel.reduction.buildlogic.GenerateLauncherIcons
import java.util.Properties

plugins {
    id("com.mindtravel.reduction.buildlogic")
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropsFile = rootProject.file(
    providers.environmentVariable("REDUCTION_ANDROID_KEYSTORE_PROPERTIES").orElse("dev/local/keystore.properties").get()
)
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

val releaseVersion = Properties().apply { rootProject.file("dev/release/version.properties").inputStream().use(::load) }
val appVersionCode = (project.findProperty("appVersionCode") as String?)?.toInt() ?: releaseVersion.getProperty("versionCode").toInt()
val appVersionName = (project.findProperty("appVersionName") as String?) ?: releaseVersion.getProperty("versionName")

// The SSH port lives in PcProfile. The HTTP endpoint is loopback on the paired computer.
val desktopDefaultsFile = rootProject.layout.projectDirectory.file("runtime/api/resources/desktop-defaults.json")
val desktopDefaults = groovy.json.JsonSlurper().parseText(providers.fileContents(desktopDefaultsFile).asText.get()) as Map<*, *>
val phoneBackendPort = (providers.gradleProperty("phoneBackendPort").orNull ?: desktopDefaults["port"].toString()).toIntOrNull()
require(phoneBackendPort != null && phoneBackendPort in 1..65535) { "phoneBackendPort must be an integer in 1..65535" }
val phoneBackendHost = when (desktopDefaults["bindHost"]) {
    "127.0.0.1", "localhost" -> "127.0.0.1"
    "::1" -> "[::1]"
    else -> error("The phone must address the paired backend on loopback")
}
val relayAlternatePort = desktopDefaults["relayAlternatePort"].toString().toInt()
require(relayAlternatePort in 1..65535)
val remoteCommands = desktopDefaults["remoteCommands"] as Map<*, *>
fun remoteCommand(name: String): String {
    val command = remoteCommands[name] as? String ?: error("Missing remote command $name")
    require(command.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]*"))) { "Invalid remote command $name" }
    return groovy.json.JsonOutput.toJson(command)
}
val mikaPhonePort = desktopDefaults["mikaPhonePort"].toString().toInt()
require(mikaPhonePort in 1024..65535) { "Mika's local port must be in 1024..65535" }

// Both packages consume the root-owned source identity and complete input manifest.
val writeTraceVersion = rootProject.tasks.named("writeTraceVersion")
tasks.matching { it.name.startsWith("process") && it.name.endsWith("JavaRes") }.configureEach {
    dependsOn(writeTraceVersion)
}

android {
    sourceSets.getByName("main").java.setSrcDirs(listOf("src"))
    sourceSets.getByName("main").manifest.srcFile("AndroidManifest.xml")
    sourceSets.getByName("main").res.setSrcDirs(listOf("resources/android"))
    sourceSets.getByName("test").java.setSrcDirs(listOf("test"))
    sourceSets.getByName("test").resources.setSrcDirs(listOf("test/resources"))
    sourceSets.getByName("androidTest").java.setSrcDirs(listOf("instrumentation"))
    sourceSets.getByName("main").assets.setSrcDirs(listOf(
        file("resources/assets"),
        rootProject.file("plugin/tool/article/resources"),
    ))
    sourceSets.getByName("main").res.srcDir(rootProject.file("plugin/standard/voice/resources/android"))
    sourceSets.getByName("main").resources.srcDir(writeTraceVersion)
    namespace = "com.mindtravel.reduction"
    compileSdk = 35

    defaultConfig {
        // The installed app's identity. Changing it would make Android treat this as a different app:
        // no update in place, settings and cards left behind.
        applicationId = "com.mindtravel.deepseekassistant"
        testInstrumentationRunner = if (providers.gradleProperty("manualInputSmoke").orNull == "true")
            "com.mindtravel.reduction.platform.android.ManualInputInstrumentation"
        else "com.mindtravel.reduction.platform.android.CardRenderInstrumentation"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "PHONE_BACKEND_HOST", "\"$phoneBackendHost\"")
        buildConfigField("int", "PHONE_BACKEND_PORT", phoneBackendPort.toString())
        buildConfigField("int", "RELAY_ALTERNATE_PORT", relayAlternatePort.toString())
        buildConfigField("String", "REMOTE_WINDOWS_CURL", remoteCommand("windowsCurl"))
        buildConfigField("String", "REMOTE_POSIX_CURL", remoteCommand("posixCurl"))
        buildConfigField("int", "MIKA_PHONE_PORT", mikaPhonePort.toString())
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = keystorePropsFile.parentFile.resolve(keystoreProps["storeFile"] as String)
                storePassword = keystoreProps["storePassword"] as String
                keyAlias = keystoreProps["keyAlias"] as String
                keyPassword = keystoreProps["keyPassword"] as String
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        create("beta") {
            initWith(getByName("release"))
            applicationIdSuffix = ".beta"
            matchingFallbacks += "release"
        }
        debug {
            applicationIdSuffix = ".debug"
        }
        create("internal") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".internal"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        noCompress += "onnx"
    }

    lint {
        baseline = file("lint-baseline.xml")
        error += "CheckResult"
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
        // Apache jars reached through runtime:workspace each carry the same notice files.
        resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*")
        // The standard voice module provides these classpath entries for Windows. Android plays the R.raw copies.
        resources.excludes += setOf(
            "/ack_done.wav", "/ack_hum.wav", "/cue_failed.wav",
            "/cue_no_network.wav", "/cue_not_heard.wav", "/cue_retrying.wav",
        )
        // The Kotlin API loads only libsherpa-onnx-jni.so (which needs libonnxruntime.so).
        // The C and C++ API libraries in the AAR are never loaded.
        jniLibs.excludes += setOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
    }
}

androidComponents.onVariants { variant ->
    val internalSkins = variant.buildType in setOf("internal", "debug")
    val skinGenerator = if (internalSkins) "buildSkins" else "buildReleaseSkins"
    val assetProducers = listOf("assembleWebAssets", skinGenerator, "buildDocumentCatalog")
        .map { rootProject.tasks.named<GenerateWebAssets>(it) }
    val stagedAssets = tasks.register<StageWebAssets>("stage${variant.name.replaceFirstChar(Char::uppercaseChar)}WebAssets") {
        assetDirectories.from(assetProducers.map { producer -> producer.flatMap { it.outputDirectory } })
        dependsOn(assetProducers)
        outputDirectory.set(layout.buildDirectory.dir("generated/stagedWeb/${variant.name}"))
    }
    // AGP may select this Android-owned task's output, but must never mutate a shared producer.
    variant.sources.assets?.addGeneratedSourceDirectory(stagedAssets, StageWebAssets::getOutputDirectory)
    val launcherIcons = tasks.register<GenerateLauncherIcons>("generate${variant.name.replaceFirstChar(Char::uppercaseChar)}LauncherIcons") {
        val skinChannel = if (internalSkins) "internal" else "release"
        val output = layout.buildDirectory.dir("generated/launcherIcons/${variant.name}")
        resourcesDirectory.set(output.map { it.dir("res") })
        manifestFile.set(output.map { it.file("AndroidManifest.xml") })
        inputs.files(rootProject.files("dev/build/build-skins.mjs", "dev/build/build-android-launcher.mjs",
            "platform/android/resources/android/drawable/ic_launcher_foreground.xml",
            "platform/android/resources/android/drawable/pet_paper_logo.xml",
            "platform/android/resources/android/values/pet_paper_geometry.xml")).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.dir(rootProject.file("plugin/skin")).withPathSensitivity(PathSensitivity.RELATIVE)
        inputs.property("skinChannel", skinChannel)
        workingDir(rootDir)
        commandLine("node", "dev/build/build-android-launcher.mjs")
        argumentProviders.add(CommandLineArgumentProvider {
            listOf(resourcesDirectory.get().asFile.absolutePath, manifestFile.get().asFile.absolutePath, skinChannel)
        })
    }
    variant.sources.res?.addGeneratedSourceDirectory(launcherIcons, GenerateLauncherIcons::getResourcesDirectory)
    variant.sources.manifests.addGeneratedManifestFile(launcherIcons, GenerateLauncherIcons::getManifestFile)
}

dependencies {
    implementation(project(":logging:runtime-adapter"))
    implementation(project(":runtime:api"))
    implementation(project(":runtime:model"))
    implementation(project(":runtime:lifecycle"))
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:permissions"))
    implementation(project(":plugin:standard:cards:privacy"))
    implementation(project(":plugin:standard:cards:format"))
    implementation(project(":data"))
    androidTestImplementation(testFixtures(project(":data")))
    implementation(project(":logging"))
    implementation(project(":plugin:standard:chat"))
    implementation(project(":plugin:standard:cards"))
    implementation(project(":plugin:standard:tasks"))
    implementation(project(":plugin:standard:voice"))
    implementation(project(":plugin:standard:settings"))
    // The Android assembly root binds prompt data the way the desktop assembly does.
    implementation(project(":plugin:skill"))
    runtimeOnly(project(":plugin:model:deepseek"))
    runtimeOnly(project(":plugin:model:completions"))
    testImplementation(project(":plugin:harness:superagent:runtime"))
    testImplementation(project(":app:desktop-host"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.github.mwiede:jsch:2.28.8")
    // Android loads the Java 8 JSch classes; Ed25519 host signatures use its BC verifier.
    implementation("org.bouncycastle:bcprov-jdk15to18:1.87")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.apache.commons:commons-compress:1.27.1")
    // Phone-side card asset placeholders parse the authored CARD body without loading its bytes.
    implementation(files(rootProject.file("dev/build/vendor/markdown/jsoup-1.18.3.jar")))
    implementation(files("libs/sherpa-onnx-arm64.aar"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation("org.ow2.asm:asm-tree:9.6")
    testImplementation("org.json:json:20240303")
    testImplementation(testFixtures(project(":runtime:api")))
    testImplementation(testFixtures(project(":runtime:config")))
    testImplementation(testFixtures(project(":runtime:chat")))
    testImplementation(testFixtures(project(":runtime:model")))
    // Unit-test desktop subprocesses exercise the production sealed-control receiver.
    testImplementation(testFixtures(project(":dev:checks:integration:phone-control")))
    testImplementation(project(":plugin:harness:superagent:runtime"))
    testImplementation(project(":app:desktop-host"))
}

tasks.withType<Test>().configureEach {
    val updateEvidence = layout.buildDirectory.dir("reports/update-controller/$name")
    val updateReceipts = listOf("controller.json", "assets.json", "manual-feedback.json", "paired-source.json").map { filename ->
        updateEvidence.map { it.file(filename) }
    }
    environment("REDUCTION_UPDATE_EVIDENCE_DIR", updateEvidence.get().asFile.absolutePath)
    systemProperty("reduction.updateEvidenceTask", path)
    val pairedRelayEvidence = layout.buildDirectory.dir("reports/paired-relay/$name")
    environment("REDUCTION_PAIRED_RELAY_EVIDENCE_DIR", pairedRelayEvidence.get().asFile.absolutePath)
    systemProperty("reduction.pairedRelayEvidenceTask", path)
    outputs.file(pairedRelayEvidence.map { it.file("paired-relay.json") })
    val petVoiceCheck = rootProject.file("dev/checks/platform/android/pet-voice.mjs")
    val petOverlaySource = project.file("src/ui/overlay/PetOverlay.kt")
    inputs.files(petVoiceCheck, rootProject.file("docs/platform/android/pet-voice.md"), petOverlaySource)
    systemProperty("reduction.petVoiceCheck", petVoiceCheck.absolutePath)
    systemProperty("reduction.petOverlaySource", petOverlaySource.absolutePath)
    val sshEvidence = layout.buildDirectory.file("reports/ssh-transport/$name/observed.json")
    val connectionEvidence = layout.buildDirectory.file("reports/computer-connection/$name/observed.json")
    val workspaceEvidence = layout.buildDirectory.dir("reports/phone-workspaces/$name")
    val workspaceTraces = listOf("saved-ack","cleared-ack","receipt-unrecorded","receipt-busy","changed-ack-peer","paired-models")
        .map { workspaceEvidence.get().file("traces/$it.json").asFile }
    systemProperty("reduction.phoneWorkspaceEvidence", workspaceEvidence.get().dir("traces").asFile.absolutePath)
    val retryEvidence = providers.gradleProperty("phoneControlRetryEvidence").orNull?.let(::File)
        ?: layout.buildDirectory.file("reports/phone-control-retry/$name/observed.json").get().asFile
    systemProperty("reduction.sshTransportEvidence", sshEvidence.get().asFile.absolutePath)
    systemProperty("reduction.pcConnectionEvidence", connectionEvidence.get().asFile.absolutePath)
    systemProperty("reduction.pcConnectionSourceRoot", rootProject.projectDir.absolutePath)
    systemProperty("reduction.phoneControlRetryEvidence", retryEvidence.absolutePath)
    systemProperty("reduction.phoneControlRetryDoubleEffect",
        providers.gradleProperty("phoneControlRetryDoubleEffect").getOrElse("false"))
    inputs.files(rootProject.file("docs/platform/android/ssh-transport.md"),
        rootProject.file("dev/checks/platform/android/ssh-transport.mjs"),
        rootProject.file("dev/checks/support/model/documented-machine.mjs"),
        rootProject.file("dev/checks/support/model/model.mjs"))
    inputs.files(rootProject.file("docs/platform/android/computer-connection.md"),
        rootProject.file("dev/checks/platform/android/computer-connection-contract.mjs"))
    inputs.files(rootProject.file("docs/platform/android/phone-control-retry.md"),
        rootProject.file("dev/checks/integration/phone-control-retry.mjs"))
    inputs.files(rootProject.file("docs/platform/android/assistant-workspaces.md"),
        rootProject.file("dev/checks/platform/android/phone-workspaces.mjs"),
        rootProject.file("dev/checks/platform/android/phone-task-authority.mjs"))
    outputs.dir(workspaceEvidence.get().dir("traces/task-control"))
    inputs.files(rootProject.file("docs/platform/android/update.md"),
        rootProject.file("dev/checks/platform/android/android-update-state.test.mjs"),
        rootProject.file("dev/checks/platform/android/android-update-feedback.mjs"))
    outputs.files(updateReceipts)
    outputs.file(sshEvidence)
    outputs.file(connectionEvidence)
    outputs.file(retryEvidence)
    outputs.files(workspaceTraces)
    doFirst {
        for (file in workspaceTraces) {
            check(!file.exists() || file.isFile && file.delete()) { "Cannot replace workspace receipt: $file" }
        }
        for (receipt in updateReceipts) {
            val file = receipt.get().asFile
            check(!file.exists() || file.isFile && file.delete()) { "Cannot replace test receipt: $file" }
        }
        val pairedRelayReceipt = pairedRelayEvidence.get().file("paired-relay.json").asFile
        check(!pairedRelayReceipt.exists() || pairedRelayReceipt.isFile && pairedRelayReceipt.delete()) {
            "Cannot replace test receipt: $pairedRelayReceipt"
        }
        systemProperty("reduction.phoneControlRetryClasspath", classpath.asPath)
        systemProperty("reduction.fullTestClasspath", classpath.asPath)
        for (receipt in listOf(sshEvidence, connectionEvidence)) {
            val file = receipt.get().asFile
            check(!file.exists() || file.isFile && file.delete()) { "Cannot replace test receipt: $file" }
        }
        check(!retryEvidence.exists() || retryEvidence.isFile && retryEvidence.delete()) {
            "Cannot replace test receipt: $retryEvidence"
        }
    }
}

tasks.register<Exec>("verifyPairedRelay") {
    group = "verification"
    description = "Verify paired-relay, update, tunnel and switching edges from the isolated fixture receipt."
    dependsOn("testReleaseUnitTest")
    workingDir(rootProject.projectDir)
    commandLine("node", rootProject.file("dev/checks/platform/android/paired-relay.mjs"),
        layout.buildDirectory.file("reports/paired-relay/testReleaseUnitTest/paired-relay.json").get().asFile.absolutePath)
}

tasks.register("verifyConnectionContracts") {
    group = "verification"
    description = "Verify real SSH and computer-readiness observations against their documented state machines."
    dependsOn("testReleaseUnitTest")
    doLast {
        for ((script, directory) in listOf(
            "ssh-transport.mjs" to "ssh-transport",
            "computer-connection-contract.mjs" to "computer-connection"
        )) {
            project.exec {
                workingDir(rootProject.projectDir)
                commandLine("node", rootProject.file("dev/checks/platform/android/$script"),
                    "--trace", layout.buildDirectory.file("reports/$directory/testReleaseUnitTest/observed.json").get().asFile)
            }
        }
        project.exec {
            workingDir(rootProject.projectDir)
            commandLine("node", rootProject.file("dev/checks/integration/phone-control-retry.mjs"),
                "--trace", layout.buildDirectory.file("reports/phone-control-retry/testReleaseUnitTest/observed.json").get().asFile)
        }
        project.exec {
            workingDir(rootProject.projectDir)
            val evidence = layout.buildDirectory.dir("reports/phone-workspaces/testReleaseUnitTest").get().asFile
            commandLine("node", rootProject.file("dev/checks/platform/android/phone-workspaces.mjs"),
                evidence, File(evidence, "verified.json"), layout.buildDirectory.dir("test-results/testReleaseUnitTest").get().asFile)
        }
    }
}

tasks.register<Exec>("verifyUpdateContracts") {
    group = "verification"
    description = "Verify observed update, resource-publication and manual-feedback contracts for the release variant."
    dependsOn("testReleaseUnitTest", ":assembleWebAssets", ":plugin:standard:cards:format:prepareCardBrowserDependencies")
    workingDir(rootProject.projectDir)
    environment("REDUCTION_UPDATE_EVIDENCE_DIR",
        layout.buildDirectory.dir("reports/update-controller/testReleaseUnitTest").get().asFile.absolutePath)
    environment("REDUCTION_UPDATE_TEST_TASK", "${project.path}:testReleaseUnitTest")
    commandLine("node", "--test", rootProject.file("dev/checks/platform/android/android-update-state.test.mjs"))
}


val checkPairedHarnessDependencies by tasks.registering {
    group = "verification"
    for (variant in listOf("debug", "release")) {
        val runtime = configurations.named(variant + "RuntimeClasspath")
        val projects = runtime.map { configuration ->
            configuration.incoming.resolutionResult.allComponents.mapNotNull {
                (it.id as? org.gradle.api.artifacts.component.ProjectComponentIdentifier)?.projectPath
            }
        }
        inputs.property(variant + "Projects", projects)
        doLast {
            val bundled = projects.get().filter { it.startsWith(":plugin:harness:superagent:") }
            check(bundled.isEmpty()) { "Paired Android client bundles desktop SuperAgent modules: $bundled" }
        }
    }
}
tasks.register("verifyPhoneTraces") {
    group = "verification"
    description = "Verify documented phone state machines from real unit-test receipts."
    dependsOn("testReleaseUnitTest")
    doLast {
        project.exec {
            workingDir(rootProject.projectDir)
            commandLine("node", rootProject.file("dev/checks/platform/android/manual-input.mjs"))
        }
        project.exec {
            workingDir(rootProject.projectDir)
            commandLine("node", rootProject.file("dev/checks/platform/android/mika-actions.mjs"),
                layout.buildDirectory.file("test-results/testReleaseUnitTest/TEST-com.mindtravel.reduction.platform.android.mika.MikaActionsTest.xml").get().asFile.absolutePath)
        }
        project.exec {
            workingDir(rootProject.projectDir)
            commandLine("node", rootProject.file("dev/checks/platform/android/update-connection.mjs"))
        }
    }
}
tasks.named("check") { dependsOn(checkPairedHarnessDependencies, "verifyPhoneTraces") }
