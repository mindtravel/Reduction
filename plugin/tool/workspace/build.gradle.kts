plugins {
    kotlin("jvm")
    id("java-library")
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("workspace-tools")
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}

sourceSets.main { resources.srcDir("resources") }
sourceSets.test { resources.setSrcDirs(listOf("test/resources")) }

dependencies {
    api(project(":runtime:platform"))
    api(project(":runtime:api"))
    api(project(":runtime:tool"))
    api(project(":runtime:loading"))
    api(project(":runtime:permissions"))
    api(project(":runtime:workspace"))
    implementation(project(":runtime:model"))
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    testRuntimeOnly("org.xerial:sqlite-jdbc:3.46.1.3")
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

tasks.jar { archiveBaseName.set("workspace-tools") }
