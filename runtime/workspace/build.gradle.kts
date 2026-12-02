plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("workspace-files")
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir("test") }
}

dependencies {
    api(project(":runtime:permissions"))
    api(project(":runtime:api"))
    implementation(project(":runtime:loading"))
    implementation("org.json:json:20240303")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    testImplementation("junit:junit:4.13.2")
}
tasks.jar { archiveBaseName.set("workspace-files") }
