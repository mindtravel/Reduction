package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.loading.plugin.Plugins

/** The one plugin host on this desktop. Hosts reach plugin code only through it. */
internal val pluginHost: PluginHost by lazy { PluginHost.of(PluginHost::class.java.classLoader) }

/** The registry view used by callers that only need to address a plugin by kind and id. */
internal val installedPlugins: Plugins get() = pluginHost.plugins

/** The model vendors installed on this host. */
internal val installedModelPlugins: List<com.mindtravel.reduction.runtime.model.ModelPlugin>
    get() = pluginHost.all(com.mindtravel.reduction.runtime.model.ModelPlugin::class.java)
