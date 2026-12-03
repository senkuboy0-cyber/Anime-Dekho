package com.haz

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.haz.settings.SettingsDialog

@CloudstreamPlugin
class HindiAnimesZonePlugin : Plugin() {
    override fun load(context: Context) {
        val provider = HindiAnimesZoneProvider()
        registerMainAPI(provider)

        // download server extractors (also invocable through loadExtractor by url)
        registerExtractorAPI(Gdflix())
        registerExtractorAPI(GdflixApex())
        registerExtractorAPI(GdflixHandle())
        registerExtractorAPI(Filepress())
        registerExtractorAPI(FilepressApex())
        registerExtractorAPI(Filebee())
        registerExtractorAPI(FilepressHandle())
        registerExtractorAPI(GDShare())
        registerExtractorAPI(GDShareApex())
        registerExtractorAPI(GDShareHandle())
        registerExtractorAPI(PixelDrain())
        registerExtractorAPI(PixelDrainApex())
        registerExtractorAPI(PixelDrainHandle())

        openSettings = { ctx ->
            SettingsDialog(ctx, provider.name, provider.mainUrl).show()
        }
    }
}
