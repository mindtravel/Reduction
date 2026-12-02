package com.mindtravel.reduction.card.tools.workspace

import com.mindtravel.reduction.runtime.platform.CardRuntime
import com.mindtravel.reduction.card.CardExportRoutes
import com.mindtravel.reduction.card.tools.CardFileOperations
import com.mindtravel.reduction.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.cards.library.CardRepository
import java.io.File

fun desktopPublicPrivacy(selected: () -> String? = { null }, packages: com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages? = null) = PublicCardPrivacy.builtIn({ path ->
    checkNotNull(CardFiles::class.java.getResourceAsStream("/$path")).bufferedReader(Charsets.UTF_8).use { it.readText() }
}, selected, packages)

class CardFiles @JvmOverloads constructor(
    runtime: CardRuntime,
    cards: CardRepository,
    exports: File,
    privacy: PublicCardPrivacy = desktopPublicPrivacy()
) : CardFileOperations(cards, exports, privacy, CardExportRoutes.Host.WINDOWS,
    CardScript(runtime)::run, runtime::localPath, runtime::copyCardExport
)
