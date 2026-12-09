package com.mindtravel.reduction.plugin.standard.settings.account

/** Routes both relay clients forward unchanged to the fixed account service. */
internal val relayRoutes = setOf("health", "join", "exchange", "parts", "control")
