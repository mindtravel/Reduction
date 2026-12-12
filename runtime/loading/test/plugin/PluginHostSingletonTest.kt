package com.mindtravel.reduction.runtime.loading.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginHostSingletonTest {
    @Test fun repeatedSharedRetrievalConstructsEachPluginOnce() {
        val before = CountingPlugin.constructions
        val first = PluginHost.shared()
        val second = PluginHost.shared()
        val third = PluginHost.shared()

        assertSame(first, second)
        assertSame(first, third)
        assertTrue(first.all.any { it is CountingPlugin })
        assertEquals(before + 1, CountingPlugin.constructions)
    }
}
