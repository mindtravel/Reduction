plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.setSrcDirs(listOf("src")) }
    sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
}

dependencies {
    api(project(":runtime:api"))
    api(project(":runtime:lifecycle"))
    api(project(":runtime:loading"))
    api(project(":runtime:permissions"))
    api(project(":runtime:workspace"))
    api(project(":runtime:platform"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}
