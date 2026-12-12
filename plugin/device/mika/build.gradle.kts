plugins { kotlin("jvm") }

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
base { archivesName.set("mika") }

dependencies {
    api(project(":runtime:loading"))
    implementation(project(":runtime:api"))
    compileOnly("org.json:json:20240303")
}
