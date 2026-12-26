package com.vegaplay

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class VegaPlayPlugin : Plugin() {
    override fun load(context: Context) {
        // No registerExtractorAPI: the HLS master is unlocked inside loadLinks,
        // so there is no third-party embed host for an ExtractorApi to claim.
        registerMainAPI(VegaPlayProvider())
    }
}
