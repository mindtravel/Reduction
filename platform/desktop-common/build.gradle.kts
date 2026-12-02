plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

sourceSets.main {
    kotlin.setSrcDirs(listOf("src"))
    resources.setSrcDirs(listOf("resources"))
}

sourceSets.test { kotlin.setSrcDirs(listOf("test")) }

dependencies {
    api(project(":runtime:platform"))
    implementation(project(":runtime:api"))
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(17)
}

tasks.processResources {
    filePermissions { unix("rw-r--r--") }
}

tasks.jar { archiveBaseName.set("desktop-common") }
