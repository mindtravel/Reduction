plugins {
    `java-library`
    `java-test-fixtures`
}
java { toolchain.languageVersion.set(JavaLanguageVersion.of(17)) }
sourceSets.named("testFixtures") { java.setSrcDirs(listOf("testFixtures")) }

dependencies {
    testFixturesApi(project(":runtime:api"))
    testFixturesApi(project(":plugin:standard:settings"))
    testFixturesApi("org.json:json:20240303")
    testFixturesImplementation(project(":app:desktop-host"))
    testFixturesImplementation(project(":logging:diagnostics"))
    testFixturesImplementation(project(":runtime:loading"))
    testFixturesImplementation(project(":runtime:chat"))
    testFixturesImplementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")
}
