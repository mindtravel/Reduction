package com.mindtravel.reduction.runtime.loading.plugin

/** A plugin whose constructor count proves the shared host discovers the classpath once. */
class CountingPlugin : Plugin {
    override val id = "counting-fixture"
    override val kind = PluginKind.SKIN

    init {
        constructions += 1
    }

    companion object {
        @Volatile var constructions = 0
            private set
    }
}
