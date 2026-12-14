plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
    `java-test-fixtures`
}

sourceSets.main {
    kotlin.setSrcDirs(listOf("src"))
    resources.setSrcDirs(listOf("resources"))
}

sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
sourceSets.testFixtures { kotlin.setSrcDirs(listOf("testFixtures")) }

dependencies {
    api(project(":runtime:platform"))
    api(project(":runtime:api"))
    api(project(":runtime:chat"))
    api(project(":runtime:config"))
    api(project(":runtime:loading"))
    api(project(":runtime:model"))
    api(project(":runtime:permissions"))
    api(project(":data"))
    api(project(":logging:diagnostics"))
    api(project(":logging:audit"))
    api(project(":plugin:standard:cards"))
    api(project(":plugin:standard:cards:privacy"))
    api(project(":plugin:standard:cards:tools"))
    api(project(":plugin:standard:chat"))
    api(project(":plugin:standard:settings"))
    api(project(":plugin:tool:support"))
    implementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation(testFixtures(project(":runtime:chat")))
}

kotlin {
    jvmToolchain(17)
    compilerOptions.moduleName.set("desktop-host-common")
}

tasks.processResources {
    filePermissions { unix("rw-r--r--") }
}

tasks.jar { archiveBaseName.set("desktop-host-common") }
