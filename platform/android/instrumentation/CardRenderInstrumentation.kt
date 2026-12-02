package com.mindtravel.reduction.platform.android

import android.app.Instrumentation
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.content.ContentResolver
import android.content.ContentUris
import android.os.Build
import android.provider.MediaStore
import com.mindtravel.reduction.plugin.standard.cards.privacy.CardExportSource
import com.mindtravel.reduction.platform.android.web.CardExport
import java.util.UUID
import java.util.zip.ZipInputStream
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.platform.android.web.CardPageRenderer
import java.nio.file.Files
import java.util.Base64
import kotlin.math.abs

class CardRenderInstrumentation : Instrumentation() {
    private var deviceTest = false
    private var audioTest = false
    private var ledgerTest = false
    private var typedSqliteTest = false
    private var typedSqliteReceipt = ""
    private var settingsMigrationTest = false
    private var settingsMigrationReceipt = ""
    private var relayTest = false
    private var relayReceipt = ""
    private var dockTest = false
    private var dockReceipt = ""
    private var webViewTest = false
    private var exportCommitTest = false
    private var exportCommitReceipt = ""
    private var webViewReceipt = ""
    private var skinPhase: String? = null
    private var skinReceipt = ""
    private var jointSyncArgs: Bundle? = null
    private var jointSyncReceipt = ""
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        deviceTest = arguments?.getString("case") == "capability-devices"
        audioTest = arguments?.getString("case") == "warm-audio"
        ledgerTest = arguments?.getString("case") == "ledger-store"
        typedSqliteTest = arguments?.getString("case") == "typed-sqlite"
        settingsMigrationTest = arguments?.getString("case") == "settings-migration"
        relayTest = arguments?.getString("case") == "paired-directory"
        dockTest = arguments?.getString("case") == "pet-dock"
        webViewTest = arguments?.getString("case") == "ui-webview"
        exportCommitTest = arguments?.getString("case") == "card-export-commit"
        skinPhase = arguments?.getString("case")?.takeIf { it == "skin-appearance" || it == "skin-appearance-restart" }
        jointSyncArgs = arguments?.takeIf { it.getString("case") == "joint-desktop-sync" }
        start()
    }
    override fun onStart() {
        val test = runCatching {
            if (typedSqliteTest) {
                typedSqliteReceipt = verifyTypedSqlite(targetContext)
                return@runCatching
            }
            jointSyncArgs?.let {
                jointSyncReceipt = checkJointDesktopSync(targetContext, it).toString()
                return@runCatching
            }
            skinPhase?.let { phase ->
                skinReceipt = verifySkinAppearance(this, phase == "skin-appearance-restart")
                return@runCatching
            }
            if (webViewTest) {
                webViewReceipt = verifyWebViewUi(this)
                return@runCatching
            }
            if (exportCommitTest) {
                exportCommitReceipt = verifyCardExportCommit(targetContext)
                return@runCatching
            }
            if (relayTest) {
                val loaded = java.util.concurrent.FutureTask { com.mindtravel.reduction.platform.android.app.AppCore.get(targetContext) }
                runOnMainSync(loaded)
                val core = loaded.get()
                val cfg = core.settingsRepository.load()
                val profile = com.mindtravel.reduction.runtime.api.pc.PcProfile(cfg.pcHost,cfg.pcPort,cfg.pcUser)
                relayReceipt = core.phoneSync.verifyRelay(profile).toJson().toString()
                return@runCatching
            }
            if (dockTest) {
                dockReceipt = verifyPetDock(this)
                return@runCatching
            }
            if (ledgerTest) {
                verifyAndroidLedger(targetContext)
                return@runCatching
            }
            if (settingsMigrationTest) {
                settingsMigrationReceipt = verifyAndroidSettingsMigration(targetContext).toString()
                return@runCatching
            }
            if (deviceTest) {
                verifyDeviceProviders(targetContext)
                verifyPackageClipboard(this)
                return@runCatching
            }
            if (audioTest) {
                verifyWarmAudio(targetContext)
                return@runCatching
            }
            val root = Files.createTempDirectory(targetContext.cacheDir.toPath(), "card-render").toFile()
            try {
                val library = com.mindtravel.reduction.data.storage.library.PersonalStore(
                    com.mindtravel.reduction.platform.android.app.AndroidLedger(java.io.File(root, "personal.sqlite3")))
                val cards = CardRepository(library, java.io.File(root, "cards"))
                val renderer = CardPageRenderer(targetContext, cards::heldFile)
                verifySingleAttachment(cards, renderer)
                val source = "<html><body><p>Hello CARD</p>" +
                    "<svg xmlns='http://www.w3.org/2000/svg' width='200' height='200'><rect width='200' height='200' fill='red'/></svg>" +
                    "<p>Long card</p>".repeat(160) + "</body></html>"
                val (first, pages) = renderer.render("Test", source, 1)
                check(pages > 1)
                val bytes = Base64.getDecoder().decode(first.base64)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                check((0 until bitmap.height step 4).any { y ->
                    (0 until bitmap.width step 4).any { x -> bitmap.getPixel(x,y) == android.graphics.Color.RED }
                }) { "SVG missing; sampled colors " + (0 until bitmap.height step 10).flatMap { y -> (0 until bitmap.width step 10).map { x -> bitmap.getPixel(x,y) } }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(8) }
                val (last, count) = renderer.render("Test", source, pages)
                check(pages == count && first.base64 != last.base64)
                val articles = com.mindtravel.reduction.plugin.standard.cards.export.ArticleBuilder(
                    { path -> targetContext.assets.open(path).bufferedReader().use { it.readText() } },
                    { path -> targetContext.assets.open(path).use { it.readBytes() } }, cards::read)
                val exports = CardExport(targetContext, cards, articles::publicSource)
                val color = android.graphics.Color.rgb(19, 214, 91)
                val png = imageBytes(color)
                val media = cards.stageAttachment("sample.png", "image/png", png)
                val sample = "<!doctype html><html><body><p>Package acceptance</p>" +
                    "<pre data-card-source='sample.cpp'><code>int cpp_answer = 42;</code></pre>" +
                    "<img data-attachment='media:$media' alt='Green sample'>" +
                    "<table data-chart='bar'><tbody><tr><th>Edited</th><td>7</td></tr></tbody></table>" +
                    "<p>分页记录</p>".repeat(90) + "<card-private>hidden-sample</card-private></body></html>"
                check(cards.save("export-test",sample))
                val formats = CardExportRoutes.formats(CardExportRoutes.Host.ANDROID)
                check(formats.isNotEmpty()) { "手机导出目录为空" }
                for (format in formats) {
                    val file = java.io.File(android.os.Environment.getExternalStorageDirectory(),exports.save("export-test",format))
                    check(file.isFile && file.length() > 0)
                    when (format) {
                        "zip" -> java.util.zip.ZipFile(file).use { archive ->
                            val body = archive.getInputStream(archive.getEntry("card.html")).bufferedReader().use { it.readText() }
                            check("hidden-sample" !in body && media in body && "cpp_answer = 42" in body && "Edited" in body)
                            val manifest = org.json.JSONArray(archive.getInputStream(archive.getEntry("manifest.json")).bufferedReader().use { it.readText() })
                            val entry = manifest.getJSONObject(0)
                            check(manifest.length() == 1 && entry.getString("id") == media && entry.getString("name") == "sample.png")
                            check(entry.getString("type") == "image/png" && entry.getLong("size") == png.size.toLong())
                            check(entry.getString("sha256") == com.mindtravel.reduction.runtime.api.materials.BlobHash.of(png).value)
                            val path = entry.getString("path")
                            check(path == "attachments/$media/sample.png")
                            check(archive.getInputStream(archive.getEntry(path)).use { it.readBytes() }.contentEquals(png))
                        }
                        "png" -> {
                            val image = requireNotNull(BitmapFactory.decodeFile(file.path))
                            try {
                                check(image.width == 720 && image.height > 1200 && containsColor(image, color))
                            } finally { image.recycle() }
                        }
                        "pdf" -> android.graphics.pdf.PdfRenderer(
                            android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
                            check(pdf.pageCount > 1)
                            pdf.openPage(0).use { page ->
                                val image = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                                try {
                                    page.render(image, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    // PDF engines may round color channels during image compression and decoding.
                                    check(containsColor(image, color, tolerance = 8, patchSize = 8)) { "PDF 首页缺少原图色块" }
                                } finally { image.recycle() }
                            }
                        }
                        else -> error("手机缺少导出验收：$format")
                    }
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    verifyRevokedBeforePublish(cards, articles::publicSource)
                    exportCommitReceipt = verifyCardExportCommit(targetContext)
                }
            } finally { root.deleteRecursively() }
        }
        finish(if (test.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("result", test.exceptionOrNull()?.stackTraceToString() ?: when {
                typedSqliteTest -> typedSqliteReceipt
                jointSyncArgs != null -> jointSyncReceipt
                skinPhase != null -> skinReceipt
                webViewTest -> webViewReceipt
                exportCommitTest -> exportCommitReceipt
                relayTest -> relayReceipt
                dockTest -> "Pet docking verified · $dockReceipt"
                ledgerTest -> "Android SQLite migration, large evidence, replay and approval verified"
                settingsMigrationTest -> settingsMigrationReceipt
                deviceTest -> "Android microphone/reminder registration, switching, persistence and projected system clipboard verified"
                audioTest -> "one recorder, wake to turn verified"
                else -> "CARD PNG first and last pages verified; single attachment rendered from its original bytes; PNG, PDF and ZIP verified against the export registry" +
                    if (Build.VERSION.SDK_INT >= 30) "; revoked pending download and temporary ZIP removed" else ""
            }) })
    }

    private fun verifyRevokedBeforePublish(cards: CardRepository, project: (String) -> String) {
        val title = "revoked-" + UUID.randomUUID().toString().take(12)
        val directory = "Revocation check"
        val reference = "$directory/$title"
        cards.create(reference, "<html><body><p>Publish check</p></body></html>")
        val resolver = targetContext.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val filter = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.Downloads.DISPLAY_NAME + " LIKE ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$title-%"))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        fun downloads() = requireNotNull(resolver.query(
            collection, arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.IS_PENDING), filter, null
        )).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getInt(1))
            }
        }
        fun stagedFiles() = targetContext.cacheDir.list().orEmpty().filter { it.startsWith("card-") }.toSet()

        check(downloads().isEmpty())
        val previousStaging = stagedFiles()
        var checks = 0
        val source = object : CardExportSource by cards {
            override fun requireShareable(name: String) {
                if (++checks == 3) {
                    val (row, pending) = downloads().single()
                    check(pending == 1) { "CARD 13.2 expected a pending download before the last check" }
                    val uri = ContentUris.withAppendedId(collection, row)
                    ZipInputStream(requireNotNull(resolver.openInputStream(uri))).use { archive ->
                        check(archive.nextEntry?.name == "card.html")
                        check("Publish check" in archive.readBytes().decodeToString())
                    }
                    cards.cardTransaction {
                        val policy = sharingPolicy()
                        setSharingPolicy(policy.copy(privateRoots = policy.privateRoots + directory))
                    }
                }
                cards.requireShareable(name)
            }
        }
        val failure = runCatching { CardExport(targetContext, source, project).save(reference, "zip") }.exceptionOrNull()
        check(checks == 3 && failure?.message?.contains("只能查看作者画面") == true) {
            "CARD 13.4 expected revoked sharing to reject publish, got $failure"
        }
        check(downloads().isEmpty() && stagedFiles() == previousStaging) {
            "CARD 13.4 rejected publish left a download or temporary ZIP"
        }
    }

    private fun verifySingleAttachment(cards: CardRepository, renderer: CardPageRenderer) {
        val color = android.graphics.Color.rgb(33, 198, 117)
        val bytes = imageBytes(color)
        val id = cards.stageAttachment("独卡.png", "image/png", bytes)
        val attachment = org.json.JSONObject().put("id", id).put("type", "image/png").put("name", "独卡.png")
        val prepared = com.mindtravel.reduction.plugin.standard.cards.format.CardComponentBridge.prepare(
            org.json.JSONObject().put("attachment", attachment).toString())
        val document = "<!doctype html><html><body>" + org.json.JSONObject(prepared).getString("html") + "</body></html>"
        val card = cards.create("单附件独卡", document)
        check(cards.listAttachments(card.value).single().id.value == id)
        check(cards.openOriginal(com.mindtravel.reduction.runtime.api.materials.AttachmentId(id)).use { it.readBytes() }.contentEquals(bytes))
        val (image, pages) = renderer.render("单附件独卡", requireNotNull(cards.document(card.value)), 1)
        check(pages == 1)
        val rendered = Base64.getDecoder().decode(image.base64)
        val bitmap = BitmapFactory.decodeByteArray(rendered, 0, rendered.size)
        try {
            check(containsColor(bitmap, color)) { "单附件卡未画出原图" }
        } finally { bitmap.recycle() }
    }

    private fun containsColor(bitmap: Bitmap, color: Int, tolerance: Int = 0, patchSize: Int = 1): Boolean {
        fun matches(pixel: Int) = if (tolerance == 0) pixel == color else
            abs(Color.red(pixel) - Color.red(color)) <= tolerance &&
                abs(Color.green(pixel) - Color.green(color)) <= tolerance &&
                abs(Color.blue(pixel) - Color.blue(color)) <= tolerance
        return (0..bitmap.height - patchSize step 4).any { y ->
            (0..bitmap.width - patchSize step 4).any { x ->
                (y until y + patchSize).all { row ->
                    (x until x + patchSize).all { column -> matches(bitmap.getPixel(column, row)) }
                }
            }
        }
    }

    private fun imageBytes(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            return java.io.ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally { bitmap.recycle() }
    }
}
