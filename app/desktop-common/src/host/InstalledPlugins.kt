package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.loading.plugin.Plugins

/** The one plugin host on this desktop. Hosts reach plugin code only through it. */
val pluginHost: PluginHost by lazy { PluginHost.shared() }

/** The registry view used by callers that only need to address a plugin by kind and id. */
val installedPlugins: Plugins get() = pluginHost.plugins

/** The model vendors installed on this host. */
val installedModelPlugins: List<com.mindtravel.reduction.runtime.model.ModelPlugin>
    get() = pluginHost.all(com.mindtravel.reduction.runtime.model.ModelPlugin::class.java)

/** The subscription-backed local programs installed on this host. */
val installedSubscriptionModelPlugins: List<com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin>
    get() = pluginHost.all(com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin::class.java)
