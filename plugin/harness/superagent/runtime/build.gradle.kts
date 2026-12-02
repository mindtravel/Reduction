plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir(rootProject.file("tests/plugin/harness/superagent/runtime/test")) }
}
sourceSets.main { resources.srcDir("resources") }
sourceSets.test { resources.srcDir(rootProject.file("tests/plugin/harness/superagent/runtime/resources")) }

dependencies {
    api(project(":plugin:harness:superagent:core"))
    api(project(":runtime:api"))
    api(project(":runtime:lifecycle"))
    implementation("com.ibm.icu:icu4j:78.3")
    testImplementation(testFixtures(project(":plugin:harness:superagent:core")))
    testImplementation("junit:junit:4.13.2")
}

tasks.jar { archiveBaseName.set("superagent-runtime") }

tasks.check { dependsOn(":dev:checks:integration:superagent-runtime:check") }
