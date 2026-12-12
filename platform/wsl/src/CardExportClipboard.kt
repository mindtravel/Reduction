package com.mindtravel.reduction.platform.wsl

import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.File
import javax.imageio.ImageIO

/** Offer the published file to file managers and its bitmap to image-aware paste targets. */
fun copyCardExportAwt(file: File): Boolean = runCatching {
    val published = file.canonicalFile
    if (!published.isFile) return@runCatching false
    Toolkit.getDefaultToolkit().systemClipboard.setContents(CardExportTransfer(published), null)
    true
}.getOrDefault(false)

private class CardExportTransfer(private val file: File) : Transferable {
    private val flavors = buildList {
        add(DataFlavor.javaFileListFlavor)
        if (file.extension.lowercase() in setOf("png", "jpg", "jpeg")) add(DataFlavor.imageFlavor)
    }

    override fun getTransferDataFlavors(): Array<DataFlavor> = flavors.toTypedArray()
    override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor in flavors
    override fun getTransferData(flavor: DataFlavor): Any {
        if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(flavor)
        return if (flavor == DataFlavor.javaFileListFlavor) listOf(file)
        else ImageIO.read(file) ?: throw java.io.IOException("无法读取导出图片")
    }
}
