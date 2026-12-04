plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
    application
}

application {
    mainClass.set("com.mindtravel.reduction.platform.relaysupervisor.RelayMainKt")
}

sourceSets.main {
    kotlin.setSrcDirs(listOf("src"))
}

sourceSets.test { kotlin.setSrcDirs(listOf("test")) }

dependencies {
    implementation(project(":runtime:api"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(17)
}

tasks.jar { archiveBaseName.set("relay-supervisor") }
