package com.donghualand.extension

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DonghuaLandPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DonghuaLandProvider())
        openSettings = { ctx ->
            EngineSetup.show(
                context = ctx,
                setupPacks = listOf(
                    "kokoro-82m-litert-cpu",
                    "opus-mt-zh-en",
                ),
            )
        }
    }
}
