package com.example.xfire_configurator // замените на ваш реальный package name при необходимости

import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    private var cdcManager: CdcManager? = null
    private var dfuManager: DfuManager? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val cdc = CdcManager(applicationContext)
        val dfu = DfuManager(applicationContext)
        cdc.attach(flutterEngine.dartExecutor.binaryMessenger)
        dfu.attach(flutterEngine.dartExecutor.binaryMessenger)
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
