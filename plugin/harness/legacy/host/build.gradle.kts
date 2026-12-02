plugins {
    kotlin("jvm")
    `java-library`
}
kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir(rootProject.file("tests/plugin/harness/legacy/host")) }
}
sourceSets.main { resources.srcDir("resources") }
sourceSets.test { resources.srcDir(rootProject.file("tests/plugin/harness/legacy/host/resources")) }
dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:tool"))
    implementation(project(":runtime:chat"))
    api(project(":runtime:loading"))
    api(project(":runtime:workspace"))
    api(project(":plugin:harness:legacy:core"))
    api(project(":plugin:harness:legacy:node"))
    implementation(project(":plugin:harness:shared"))
    implementation(files(rootProject.file("dev/build/vendor/markdown/jsoup-1.18.3.jar")))
    implementation(files(rootProject.file("dev/build/vendor/markdown/commonmark-0.24.0.jar")))
    implementation("org.json:json:20240303")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
}
tasks.jar { archiveBaseName.set("legacy-host") }
