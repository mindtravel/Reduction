package com.mindtravel.reduction.platform.android.ui.bridge

import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.plugin.standard.cards.attachFile
import com.mindtravel.reduction.plugin.standard.cards.export.ArticleBuilder
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.platform.android.cards.PhoneCardAssets
import com.mindtravel.reduction.platform.android.ui.overlay.CardOverlay

class CardBridge(
    private val cards: CardRepository,
    private val overlay: CardOverlay,
    /** Takes the user to the system page where drawing over other apps is switched on. */
    private val askToAllowOverlay: () -> Unit,
    val export: (String,String) -> String,
    private val articles: ArticleBuilder,
    val publicCardPrivacy: (String) -> String,
    private val journal: PersonalLog? = null
) {
    /** The article template and stylesheet in use, and why the user's own could not be used, if so. */
    fun articleTemplate(): String = org.json.JSONObject().put("template", articles.template()).put("style", articles.style())
        .put("problem", articles.templateProblem() ?: org.json.JSONObject.NULL).toString()

    fun projectPublicCard(source: String): String = articles.publicSource(source)

    fun publicCardCopy(request: String): String = articles.publicClipboard(request, cards::requireShareable)

    fun canShare(name: String) = !cards.privateForSharing(name)
    fun list(): String = cards.directoryJson()

    fun suggestions(name:String) = cards.suggestions.list(name).toString()
    fun suggest(name:String,json:String) = cards.addSuggestion(name,org.json.JSONObject(json))
    fun resolve(name:String,id:String) = cards.resolveSuggestion(name,id)

    fun read(name: String): String {
        journal?.action("card.read", name)
        return cards.openDocument(name)?.text.orEmpty()
    }

    /**
     * The phone reads the same card body, and adds a display body where attachment and workspace
     * assets become placeholders because their bytes live on the paired computer. [content] stays
     * the raw source for editing and writing.
     */
    fun readForPhone(name: String): String {
        journal?.action("card.read", name)
        val id = runCatching { cards.resolve(name)?.id?.value }.getOrNull() ?: name
        val raw = cards.cardEditorSnapshot(id)
        if (raw.isEmpty()) return raw
        val snapshot = org.json.JSONObject(raw)
        snapshot.put("display", PhoneCardAssets.present(cards.listAttachments(id), snapshot.getString("content")).source)
        return snapshot.toString()
    }

    /** An explicit tap on one attachment. Reports an unsupported protocol instead of faking a file. */
    fun downloadAsset(card: String, assetId: String): String {
        val result = PhoneCardAssets.download(cards.listAttachments(card), assetId)
        journal?.action("card.asset.download", "$card/$assetId/${result.status}")
        return result.toJson().toString()
    }

    fun purpose(name: String): String = cards.purpose(name)

    fun cardWriteScope(): String = cards.cardWriteScope()
    fun cardEditorSnapshot(cardId: String): String = cards.cardEditorSnapshot(cardId)
    fun submitCardWrite(request: String): String = cards.submitCardWrite(request).also { result ->
        when (org.json.JSONObject(result).optString("status")) {
            "created", "saved" -> journal?.action("card.save")
            "moved" -> journal?.action("card.move")
            "deleted" -> journal?.action("card.delete")
            "restored" -> journal?.action("card.restore")
        }
    }
    fun renameCard(request: String): String = cards.renameCard(request).also { result ->
        if (org.json.JSONObject(result).optString("status") == "renamed") journal?.action("card.rename")
    }
    fun undoCard(request: String): String = cards.undoCard(request).also { result ->
        if (org.json.JSONObject(result).optString("status") == "saved") journal?.action("card.undo")
    }
    fun resolveCardLink(reference: String): String = cards.resolveLink(reference)
    fun deleteCardFolder(request: String): String = cards.deleteFolderRequest(request)
    fun listTrashedCards(): String = cards.trashListJson()

    /** The user has read the card through and locks it as a prompt, or takes the lock off again. */

    /** Keeps a picture or a recording the user picked; returns its id, or blank when it is not kept. */
    fun attachText(card: String, name: String, base64: String): Boolean {
        cards.attachFile(card,name,java.util.Base64.getDecoder().decode(base64))
        journal?.action("card.attach", "$card/$name")
        return true
    }

    fun stageAttachment(name: String, type: String, base64: String): String =
        cards.stageAttachment(name, type, java.util.Base64.getDecoder().decode(base64))

    fun releaseAttachment(id: String): Boolean = cards.releaseStagedAttachment(id)

    /** Keeps one page of a PDF as the page drew it. */
    fun savePage(pdfId: String, page: Int, base64: String): Boolean =
        runCatching { cards.savePage(pdfId, page, java.util.Base64.getDecoder().decode(base64)) }.getOrDefault(false)

    fun pages(pdfId: String): Int = cards.pages(pdfId).size

    /** The card that floats over other apps, or blank. */
    fun floating(): String = overlay.pinned()

    /** Floats [name]; a blank name puts the floating card away. False: the user has to allow it first, and was shown where. */
    fun float(name: String): Boolean {
        if (name.isBlank()) {
            overlay.unpin()
            journal?.action("card.float.off")
            return true
        }
        val shown = overlay.pin(name)
        if (!shown) askToAllowOverlay()
        if (shown) journal?.action("card.float", name)
        return shown
    }
}
