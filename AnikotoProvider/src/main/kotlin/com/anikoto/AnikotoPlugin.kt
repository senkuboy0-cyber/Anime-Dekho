package com.anikoto

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

// Entry point of the Anikoto plugin.
// Registers the main provider and the two extractors used by its servers.
@CloudstreamPlugin
class AnikotoPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(AnikotoProvider())
        registerExtractorAPI(MegaPlay())
        registerExtractorAPI(VidTube())
    }
}
