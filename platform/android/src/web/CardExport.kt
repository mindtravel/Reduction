package com.mindtravel.reduction.platform.android.web

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.mindtravel.reduction.plugin.standard.cards.format.CardArchive
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.privacy.CardExportSource
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicExportSnapshot
import com.mindtravel.reduction.plugin.standard.cards.privacy.publicExportSnapshot
import java.io.File
import java.io.OutputStream
import java.util.Base64

class CardExport(
    private val context: Context,
    private val cards: CardExportSource,
    private val publicSource: (String) -> String
) {
    fun save(name: String, format: String): String {
        val route = CardExportRoutes.requireFor(format, CardExportRoutes.Host.ANDROID)
        val snapshot = cards.publicExportSnapshot(name, publicSource)
        val temp = File.createTempFile("card-", ".$format", context.cacheDir)
        try {
            temp.outputStream().use { output ->
                when (route.pipeline) {
                    CardExportRoutes.Pipeline.ARCHIVE -> {
                        val pdf = java.io.ByteArrayOutputStream()
                        pages(snapshot, CardExportRoutes.requireFor("pdf", CardExportRoutes.Host.ANDROID), pdf)
                        pdf.toByteArray().inputStream().use { CardArchive.writePdf(it, snapshot.archiveAttachments(cards::openOriginal), output) }
                    }
                    CardExportRoutes.Pipeline.VISUAL -> pages(snapshot, route, output)
                    CardExportRoutes.Pipeline.MARKDOWN -> error("手机没有 Markdown 导出器")
                    CardExportRoutes.Pipeline.HTML -> error("手机没有 HTML 导出器")
                }
            }
            snapshot.requireCurrent()
            val filename = snapshot.name.substringAfterLast('/').replace(Regex("[^\\p{L}\\p{N}._ -]"), "_") + "-" + System.currentTimeMillis() + "." + route.id
            if (Build.VERSION.SDK_INT < 29) {
                val dest = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),filename)
                val pending = File.createTempFile(".pending-", ".tmp", dest.parentFile)
                try {
                    temp.copyTo(pending, overwrite = true)
                    snapshot.publish { java.nio.file.Files.move(pending.toPath(), dest.toPath()) }
                } finally { pending.delete() }
                return dest.path
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME,filename)
                put(MediaStore.Downloads.MIME_TYPE,route.mime)
                put(MediaStore.Downloads.IS_PENDING,1)
            }
            val resolver = context.contentResolver
            val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values))
            try {
                requireNotNull(resolver.openOutputStream(uri)).use { out -> temp.inputStream().use { it.copyTo(out) } }
                snapshot.publish {
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING,0)
                    check(resolver.update(uri,values,null,null) == 1)
                }
            } catch (error: Throwable) {
                resolver.delete(uri,null,null)
                throw error
            }
            return "Download/$filename"
        } finally { temp.delete() }
    }

    private fun pages(snapshot: PublicExportSnapshot, route: CardExportRoutes.Route, out: OutputStream) {
        val renderer = CardPageRenderer(context,
            { path -> snapshot.readVisibleMedia(path, cards::heldFile) },
            { path -> snapshot.readVisibleMedia(path, cards::heldMediaType) })
        val pdf = when (route.mime) {
            "application/pdf" -> PdfDocument()
            "image/png" -> null
            else -> error("没有对应的手机渲染器：${route.mime}")
        }
        val slices = mutableListOf<Bitmap>()
        try {
            var index = 1
            do {
                val (image,count) = renderer.render(snapshot.name,snapshot.body,index)
                if (pdf == null) require(count <= 8) { "长图超出手机位图内存上限，请导出 PDF" }
                val bytes = Base64.getDecoder().decode(image.base64)
                val part = requireNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
                if (pdf == null) slices.add(part) else {
                    val page = pdf.startPage(PdfDocument.PageInfo.Builder(part.width,part.height,index).create())
                    page.canvas.drawBitmap(part,0f,0f,null)
                    pdf.finishPage(page)
                    part.recycle()
                }
                index++
            } while (index <= count)
            if (pdf != null) pdf.writeTo(out) else {
                val image = Bitmap.createBitmap(slices.first().width,slices.sumOf { it.height },Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(image)
                    var y = 0
                    for (part in slices) { canvas.drawBitmap(part,0f,y.toFloat(),null); y += part.height }
                    check(image.compress(Bitmap.CompressFormat.PNG,100,out))
                } finally { image.recycle() }
            }
        } finally { pdf?.close(); slices.forEach { it.recycle() } }
    }
}
