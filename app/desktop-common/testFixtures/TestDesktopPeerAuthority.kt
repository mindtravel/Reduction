package com.mindtravel.reduction.app.desktopcommon.host

/** The one peer-authority double: it names [peer] for every operation, null by default. */
open class TestDesktopPeerAuthority(private val peer: String? = null) : DesktopPeerAuthority {
    override fun current(): String? = peer
    override fun <T> withCurrent(action: (String?) -> T): T = action(peer)
}
