package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.loading.plugin.Plugins

/** The plugins on this host's classpath. Hosts reach plugin code only through this. */
internal val installedPlugins: Plugins by lazy { Plugins.discover(Plugins::class.java.classLoader) }

/** The model vendors installed on this host. */
internal val installedModelPlugins: List<com.mindtravel.reduction.runtime.model.ModelPlugin>
    get() = installedPlugins.of(com.mindtravel.reduction.runtime.model.ModelPlugin::class.java)
