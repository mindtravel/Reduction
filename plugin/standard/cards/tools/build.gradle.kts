plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir(rootProject.file("tests/plugin/standard/cards/tools")) }
}

dependencies {
    api(project(":runtime:platform"))
    api(project(":runtime:api"))
    api(project(":runtime:tool"))
    api(project(":plugin:standard:cards"))
    implementation(project(":plugin:skill"))
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:workspace"))
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}
tasks.jar { archiveBaseName.set("card-tools") }
