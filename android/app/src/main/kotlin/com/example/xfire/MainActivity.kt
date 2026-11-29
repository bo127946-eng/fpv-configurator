package com.example.xfire_configurator

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    private var cdcManager: CdcManager? = null
    private var dfuManager: DfuManager? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val cdc = CdcManager(this)
        val dfu = DfuManager(
            activity = this,
            onBeforeDfuStart = { cdc.closeNow() }
        )
        cdc.attach(flutterEngine)
        dfu.attach(flutterEngine)
        cdcManager = cdc
        dfuManager = dfu
    }

    override fun onDestroy() {
        dfuManager?.dispose()
        cdcManager?.dispose()
        dfuManager = null
        cdcManager = null
        super.onDestroy()
    }
}
