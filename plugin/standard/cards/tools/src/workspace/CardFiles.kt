package com.mindtravel.reduction.plugin.standard.cards.tools.workspace

import com.mindtravel.reduction.runtime.platform.CardRuntime
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.tools.CardFileOperations
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import java.io.File

fun desktopPublicPrivacy(selected: () -> String? = { null }, packages: com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages? = null) = PublicCardPrivacy.builtIn({ path ->
    checkNotNull(CardFiles::class.java.getResourceAsStream("/$path")).bufferedReader(Charsets.UTF_8).use { it.readText() }
}, selected, packages)

class CardFiles @JvmOverloads constructor(
    runtime: CardRuntime,
    cards: CardRepository,
    exports: File,
    privacy: PublicCardPrivacy = desktopPublicPrivacy(),
    slicer: CardPageSlicer? = null
) : CardFileOperations(cards, exports, privacy, CardExportRoutes.Host.WINDOWS,
    CardScript(runtime)::run, runtime::localPath, runtime::copyCardExport, slicer
)
