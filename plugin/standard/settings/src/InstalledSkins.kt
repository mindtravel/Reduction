package com.mindtravel.reduction.settings.storage

import org.json.JSONObject
import java.io.InputStream

/** Resolves the native appearance from the same channel catalogue as the WebView. */
class InstalledSkins private constructor(private val fallback: String, private val available: Map<String, PetAppearance>) {
    data class PetAppearance(
        val surface: Int,
        val ink: Int,
        val border: Int,
        val paper: Boolean,
        val illustration: String?
    )

    fun resolve(selected: String?): String = selected?.takeIf { it in available } ?: fallback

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
            return InstalledSkins(fallback, appearances)
        }

        private fun JSONObject.color(key: String): Int = getString(key).substring(1).toInt(16) or 0xff000000.toInt()
    }
}
