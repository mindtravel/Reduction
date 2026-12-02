package com.mindtravel.reduction.runtime.loading.settings

import org.json.JSONObject

/** Portable package declarations and user choices; installation approval remains with the loader. */
interface CapabilityPackagePreferences {
    fun selection(group: String): String?
    fun select(group: String, id: String?)
    fun rememberPackage(manifest: JSONObject)
    fun sharedPackages(): List<JSONObject>
    fun forgetPackage(id: String)
    fun configurationEvidence(request: JSONObject): JSONObject
}
