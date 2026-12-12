package com.mindtravel.reduction.plugin.standard.settings

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The host owns the wrapping key for local metadata and shared model records at rest. */
class SettingsCipher(private val key: SecretKey) : com.mindtravel.reduction.data.storage.library.PersonalModelSettingsCipher {
    private val context = "reduction-device-settings-v1".toByteArray(Charsets.UTF_8)

    override fun seal(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(context)
        check(cipher.iv.size == 12)
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8)))
    }

    override fun open(value: String): String {
        val bytes = Base64.getDecoder().decode(value)
        require(bytes.size >= 28) { "本机设置密文不完整" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(context)
        return cipher.doFinal(bytes.copyOfRange(12, bytes.size)).toString(Charsets.UTF_8)
    }
}
