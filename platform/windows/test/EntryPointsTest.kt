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
}
