package com.mindtravel.reduction.runtime.api.pc

/** Direct paired updates. These paths are never exposed as account relay actions. */
object PhoneUpdateRoutes {
    const val MANIFEST = "/update/manifest"
    const val FILE = "/update/file"
    val paths = setOf(MANIFEST, FILE)
}
