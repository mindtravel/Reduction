package com.mindtravel.reduction.platform.android.ui.activity

import android.annotation.SuppressLint
import com.mindtravel.reduction.platform.android.app.startupPhase
import android.Manifest
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import com.mindtravel.reduction.BuildConfig
import com.mindtravel.reduction.R
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.host.PermissionHost
import com.mindtravel.reduction.runtime.api.host.ToolApprovalHost
import com.mindtravel.reduction.runtime.api.host.UpdateHost
import com.mindtravel.reduction.platform.android.update.UpdateInstaller
import com.mindtravel.reduction.platform.android.web.AppAssets
import com.mindtravel.reduction.platform.android.web.HotAssetPathHandler
import com.mindtravel.reduction.platform.android.web.cardMediaResponse
import com.mindtravel.reduction.platform.android.ui.di.AppGraph
import com.mindtravel.reduction.platform.android.settings.data.SettingsRepository
import com.mindtravel.reduction.platform.android.ui.bridge.AndroidBridge
import com.mindtravel.reduction.platform.android.ui.bridge.PairingScanWebMessages
import com.mindtravel.reduction.platform.android.voice.wake.WakeWordBus
import com.mindtravel.reduction.platform.android.voice.AssistantEntry
import com.mindtravel.reduction.platform.android.voice.wake.WakeWordService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import kotlin.coroutines.resume
import java.util.concurrent.atomic.AtomicBoolean

/** The wake word opens the conversation itself, not the launcher's settings-only entry. */
const val EXTRA_OPEN_FULL_APP = "com.mindtravel.reduction.OPEN_FULL_APP"

class MainActivity : AppCompatActivity(), PermissionHost, UpdateHost, ToolApprovalHost {

    private lateinit var webView: WebView
    private lateinit var graph: AppGraph
    private lateinit var bridge: AndroidBridge
    private lateinit var settingsRepository: SettingsRepository
    private var launcherEntry = false
    private var petPromptShown = false
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val micCallbacks = mutableListOf<(Boolean) -> Unit>()
    private var micPermissionPending = false
    private var bluetoothCallback: ((Boolean) -> Unit)? = null

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val callbacks = micCallbacks.toList()
            micCallbacks.clear()
            micPermissionPending = false
            callbacks.forEach { it(granted) }
        }

    private val updateInstaller =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (::graph.isInitialized) graph.onUpdateInstallerReturned()
        }

    private var filePicked: ValueCallback<Array<Uri>>? = null

    private fun finishFilePick(uri: Uri?) {
        filePicked?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        filePicked = null
    }

    /** Where a photograph taken for the conversation is put before the page reads it. */
    private val shot: java.io.File get() = java.io.File(cacheDir, "shots/shot.jpg")

    /** A picture for the conversation: taken now, or picked from what the phone holds. */
    private val picturePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val picked = result.data?.data
        val uri = when {
            result.resultCode != RESULT_OK -> null
            picked != null -> picked
            shot.length() > 0 -> androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", shot)
            else -> null
        }
        finishFilePick(uri)
    }

    private fun cameraPictureIntent(): Intent {
        shot.parentFile?.mkdirs()
        shot.delete()
        val target = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", shot)
        return Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, target)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = android.content.ClipData.newRawUri("", target) }
    }

    private val photoPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && filePicked != null) {
            runCatching { picturePicker.launch(cameraPictureIntent()) }.onFailure { finishFilePick(null) }
        } else finishFilePick(null)
    }

    private fun askForPicture(): Boolean = runCatching {
        // CAMERA is declared for the built-in scanner. Android also requires it for ACTION_IMAGE_CAPTURE
        // when the caller declares it, so ask only after the user explicitly selects taking a photo.
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            filePicker.launch("image/*")
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            val gallery = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
            picturePicker.launch(
                Intent.createChooser(gallery, "图片")
                    .putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cameraPictureIntent()))
            )
        } else {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setItems(arrayOf(getString(R.string.picture_take_photo), getString(R.string.picture_pick_image))) { _, option ->
                    runCatching {
                        if (option == 1) filePicker.launch("image/*")
                        else photoPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }.onFailure { finishFilePick(null) }
                }
                .setOnCancelListener { finishFilePick(null) }
                .show()
        }
    }.isSuccess

    private val filePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        finishFilePick(uri)
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val bluetoothPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            bluetoothCallback?.invoke(granted)
            bluetoothCallback = null
            if (granted) WakeWordService.refreshHeadset(this)
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launcherEntry = intent?.action == Intent.ACTION_MAIN &&
            intent?.getBooleanExtra(EXTRA_OPEN_FULL_APP, false) != true
        // The system's launch screen leaves at once, without a fade of its own: the page's
        // opening animation is the first thing that moves.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            splashScreen.setOnExitAnimationListener { it.remove() }
        }

        webView = startupPhase("WebView") { WebView(this) }.apply {
            setBackgroundColor(Color.parseColor("#000000"))
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                textZoom = 100
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
        }
        setContentView(webView)
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        graph = startupPhase("AppGraph") { AppGraph(this, webView, uiScope) }
        settingsRepository = graph.core.settingsRepository
        settingsRepository.upgradeWarning?.let { message ->
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        }
        bridge = graph.bridge
        startupPhase("bridge") {
            webView.addJavascriptInterface(bridge, "Android")
            PairingScanWebMessages.install(this, webView)
        }
        startupPhase("onStartup") { graph.onStartup() }

        if (settingsRepository.load().wakeWordEnabled) {
            setWakeWordEnabled(true)
        }
        if (savedInstanceState == null) handleHeadsetGesture(intent)

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler(
                "/assets/",
                HotAssetPathHandler(
                    this,
                    WebViewAssetLoader.AssetsPathHandler(this)
                )
            )
            .addPathHandler("/message-original/") { path ->
                val parts = path.split('/')
                if (parts.size != 2) null else graph.core.conversation.original(parts[0], parts[1])?.let { (type, input) ->
                    WebResourceResponse(type, null, input)
                }
            }
            // Pictures and sound kept with the cards, by their id.
            .addPathHandler("/card-media/") { path ->
                val name = path.trim('/')
                val cards = graph.core.cardRepository
                cards.heldFile(name)?.let { cardMediaResponse(it, cards.heldMediaType(name)) }
            }
            .build()
        // Lets the page ask for a picture or a recording to put into a card.
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                filePicked?.onReceiveValue(null)
                filePicked = callback
                val kinds = params.acceptTypes.filter { it.isNotBlank() }
                // Asked for pictures only, as the conversation does: the camera is offered beside the gallery.
                if (kinds == listOf("image/*")) return askForPicture()
                return runCatching { filePicker.launch(kinds.singleOrNull() ?: "*/*") }.isSuccess
            }
        }
        webView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) dockPet()
        }
        webView.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                dockPet()
                if (launcherEntry) maybeOfferPetOverlay()
            }

            /**
             * The system may take the page's render process away, most often while the app
             * sits in the background. Left unhandled that kills the whole app, wake word
             * and all. The conversation does not live in the page, so only the screen is
             * given up: rebuilt if it is showing, closed if it is not.
             */
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val now = SystemClock.elapsedRealtime()
                val again = now - lastRenderLossAt < RENDER_LOSS_LOOP_MS
                lastRenderLossAt = now
                Logs.add("Page render process gone (crashed=${detail.didCrash()}, again=$again); the core carries on")
                // Losing it twice in quick succession means rebuilding will not help: stop trying.
                if (!again && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) recreate() else finish()
                return true
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url
                if (url.host == AppAssets.HOST) return false
                if (url.scheme == "http" || url.scheme == "https") {
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, url))
                    }
                    return true
                }
                return true
            }
        }
        webView.loadUrl(AppAssets.INDEX_PAGE)
    }

    override fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    override fun requestMicPermission(callback: (Boolean) -> Unit) {
        runOnUiThread {
            if (hasMicPermission()) {
                callback(true)
                return@runOnUiThread
            }
            micCallbacks += callback
            if (!micPermissionPending) {
                micPermissionPending = true
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    override fun requestBluetoothPermission(callback: (Boolean) -> Unit) {
        runOnUiThread {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                callback(true)
                return@runOnUiThread
            }
            bluetoothCallback = callback
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    override fun updateDirectory(): File = File(filesDir, "updates")

    override fun installedApk(): File = File(
        packageManager.getApplicationInfo(packageName, 0).sourceDir
    )

    override fun installedVersionCode(): Long =
        UpdateInstaller.versionCode(packageManager.getPackageInfo(packageName, 0))

    override fun verifyUpdateApk(file: File, versionCode: Int) {
        UpdateInstaller.verifyApk(this, file, versionCode)
    }

    override fun installApk(file: File) {
        nativeUpdateBlockReason()?.let { throw IllegalStateException(it) }
        updateInstaller.launch(UpdateInstaller.installIntent(this, file))
    }

    private fun nativeUpdateBlockReason(): String? = when {
        isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ->
            "请回到 Reduction 后再点安装更新"
        else -> graph.core.updateInstallBlockReason()
    }

    override suspend fun updateInstallBlockReason(): String? {
        nativeUpdateBlockReason()?.let { return it }
        val draft = kotlinx.coroutines.withTimeoutOrNull(2_000L) {
            kotlinx.coroutines.suspendCancellableCoroutine<String> { continuation ->
                webView.evaluateJavascript(
                    "typeof window.prepareUpdateInstall === 'function' ? window.prepareUpdateInstall() : '页面尚未就绪，请稍后再点安装更新'"
                ) { value ->
                    if (continuation.isActive) continuation.resume(value)
                }
            }
        } ?: return "页面尚未就绪，请稍后再点安装更新"
        val result = runCatching { org.json.JSONTokener(draft).nextValue() }.getOrNull()
        val draftReason = when (result) {
            org.json.JSONObject.NULL -> null
            is String -> result.ifBlank { "草稿状态无法确认，请稍后再点安装更新" }
            else -> "草稿状态无法确认，请稍后再点安装更新"
        }
        return nativeUpdateBlockReason() ?: draftReason
    }

    override fun requestToolApproval(title: String, message: String, callback: (Boolean) -> Unit) {
        runOnUiThread {
            if (isFinishing || isDestroyed) {
                callback(false)
                return@runOnUiThread
            }
            val answered = AtomicBoolean(false)
            val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message.take(2_000))
                .setPositiveButton("允许本次") { _, _ ->
                    if (answered.compareAndSet(false, true)) callback(true)
                }
                .setNegativeButton("拒绝") { _, _ ->
                    if (answered.compareAndSet(false, true)) callback(false)
                }
                .setOnCancelListener {
                    if (answered.compareAndSet(false, true)) callback(false)
                }
                .create()
            dialog.setOnDismissListener {
                if (answered.compareAndSet(false, true)) callback(false)
            }
            dialog.show()
        }
    }

    /** [byUser] is true when the user has just switched it on, the moment to ask for what it needs. */
    fun setWakeWordEnabled(enabled: Boolean, byUser: Boolean = false) {
        if (enabled) {
            if (byUser) askToRunUnrestricted()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            WakeWordBus.reset()
            WakeWordService.start(this)
        } else {
            WakeWordService.stop(this)
            WakeWordBus.reset()
        }
    }

    /**
     * Always-on listening only survives a locked screen if the system does not put the app
     * to sleep. This opens the system's own dialog for that, once it is needed.
     */
    @SuppressLint("BatteryLife")
    private fun askToRunUnrestricted() {
        val power = getSystemService(PowerManager::class.java) ?: return
        if (power.isIgnoringBatteryOptimizations(packageName)) return
        runCatching {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        }.onFailure { Logs.add("Battery exemption dialog unavailable: ${it.message}") }
    }

    /** Opens the system page where this app is allowed to set alarms to the minute. */
    fun askForExactAlarms() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
        }.onFailure { Logs.add("Exact alarm settings unavailable: ${it.message}") }
    }

    /** Asks for the notification permission, which reminders need. */
    fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Opens the system page where this app is allowed to show a card over other apps. */
    fun askToAllowOverlay() {
        runOnUiThread {
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }.onFailure { Logs.add("Overlay settings unavailable: ${it.message}") }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        launcherEntry = intent.action == Intent.ACTION_MAIN &&
            !intent.getBooleanExtra(EXTRA_OPEN_FULL_APP, false)
        if (launcherEntry) maybeOfferPetOverlay()
        handleHeadsetGesture(intent)
    }

    private fun maybeOfferPetOverlay() {
        if (petPromptShown || isFinishing || isDestroyed) return
        petPromptShown = true
        if (Settings.canDrawOverlays(this)) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("桌宠")
            .setMessage("允许 Reduction 显示在其他应用上层后，桌宠会浮在屏幕上：单击输入，双击看卡片。默认按住说话，松开发送，上滑取消，横滑附图。从右侧拉出菜单可单独截屏。")
            .setPositiveButton("去授权") { _, _ -> askToAllowOverlay() }
            .setNegativeButton("稍后", null)
            .show()
    }

    /**
     * The headset's voice-assistant gesture, or the system calling this app up as the
     * default assistant, starts a recording exactly as a single tap on the headset does.
     * The phone may be locked and in a pocket: the gesture is allowed through the lock
     * screen for as long as this screen stays up.
     */
    private fun handleHeadsetGesture(intent: Intent?) {
        val action = intent?.action
        if (!AssistantEntry.isStart(action)) return
        Logs.add("Headset gesture: ${action?.substringAfterLast('.')}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) setShowWhenLocked(true)
        AssistantEntry.route(action) { graph.core.voice.onHeadsetGesture() }
    }

    /**
     * Opens the system page where the user picks the default digital assistant. The app
     * only opens it; choosing Reduction there is the user's own step.
     */
    fun openAssistantSettings(): Boolean {
        for (page in AssistantEntry.SETTINGS_PAGES) {
            val opened = runCatching { startActivity(Intent(page)) }
                .onFailure { Logs.add("Assistant settings unavailable: $page ${it.message}") }
                .isSuccess
            if (opened) return true
        }
        return false
    }

    private var appVisible = false
    private var dockRequest = 0L
    private fun dockPet() {
        if (!appVisible) return
        val request = ++dockRequest
        webView.postOnAnimation {
            if (!appVisible || request != dockRequest) return@postOnAnimation
            webView.evaluateJavascript("""(() => {
                const r = document.querySelector('.topbar .logo')?.getBoundingClientRect();
                return r ? [(r.x + r.width / 2) * devicePixelRatio, (r.y + r.height / 2) * devicePixelRatio] : null;
            })()""") { value ->
                if (appVisible && !isDestroyed && request == dockRequest) {
                    val point = runCatching { org.json.JSONArray(value) }.getOrNull() ?: return@evaluateJavascript
                    val origin = IntArray(2)
                    webView.getLocationOnScreen(origin)
                    graph.core.petOverlay.dock(origin[0] + point.getDouble(0).toInt(), origin[1] + point.getDouble(1).toInt())
                }
            }
        }
    }

    override fun onStop() {
        appVisible = false
        if (::graph.isInitialized && !isChangingConfigurations) graph.core.petOverlay.undock()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) setShowWhenLocked(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // Back in the foreground is the one place the microphone can be won back.
        if (WakeWordService.deaf) WakeWordService.restartListening(this)
        if (::graph.isInitialized) {
            graph.onResume()
            graph.core.cardOverlay.setAppInFront(true)
            appVisible = true
            dockPet()
        }
    }

    override fun onPause() {
        graph.onPause()
        graph.core.cardOverlay.setAppInFront(false)
        bridge.onPause()
        super.onPause()
    }

    override fun onBackPressed() {
        webView.evaluateJavascript("window.onAndroidBack ? window.onAndroidBack() : false") { result ->
            if (result != "true") {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        }
    }

    override fun onDestroy() {
        graph.dispose()
        uiScope.cancel()
        webView.removeJavascriptInterface("Android")
        webView.destroy()
        super.onDestroy()
    }

    private companion object {
        /** When the page's render process was last lost, in this process. */
        @Volatile
        var lastRenderLossAt = -(5 * 60_000L)

        const val RENDER_LOSS_LOOP_MS = 5 * 60_000L
    }
}
