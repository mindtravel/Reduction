package com.mindtravel.reduction.plugin.standard.cards.format

import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.lang.reflect.InvocationTargetException

class CardCapabilityRevisionTest {
    @Test fun changedCapabilitiesRejectAnOldReferenceBeforeItCanSelectAnotherComponent() {
        val resource = "com/mindtravel/reduction/plugin/standard/cards/format/component-capabilities.json"
        val parent = javaClass.classLoader
        val original = requireNotNull(parent.getResourceAsStream(resource)).use { it.readBytes() }
        val changed = JSONObject(original.toString(Charsets.UTF_8))
        changed.getJSONArray("components").put(JSONObject().put("id", "fixture-leading")
            .put("selector", "div[data-fixture-leading]").put("directory", true).put("privacy", true)
            .put("move", true).put("insert", true).put("copy", false).put("text", false))
        val oldRuntime = IsolatedRuntime(parent, resource, original)
        val newRuntime = IsolatedRuntime(parent, resource, changed.toString().toByteArray(Charsets.UTF_8))
        val source = "<!doctype html><html><body><div data-fixture-leading>prefix</div><p>target</p></body></html>"

        val oldBlocks = oldRuntime.apply(source).getJSONArray("blocks")
        val newBlocks = newRuntime.apply(source).getJSONArray("blocks")
        assertEquals(1, oldBlocks.length())
        assertEquals("p", oldBlocks.getJSONObject(0).getString("tag"))
        assertEquals(2, newBlocks.length())
        assertEquals("div", newBlocks.getJSONObject(0).getString("tag"))
        assertEquals("p", newBlocks.getJSONObject(1).getString("tag"))
        val oldRef = oldBlocks.getJSONObject(0).getString("ref")
        assertTrue(oldRef.endsWith(".1"))
        val stale = assertThrows(IllegalArgumentException::class.java) {
            newRuntime.apply(source, JSONObject().put("ref", oldRef).put("private", true))
        }
        assertTrue(stale.message.orEmpty().contains("stale_ref"))

        // The old runtime can still use its own reference; the new one must read its new directory.
        val oldSaved = oldRuntime.apply(source, JSONObject().put("ref", oldRef).put("private", true)).getString("source")
        val currentRef = newBlocks.getJSONObject(1).getString("ref")
        val newSaved = newRuntime.apply(source, JSONObject().put("ref", currentRef).put("private", true)).getString("source")
        assertEquals(oldSaved, newSaved)
        val doc = Jsoup.parse(newSaved)
        assertEquals("target", doc.selectFirst("card-private > p")!!.text())
        assertNull(doc.selectFirst("div")!!.closest("card-private"))
        assertEquals(source.replace("<p>target</p>", "<card-private><p>target</p></card-private>"), newSaved)
        assertEquals("prefix", doc.selectFirst("div")!!.text())
        assertEquals(oldRef, oldRuntime.apply(source).getJSONArray("blocks").getJSONObject(0).getString("ref"))
    }

    /** Each loader gets real independent CARD singletons and a different resource, sharing only dependencies. */
    private class IsolatedRuntime(parent: ClassLoader, private val resource: String, private val declaration: ByteArray) : ClassLoader(parent) {
        override fun getResourceAsStream(name: String): InputStream? =
            if (name == resource) ByteArrayInputStream(declaration) else super.getResourceAsStream(name)

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (!name.startsWith("com.mindtravel.reduction.plugin.standard.cards.format.")) return super.loadClass(name, resolve)
            synchronized(getClassLoadingLock(name)) {
                val type = findLoadedClass(name) ?: run {
                    val bytes = parent.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
                        ?: throw ClassNotFoundException(name)
                    defineClass(name, bytes, 0, bytes.size)
                }
                if (resolve) resolveClass(type)
                return type
            }
        }

        fun apply(source: String, change: JSONObject? = null): JSONObject {
            val type = loadClass("com.mindtravel.reduction.plugin.standard.cards.format.CardComponents")
            val instance = type.getField("INSTANCE").get(null)
            return try {
                type.getMethod("apply", JSONObject::class.java).invoke(instance,
                    JSONObject().put("source", source).put("change", change)) as JSONObject
            } catch (failure: InvocationTargetException) { throw failure.targetException }
        }
    }
}
