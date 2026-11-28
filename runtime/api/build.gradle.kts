plugins {
    kotlin("jvm")
    `java-library`
}

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }

dependencies {
    api(project(":logging:diagnostics"))

    compileOnly("org.json:json:20240303")
}

// Fixed tests remain colocated with the production module after the source-root move.
kotlin { sourceSets.named("test") { kotlin.setSrcDirs(listOf("test")) } }
sourceSets.test { resources.srcDir("test/resources") }
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
