package com.mindtravel.reduction.platform.android.ui.launcher

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.mindtravel.reduction.R
import com.mindtravel.reduction.logging.diagnostics.Logs

/** Updates the one launcher entry using aliases generated from this APK's skin catalogue. */
internal class LauncherSkinIcon(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val aliases by lazy {
        app.resources.getStringArray(R.array.launcher_skin_ids).associateWith { skin ->
            ComponentName(app.packageName, "com.mindtravel.reduction.platform.android.ui.launcher.Skin_${skin.replace('-', '_')}")
        }
    }

    fun apply(skin: String) {
        main.post {
            try {
                activate(aliases[skin] ?: aliases.values.first())
            } catch (error: RuntimeException) {
                Logs.add("Launcher skin: " + error.javaClass.simpleName)
            }
        }
    }

    private fun activate(selected: ComponentName) {
        val manager = app.packageManager
        val default = aliases.values.first()
        val changes = aliases.values.mapNotNull { alias ->
            val shouldBeEnabled = alias == selected
            val enabledByDefault = alias == default
            val state = when {
                shouldBeEnabled == enabledByDefault -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                shouldBeEnabled -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (manager.getComponentEnabledSetting(alias) == state) null else alias to state
        }
        if (changes.isEmpty()) return

        val flags = PackageManager.DONT_KILL_APP
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.setComponentEnabledSettings(changes.map { (alias, state) ->
                PackageManager.ComponentEnabledSetting(alias, state, flags)
            })
        } else {
            // Older Android has no atomic API. Make the new entry available before hiding the previous one.
            changes.sortedBy { (alias) -> alias != selected }.forEach { (alias, state) ->
                manager.setComponentEnabledSetting(alias, state, flags)
            }
        }
    }
}
