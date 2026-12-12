package com.mindtravel.reduction.platform.android.ui.bridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.mindtravel.reduction.platform.android.web.AppAssets
import com.mindtravel.reduction.plugin.standard.settings.account.AccountDeviceClient
import com.mindtravel.reduction.plugin.standard.settings.account.EncryptedAccountSession
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Installed only on the application WebView, and only its own top-level page may send commands. */
internal object AccountWebMessages {
    private const val ORIGIN = AppAssets.ORIGIN
    private const val PAGE = AppAssets.INDEX_PAGE
    private const val KEY_ALIAS = "reduction-account-session-v1"
    private var account: AccountDeviceClient? = null

    fun install(activity: Activity, web: WebView, scope: CoroutineScope, onSessionChanged: () -> Unit) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val client = client(activity.applicationContext)
        WebViewCompat.addWebMessageListener(web, "ReductionAccountNative", setOf(ORIGIN)) { view, message, origin, mainFrame, reply ->
            if (!mainFrame || origin.toString() != ORIGIN || !isAppPage(view)) return@addWebMessageListener
            val raw = message.data ?: return@addWebMessageListener
            if (raw.length > 512) return@addWebMessageListener
            val request = runCatching { JSONObject(raw) }.getOrNull() ?: return@addWebMessageListener
            val id = request.optString("id")
            if (!id.matches(Regex("[a-f0-9-]{36}")) || request.keys().asSequence().toSet() != setOf("id", "action")) {
                return@addWebMessageListener
            }
            scope.launch {
                val action = request.optString("action")
                val result = withContext(Dispatchers.IO) { client.perform(action) }
                if (!isAppPage(view)) return@launch
                val url = result.browserUrl
                val state = if (url != null && !runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.toASCIIString())))
                }.isSuccess) client.browserUnavailable().presentation else result.presentation
                val selected = activity.getSharedPreferences(
                    com.mindtravel.reduction.platform.android.sync.AccountComputerGateway.PREFERENCES, Context.MODE_PRIVATE)
                    .contains(com.mindtravel.reduction.platform.android.sync.AccountComputerGateway.OWNER)
                state.put("computerSelected", selected)
                val status = state.optString("status")
                if (action == "logout" || (action == "poll" && status == "signed-in") ||
                    (action == "status" && selected && status == "signed-out")) {
                    onSessionChanged()
                }
                reply.postMessage(JSONObject().put("id", id).put("account", state).toString())
            }
        }
    }

    private fun isAppPage(view: WebView): Boolean = view.url?.substringBefore('#')?.substringBefore('?') == PAGE

    @Synchronized
    fun client(context: Context): AccountDeviceClient {
        account?.let { return it }
        val file = File(context.noBackupFilesDir, "account-session.v1").toPath()
        return AccountDeviceClient("android", EncryptedAccountSession(file, ::cipher)).also { account = it }
    }

    private fun cipher(create: Boolean): SettingsCipher {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keys.containsAlias(KEY_ALIAS) && create) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                generateKey()
            }
        }
        val key = keys.getKey(KEY_ALIAS, null) as? SecretKey ?: error("Account key unavailable")
        return SettingsCipher(key)
    }
}
