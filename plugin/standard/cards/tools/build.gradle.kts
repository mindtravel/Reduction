plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir("test") }
}
sourceSets.test { resources.srcDir("test/resources") }

dependencies {
    api(project(":runtime:platform"))
    api(project(":runtime:api"))
    api(project(":runtime:tool"))
    api(project(":plugin:standard:cards"))
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation(project(":runtime:loading"))
    implementation(project(":runtime:workspace"))
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation(testFixtures(project(":runtime:loading")))
    testImplementation("junit:junit:4.13.2")
}
tasks.jar { archiveBaseName.set("card-tools") }
