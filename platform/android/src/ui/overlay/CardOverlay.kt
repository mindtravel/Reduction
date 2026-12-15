package com.mindtravel.reduction.platform.android.ui.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import androidx.core.widget.doAfterTextChanged
import com.mindtravel.reduction.platform.android.web.AppAssets
import com.mindtravel.reduction.platform.android.web.HotAssetPathHandler
import com.mindtravel.reduction.platform.android.web.cardMediaResponse
import org.json.JSONObject
import java.io.File
import android.widget.Button
import android.widget.Toast
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.platform.android.cards.PhoneCardAssets
import kotlin.math.abs

/**
 * One card, floating over whatever else is on the screen, so it can be read without
 * opening the app. It rests as a small pill with the card's name; a tap opens the text,
 * another closes it; it can be dragged anywhere; "×" puts it away. It follows the card:
 * when the card changes, so does what floats.
 *
 * Android lets an app draw over others only after the user has switched that on in the
 * system settings; until then [pin] remembers the card and shows nothing. While the app
 * itself is in front, the card is hidden — the app shows it better.
 */
class CardOverlay(private val context: Context, private val cards: CardRepository) {

    private val main = Handler(Looper.getMainLooper())
    private val windows = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = context.getSharedPreferences("card_overlay", Context.MODE_PRIVATE)
    private val editor = OverlayCardEditor(cards,
        read = { key -> prefs.getString(key, null) },
        write = { key, value ->
            prefs.edit().run {
                if (value == null) remove(key) else putString(key, value)
                commit()
            }
        })

    private var root: LinearLayout? = null
    private var title: TextView? = null
    private var body: WebView? = null
    private var editButton: Button? = null
    private var editingName: String? = null
    private var draftStorageWarning = false
    private var ready = false
    private var renderedName = ""
    private var renderedSource: String? = null
    private var params: WindowManager.LayoutParams? = null
    private var open = false
    private var appInFront = false
    /** Show this card even while the app itself is in front: the pet asked for it. */
    private var forced = false

    /** The card that floats, or blank. */
    fun pinned(): String = prefs.getString(KEY_CARD, "").orEmpty()

    fun allowed(): Boolean = Settings.canDrawOverlays(context)

    /** Editing is explicit; an app update must not dismiss the unsaved native field. */
    fun hasUnfinishedEdit(): Boolean = editingName != null

    /** The pet can reveal a card even when the main app is in front. */
    internal fun revealFromPet(): PetCardAccess {
        if (!allowed()) return PetCardAccess.NO_PERMISSION
        if (editingName != null) {
            forced = true
            return PetCardAccess.OPENED
        }
        val card = cards.openDocument(pinned())
            ?: cards.list().firstNotNullOfOrNull { cards.openDocument(it.id) }
            ?: return PetCardAccess.EMPTY
        prefs.edit().putString(KEY_CARD, card.name).apply()
        forced = true
        main.post { sync() }
        return PetCardAccess.OPENED
    }

    /** Floats [name]. Returns false when the system has not been told to allow it yet. */
    fun pin(name: String): Boolean {
        val opened = cards.openDocument(name.trim()) ?: return false
        prefs.edit().putString(KEY_CARD, opened.name).apply()
        main.post { sync() }
        return allowed()
    }

    fun unpin() {
        prefs.edit().remove(KEY_CARD).apply()
        main.post { sync() }
    }

    /** The app came to the front or left it. */
    fun setAppInFront(front: Boolean) {
        main.post {
            appInFront = front
            if (front) forced = false
            sync()
        }
    }

    /** Cards were written or deleted; the host passes card IDs mapped to their current versions. */
    fun onCardChanged(changes: String) {
        if (changes.isEmpty()) { main.post { sync() }; return }
        val id = pinned()
        val changed = runCatching { org.json.JSONObject(changes).has(id) }.getOrDefault(false)
        if (id.isNotEmpty() && changed) main.post { sync() }
    }

    /** Brings what is on screen in line with what should be. Main thread only. */
    private fun sync() {
        val card = cards.openDocument(pinned())
        if (card == null || (appInFront && !forced) || !allowed()) {
            hide()
            return
        }
        val (name, text) = card
        try {
            if (editingName != null && editingName != name) hide()
            if (root == null) show()
            title?.text = cards.pathOf(name)
            editButton?.visibility = if (open && (editingName != null || (!cards.isProgramCard(name)))) View.VISIBLE else View.GONE
            body?.visibility = if (open && editingName == null) View.VISIBLE else View.GONE
            if (open && ready && (name != renderedName || text != renderedSource)) {
                renderedName = name
                renderedSource = text
                val shown = runCatching { PhoneCardAssets.present(cards.listAttachments(name), text).source }
                    .getOrDefault(text)
                body?.evaluateJavascript("window.showOverlayCard(" + JSONObject.quote(name) + "," + JSONObject.quote(shown) + ")", null)
            }
        } catch (t: Throwable) {
            Logs.add("Card overlay failed: ${t.message}")
            hide()
        }
    }

    private fun hide() {
        val view = root ?: return
        runCatching { windows.removeView(view) }
        root = null
        title = null
        editButton = null
        editingName = null
        body?.let { view.removeView(it); it.destroy() }
        body = null
        ready = false
        renderedSource = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun show() {
        val screen = context.resources.displayMetrics
        val width = (screen.widthPixels * 0.82f).toInt()

        val name = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), dp(9), dp(8), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val close = TextView(context).apply {
            text = "×"
            setTextColor(Color.argb(170, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(8), dp(5), dp(14), dp(7))
            setOnClickListener { unpin() }
        }
        val action = Button(context).apply { text = "编辑" }
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(name)
            addView(action)
            addView(close)
        }
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", HotAssetPathHandler(context, WebViewAssetLoader.AssetsPathHandler(context)))
            .addPathHandler("/card-media/") { path ->
                val file = if (path.matches(Regex("file/[0-9a-f]{32}")) && pinned().isNotBlank()) {
                    cards.listAttachments(pinned()).singleOrNull { it.id.value == path.substringAfter('/') }?.let(cards::originalCopy)
                } else cards.heldFile(path)
                file?.let { cardMediaResponse(it, cards.heldMediaType(path)) }
            }.build()
        val cardView = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (screen.heightPixels * 0.45f).toInt())
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse =
                    assetLoader.shouldInterceptRequest(r.url) ?: WebResourceResponse("text/plain", "utf-8", null)
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = true
                override fun onPageFinished(v: WebView, url: String) {
                    if (body === v) { ready = true; sync() }
                }
            }
        }

        val input = overlayTextField(context).apply {
            gravity = Gravity.TOP
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(width, (screen.heightPixels * 0.45f).toInt())
            doAfterTextChanged { text ->
                if (editingName != null) {
                    val stored = editor.update(text.toString())
                    if (!stored && !draftStorageWarning) {
                        Toast.makeText(context, "本机草稿记录未能更新，请保留当前编辑并重试保存", Toast.LENGTH_LONG).show()
                    }
                    draftStorageWarning = !stored
                    action.text = if (editor.draft?.pending != null) "重试保存" else "保存"
                }
            }
        }
        val view = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(238, 16, 16, 16))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.argb(60, 255, 255, 255))
            }
            addView(head)
            addView(cardView)
            addView(input)
        }

        val layout = WindowManager.LayoutParams(
            width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(KEY_X, (screen.widthPixels - width) / 2)
            y = prefs.getInt(KEY_Y, dp(96))
        }

        action.setOnClickListener {
            val card = pinned()
            if (!allowed() || card.isEmpty()) return@setOnClickListener
            val keyboard = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (editingName == null) {
                if (cards.isProgramCard(card)) return@setOnClickListener
                val draft = try { editor.open(card) } catch (failure: Exception) {
                    Logs.add("Card overlay draft unavailable: ${failure.message}")
                    Toast.makeText(context, "暂时无法读取卡片或草稿，请稍后重试", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                } ?: return@setOnClickListener
                input.setText(draft.text)
                editingName = draft.cardId
                input.visibility = View.VISIBLE
                action.text = if (draft.pending != null) "重试保存" else "保存"
                layout.flags = layout.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                layout.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                windows.updateViewLayout(view, layout)
                input.requestFocus()
                input.post { keyboard.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
            } else {
                if (editingName != card) return@setOnClickListener
                val result = editor.save(input.text.toString())
                if (result.status != "saved") {
                    action.text = if (editor.draft?.pending != null) "重试保存" else "保存"
                    val message = when (result.status) {
                        "pending" -> "保存结果待核对，请点重试保存"
                        "saved_earlier" -> "上次保存已确认，新修改仍在草稿中，请再次保存"
                        "version_conflict" -> "卡片已发生变化，草稿已保留，可复制内容到主界面核对"
                        "scope_changed" -> "卡库已切换，草稿已保留，请回到原卡库后重试"
                        "not_found" -> "卡片已移除，编辑内容仍保留在草稿中"
                        "storage_error" -> "本机保存记录未能更新，请保留当前编辑并重试"
                        else -> "暂时无法保存，草稿已保留，请稍后重试"
                    }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                draftStorageWarning = false
                keyboard.hideSoftInputFromWindow(input.windowToken, 0)
                editingName = null
                input.visibility = View.GONE
                action.text = "编辑"
                layout.flags = layout.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                windows.updateViewLayout(view, layout)
            }
            sync()
        }

        // The head is both the handle and the switch: a drag moves the card, a tap opens or closes it.
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        name.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = layout.x; startY = layout.y
                    dragged = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (dragged || abs(dx) > slop || abs(dy) > slop) {
                        dragged = true
                        layout.x = (startX + dx).toInt().coerceIn(-width / 2, screen.widthPixels - width / 2)
                        layout.y = (startY + dy).toInt().coerceIn(0, screen.heightPixels - dp(60))
                        runCatching { windows.updateViewLayout(view, layout) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragged) {
                        prefs.edit().putInt(KEY_X, layout.x).putInt(KEY_Y, layout.y).apply()
                    } else {
                        if (editingName == null) open = !open
                        sync()
                    }
                }
            }
            true
        }

        windows.addView(view, layout)
        root = view
        title = name
        editButton = action
        body = cardView
        cardView.loadUrl(AppAssets.CARD_RENDER_PAGE)
        params = layout
        Logs.add("Card overlay shown")
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    private companion object {
        const val KEY_CARD = "card"
        const val KEY_X = "x"
        const val KEY_Y = "y"
    }
}
