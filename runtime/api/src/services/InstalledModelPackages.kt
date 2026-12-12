package com.mindtravel.reduction.runtime.api.services

/** Read-only model-provider projection supplied by the host's installed package catalog. */
interface InstalledModelPackages {
    data class Model(val id: String, val adapter: String, val enabled: Boolean, val epoch: String)
    fun installedModels(): List<Model>
    fun currentModel(model: Model): Boolean
    companion object { val idPattern = Regex("ext-[a-z][a-z0-9-]{0,40}") }
}
