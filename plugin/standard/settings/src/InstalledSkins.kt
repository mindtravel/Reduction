package com.mindtravel.reduction.plugin.standard.settings

import org.json.JSONObject
import java.io.InputStream

/** Resolves the native appearance from the same channel catalogue as the WebView. */
class InstalledSkins private constructor(private val fallback: String, private val available: Map<String, PetAppearance>,
                                         private val renamed: Map<String, String>) {
    data class PetAppearance(
        val surface: Int,
        val ink: Int,
        val border: Int,
        val paper: Boolean,
        val illustration: String?
    )

    fun resolve(selected: String?): String = selected?.let { renamed[it] ?: it }?.takeIf { it in available } ?: fallback

    fun petAppearance(selected: String?): PetAppearance = available.getValue(resolve(selected))

    companion object {
        fun read(input: InputStream): InstalledSkins {
            val catalog = JSONObject(input.bufferedReader().readText())
            val skins = catalog.getJSONArray("skins")
            val appearances = (0 until skins.length()).associate { index ->
                val skin = skins.getJSONObject(index)
                val pet = skin.getJSONObject("pet")
                skin.getString("id") to PetAppearance(
                    surface = pet.color("surface"),
                    ink = pet.color("ink"),
                    border = pet.color("border"),
                    paper = pet.optString("shape") == "paper",
                    illustration = pet.optString("illustration").ifEmpty { null }
                )
            }
            val fallback = catalog.getString("fallback")
            require(fallback in appearances) { "Fallback skin is missing" }
            val renamed = catalog.optJSONObject("renamed")?.let { names -> names.keys().asSequence().associateWith(names::getString) }.orEmpty()
            return InstalledSkins(fallback, appearances, renamed)
        }

        private fun JSONObject.color(key: String): Int = getString(key).substring(1).toInt(16) or 0xff000000.toInt()
    }
}
