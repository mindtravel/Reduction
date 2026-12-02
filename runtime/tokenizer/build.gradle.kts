plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.main { kotlin.srcDir("src") }
    sourceSets.test { kotlin.srcDir("test") }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    testImplementation("junit:junit:4.13.2")
}
