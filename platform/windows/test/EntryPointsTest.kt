package com.mindtravel.reduction.platform.windows

import java.io.File
import java.util.zip.ZipFile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryPointsTest {
    @Test fun distributionEntryPointsNameClassesInsideTheirJars() {
        val configured = System.getProperty("reduction.distribution")
            ?: throw AssertionError("reduction.distribution is not configured")
        val root = File(configured)
        val entryPoints = JSONObject(File(root, "entry-points.json").readText())
        assertEquals(1, entryPoints.getInt("schema"))
        for (name in listOf("desktop", "relaySupervisor")) {
            val row = entryPoints.getJSONObject(name)
            val mainClass = row.getString("mainClass")
            val library = File(root, row.getString("lib"))
            val jar = File(library, row.getString("jar"))
            assertTrue("$name jar exists: $jar", jar.isFile)
            ZipFile(jar).use { archive ->
                val entry = mainClass.replace('.', '/') + ".class"
                assertTrue("$mainClass is in ${jar.name}", archive.getEntry(entry) != null)
            }
        }
    }

    /** The packaged desktop finds the beta harness through ServiceLoader, not through a host name. */
    @Test fun distributionCarriesBothHarnessPluginsInOneServiceFile() {
        val configured = System.getProperty("reduction.distribution")
            ?: throw AssertionError("reduction.distribution is not configured")
        val lib = File(File(configured), "lib")
        val service = "META-INF/services/com.mindtravel.reduction.runtime.loading.plugin.Plugin"
        val declarations = lib.listFiles { file -> file.extension == "jar" }.orEmpty().mapNotNull { jar ->
            ZipFile(jar).use { archive ->
                val entry = archive.getEntry(service) ?: return@use null
                val text = archive.getInputStream(entry).bufferedReader().readText()
                if (text.isBlank()) null else jar to text
            }
        }
        assertTrue("the packaged desktop carries a harness service file", declarations.isNotEmpty())
        val text = declarations.joinToString("\n") { it.second }
        val beta = "com.mindtravel.reduction.app.desktopsuperagent.host.SuperAgentBetaHarnessPlugin"
        val old = "com.mindtravel.reduction.app.desktopsuperagent.host.SuperAgentHarnessPlugin"
        assertTrue("beta harness is declared in $service", beta in text)
        assertTrue("old harness stays selectable in $service", old in text)
        val jar = declarations.first { beta in it.second }.first
        ZipFile(jar).use { archive ->
            assertTrue("$beta is in ${jar.name}", archive.getEntry(beta.replace('.', '/') + ".class") != null)
        }
    }
}
