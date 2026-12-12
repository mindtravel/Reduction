plugins { id("java-library") }
sourceSets.main {
    resources.setSrcDirs(emptyList<String>())
    resources.srcDir(rootProject.tasks.named("assembleWebAssets"))
}
