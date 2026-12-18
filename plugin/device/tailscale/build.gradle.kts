plugins { kotlin("jvm") }

kotlin {
    jvmToolchain(17)
    sourceSets.named("main") { kotlin.setSrcDirs(listOf("src")) }
}
sourceSets.main { resources.setSrcDirs(listOf("resources")) }
sourceSets.test { kotlin.setSrcDirs(listOf("test")) }
base { archivesName.set("tailscale") }

dependencies {
    api(project(":runtime:loading"))
    implementation(project(":runtime:api"))
    compileOnly(rootProject.extra["androidJsonApi"]!!) // the phone's org.json API: see androidJsonApi in the root build
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
