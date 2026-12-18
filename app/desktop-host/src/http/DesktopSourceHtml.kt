package com.mindtravel.reduction.app.desktophost.http

import com.sun.net.httpserver.HttpExchange
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * A free web page from a mounted folder, sent as it is on disk to the frame that shows it.
 *
 * The page is the user's file but not the app's code: it runs with an opaque origin and no
 * network. The header repeats the frame's sandbox so the same URL opened anywhere else is
 * confined the same way.
 */
internal object DesktopSourceHtml {
    const val ROUTE = "/card-source/html/"

    const val POLICY = "sandbox allow-scripts; default-src 'none'; " +
        "script-src 'unsafe-inline' 'unsafe-eval' data: blob:; style-src 'unsafe-inline'; " +
        "img-src data: blob:; media-src data: blob:; font-src data:; connect-src data: blob:; " +
        "worker-src blob:; form-action 'none'; base-uri 'none'; webrtc 'block'"

    // Appended, not prepended: anything ahead of the doctype would put the page in quirks mode.
    // A followed link would replace the page inside the frame; the app is asked to open it instead.
    const val LINKS = "\n<script>addEventListener('click',function(e){" +
        "var a=e.target&&e.target.closest&&e.target.closest('a[href],area[href]');if(!a)return;" +
        "var h=a.getAttribute('href')||'';if(h.charAt(0)==='#')return;e.preventDefault();" +
        "try{var u=new URL(h,document.baseURI);" +
        "if(/^https?:$/.test(u.protocol)&&u.host!==location.host)parent.postMessage({reductionSourceLink:u.href},'*')}catch(_){}" +
        "},true)</script>"

    fun serve(exchange: HttpExchange, file: File) {
        val headers = exchange.responseHeaders
        headers.set("Content-Type", "text/html")
        headers.set("Content-Security-Policy", POLICY)
        headers.set("X-Content-Type-Options", "nosniff")
        headers.set("X-DNS-Prefetch-Control", "off")
        headers.set("Referrer-Policy", "no-referrer")
        headers.set("Cache-Control", "no-store")
        // Streamed without a length: the file is never held in memory and may change size under us.
        exchange.sendResponseHeaders(200, 0)
        exchange.responseBody.use { output ->
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { it.copyTo(output, 1 shl 16) }
            output.write(LINKS.toByteArray(Charsets.UTF_8))
        }
    }
}
