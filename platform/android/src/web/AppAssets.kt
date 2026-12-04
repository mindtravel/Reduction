package com.mindtravel.reduction.platform.android.web

/** The virtual host WebViewAssetLoader serves the bundled pages under. */
internal object AppAssets {
    const val ORIGIN = "https://appassets.androidplatform.net"
    val HOST: String = ORIGIN.removePrefix("https://")
    const val INDEX_PAGE = "$ORIGIN/assets/index.html"
    const val CARD_RENDER_PAGE = "$ORIGIN/assets/card-render.html"
}
