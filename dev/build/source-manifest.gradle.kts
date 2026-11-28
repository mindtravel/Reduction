import java.security.DigestInputStream
import java.security.MessageDigest

// Production inputs shared by both packaged hosts. Layout changes must not hide sources or page fragments.
val traceSources = rootProject.fileTree(".") {
    include(
        "platform/android/src/**", "platform/android/resources/**", "platform/android/libs/*.aar",
        "platform/android/*.gradle.kts", "platform/android/*.xml",
        "platform/windows/src/**", "platform/windows/resources/**", "platform/windows/native/**",
        "platform/windows/card/**", "platform/windows/public-sync/**", "platform/windows/*.gradle.kts",
        "platform/windows/*.ps1", "platform/windows/*.sh", "platform/windows/*.cmd",
        "platform/windows/*.cs", "platform/windows/*.py", "platform/windows/*.ico",
        "platform/windows/*.lock", "platform/windows/*.json",
        "runtime/**/src/**", "runtime/**/resources/**", "runtime/**/*.gradle.kts",
        "data/*/src/**", "data/*/resources/**", "data/resources/**", "data/**/*.gradle.kts",
        "logging/**/src/**", "logging/**/resources/**", "logging/**/*.gradle.kts",
        "plugin/**/src/**", "plugin/**/resources/**", "plugin/**/ui/**", "plugin/**/contracts/**",
        "plugin/**/libs/*.jar", "plugin/**/libs/*.aar", "plugin/**/*.gradle.kts",
        "plugin/skill/**", "plugin/skin/**",
        "plugin/standard/cards/format/*.mjs", "plugin/standard/cards/format/*.md",
        "dev/build/**", "dev/release/config/**",
        "dev/release/build-windows-package.ps1", "dev/release/build-windows-shell.ps1", "dev/release/bundle_windows_cards.py",
        "dev/release/source_layout.py",
        "buildSrc/src/**", "buildSrc/*.gradle.kts",
        "build.gradle.kts", "settings.gradle.kts", "version.properties", "gradle.properties",
        "gradle/wrapper/**", "scripts/*.sh"
    )
    exclude(
        "**/node_modules/**", "**/.gradle/**", "**/__pycache__/**",
        "platform/**/build/**", "runtime/**/build/**", "data/**/build/**", "logging/**/build/**",
        "plugin/**/build/**", "dev/build/**/build/**",
        "**/test/**", "**/tests/**", "**/instrumentation/**", "platform/android/src/androidTest/**",
        "**/*.test.*", "**/*.type-test.*",
        "**/*.log", "**/*.pyc", "**/*.header", "**/*.sqlite3", "**/*.db"
    )
}
val traceResources = rootProject.layout.buildDirectory.dir("generated/traceResources")
tasks.register("writeTraceVersion") {
    inputs.files(traceSources).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(traceResources)
    doLast {
        val digest = MessageDigest.getInstance("SHA-256")
        val manifest = traceSources.files.sortedBy { it.relativeTo(rootDir).invariantSeparatorsPath }
            .joinToString("\n") { file ->
                file.inputStream().buffered().use { input ->
                    DigestInputStream(input, digest).use { stream ->
                        val buffer = ByteArray(8192)
                        while (stream.read(buffer) != -1) { }
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                "$hash  ${file.relativeTo(rootDir).invariantSeparatorsPath}"
            }
        val directory = traceResources.get().asFile.apply { mkdirs() }
        directory.resolve("reduction-source-manifest.txt").writeText(manifest)
        directory.resolve("reduction-source-version.txt").writeText(
            digest.digest(manifest.toByteArray()).joinToString("") { "%02x".format(it) }
        )
    }
}

