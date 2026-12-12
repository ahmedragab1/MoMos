package com.dramacafe

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class DramaCafePlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(DramaCafeProvider())
    }
}
