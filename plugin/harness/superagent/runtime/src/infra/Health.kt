/* Port of pinned SuperAgent infra/health.ts and the Source Health value. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.infra

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

data class Health(val state: String, val detail: String, val at: String? = null,
                  val code: String? = null, val values: Map<String, String>? = null)
interface HealthEntry {
    fun get(): Health?
    fun set(health: Health)
    fun release()
}

/** A live read-only registry with one writer per name, as in the upstream board. */
class HealthBoard {
    private val entries = ConcurrentHashMap<String, Health>()
    private val claims = mutableSetOf<String>()
    private val monitor = Any()
    val all: Map<String, Health> = Collections.unmodifiableMap(entries)
    fun claim(name: String, initial: Health? = null): HealthEntry = synchronized(monitor) {
        check(claims.add(name)) { "The health entry $name is reported by another part" }
        if (initial != null) entries[name] = initial
        var held = true
        object : HealthEntry {
            override fun get() = entries[name]
            override fun set(health: Health) { synchronized(monitor) { if (held) entries[name] = health } }
            override fun release() {
                synchronized(monitor) {
                    if (held) { held = false; claims.remove(name); entries.remove(name) }
                }
            }
        }
    }
}
