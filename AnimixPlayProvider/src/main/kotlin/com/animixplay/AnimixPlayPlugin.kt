package com.animixplay

import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

// Entry point of the AnimixPlay plugin.
// Registers the main provider and the extractors used by its servers.
@CloudstreamPlugin
class AnimixPlayPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(AnimixPlayProvider())
        registerExtractorAPI(MegaVid())
        registerExtractorAPI(Hoshi())
        registerExtractorAPI(FastPlayer())
        registerExtractorAPI(MegaPlaySu())
        registerExtractorAPI(MegaPlay())
    }
}
