package com.mindtravel.reduction.app.desktopcommon.host

/** The paired device a desktop operation is currently authorized for. */
interface DesktopPeerAuthority {
    fun current(): String?
    fun <T> withCurrent(action: (String?) -> T): T
}
