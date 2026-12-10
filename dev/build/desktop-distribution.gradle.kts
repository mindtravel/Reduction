import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmVersion
import org.gradle.api.distribution.DistributionContainer
import org.gradle.api.plugins.JavaApplication
import org.gradle.jvm.application.tasks.CreateStartScripts

// Resolve the host, the selected platform and their transitive libraries in one Gradle graph.
val payload = rootProject.configurations.create("${project.name}DesktopDistributionClasspath") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
    }
}
for (entry in listOf(":app:desktop-host", project.path)) {
    rootProject.dependencies.add(payload.name, rootProject.dependencies.project(mapOf("path" to entry)))
}
// The selected task harness plugin is discovered through ServiceLoader at run time. The host
// itself does not name it, so the distribution carries the implementation on its runtime path.
rootProject.dependencies.add(payload.name,
    rootProject.dependencies.project(mapOf("path" to ":app:desktop-superagent-host")))

// The desktop host owns its main class; the launcher scripts read it from the same model.
val entryPoint = providers.provider {
    rootProject.project(":app:desktop-host").extensions
        .getByType(JavaApplication::class.java).mainClass.get().toString()
}
val launcherOptions = listOf("-Djava.net.preferIPv4Stack=true")
val startScripts = tasks.register<CreateStartScripts>("startScripts") {
    applicationName = "reduction"
    mainClass.set(entryPoint)
    defaultJvmOpts = launcherOptions
    outputDir = layout.buildDirectory.dir("scripts").get().asFile
    classpath = payload
}
extensions.configure<DistributionContainer> {
    named("main") {
        distributionBaseName.set("reduction")
        contents {
            duplicatesStrategy = DuplicatesStrategy.FAIL
            into("lib") { from(payload) }
            into("bin") {
                from(startScripts)
                filePermissions { unix("rwxr-xr-x") }
            }
        }
    }
}
tasks.register<JavaExec>("run") {
    group = "application"
    mainClass.set(entryPoint)
    classpath = payload
    jvmArgs(launcherOptions)
}
