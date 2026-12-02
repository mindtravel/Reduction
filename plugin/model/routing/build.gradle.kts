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
    implementation(project(":logging:runtime-adapter"))
    api(project(":runtime:api"))
    api(project(":runtime:chat"))
    api(project(":plugin:model:adapters"))
    api(project(":runtime:config"))
    implementation(project(":runtime:lifecycle"))
    implementation(project(":runtime:loading"))
    implementation(project(":logging:diagnostics"))
    implementation(project(":plugin:standard:voice"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}
