package com.donghualand.extension

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class DonghuaLandPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DonghuaLandProvider())
    }
}
