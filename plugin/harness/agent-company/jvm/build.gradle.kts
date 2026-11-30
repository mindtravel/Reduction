plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}
sourceSets.main { resources.srcDir("resources") }
sourceSets.test { resources.srcDir("test/resources") }

dependencies {
    api(project(":plugin:standard:settings"))
    api(project(":runtime:assembly"))
    api(project(":runtime:loading"))
    api(project(":plugin:harness:agent-company"))
    api(project(":plugin:standard:cards"))
    api(project(":plugin:standard:tasks"))
    implementation(project(":runtime:privacy"))
    implementation(project(":plugin:model:adapters"))
    implementation(project(":plugin:tool:calculator"))
    implementation(project(":plugin:tool:search"))
    implementation(project(":plugin:tool:article"))
    implementation("org.json:json:20240303")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("com.google.code.gson:gson:2.10.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testRuntimeOnly(project(":platform:windows"))
}

tasks.jar { archiveBaseName.set("agent-company-jvm") }
