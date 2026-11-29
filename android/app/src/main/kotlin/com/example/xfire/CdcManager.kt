package com.example.xfire_configurator

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CdcManager(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper())
) {
    companion object {
        const val METHOD_CHANNEL = "xfire/cdc"
        const val EVENT_CHANNEL = "xfire/cdc_rx"

        private const val STM32_VID = 0x0483
        private const val STM32_CDC_PID = 0x5740

        private const val CDC_SET_CONTROL_LINE_STATE = 0x22
        private const val REQ_TYPE_CDC_OUT = 0x21 // Host->Device | Class | Interface
    }

    private val permissionAction: String
        get() = "${activity.packageName}.USB_CDC_PERMISSION"

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var rxExecutor = Executors.newSingleThreadExecutor()
    private val rxRunning = AtomicBoolean(false)
    private val sessionCounter = AtomicInteger(0)

    private var methodChannel: MethodChannel? = null
    private var eventChannel: EventChannel? = null
    private var eventSink: EventChannel.EventSink? = null

    private var connection: UsbDeviceConnection? = null
    private var ctrlInterface: UsbInterface? = null
    private var dataInterface: UsbInterface? = null
    private var epIn: UsbEndpoint? = null
    private var epOut: UsbEndpoint? = null
    private var activeDeviceId: Int? = null

    private var pendingPermissionResult: MethodChannel.Result? = null
    private var permissionReceiver: BroadcastReceiver? = null
    private var permissionTimeoutRunnable: Runnable? = null

    fun attach(flutterEngine: FlutterEngine) {
        methodChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, METHOD_CHANNEL)
        methodChannel?.setMethodCallHandler { call, result ->
            when (call.method) {
                "findCdcDevice" -> handleFindCdcDevice(result)
                "listAllUsbDevices" -> handleListAllUsbDevices(result)
                "requestCdcPermission" -> handleRequestCdcPermission(result)
                "openCdc" -> {
                    val args = call.arguments as? Map<*, *>
                    val dtr = (args?.get("dtr") as? Boolean) ?: true
                    handleOpenCdc(dtr, result)
                }
                "setDtr" -> {
                    val args = call.arguments as? Map<*, *>
                    val enabled = (args?.get("enabled") as? Boolean) ?: true
                    handleSetDtr(enabled, result)
                }
                "writeCdc" -> {
                    val args = call.arguments as? Map<*, *>
                    val data = when (val raw = args?.get("data")) {
                        is ByteArray -> raw
                        is List<*> -> raw.mapNotNull { (it as? Number)?.toInt()?.toByte() }.toByteArray()
                        is String -> raw.toByteArray(Charsets.UTF_8)
                        else -> null
                    }
                    if (data == null || data.isEmpty()) {
                        result.error("INVALID_ARGS", "Пустые данные для отправки по CDC", null)
                    } else {
                        handleWriteCdc(data, result)
                    }
                }
                "closeCdc" -> handleCloseCdc(result)
                else -> result.notImplemented()
            }
        }

        eventChannel = EventChannel(flutterEngine.dartExecutor.binaryMessenger, EVENT_CHANNEL)
        eventChannel?.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                eventSink = events
            }

            override fun onCancel(arguments: Any?) {
                eventSink = null
            }
        })
    }

    fun closeNow() {
        closeInternal()
    }

    fun dispose() {
        cleanupPermissionReceiver()
        pendingPermissionResult = null
        closeInternal()
        methodChannel?.setMethodCallHandler(null)
        methodChannel = null
        eventChannel?.setStreamHandler(null)
        eventChannel = null
        ioExecutor.shutdownNow()
        try {
            rxExecutor.shutdownNow()
        } catch (_: Exception) {
        }
    }

    private fun postRxBytes(bytes: ByteArray) {
        val copy = bytes.copyOf()
        mainHandler.post {
            eventSink?.success(copy)
        }
    }

    private fun getUsbManager(): UsbManager =
        activity.getSystemService(Context.USB_SERVICE) as UsbManager

    private fun isDfuInterface(intf: UsbInterface): Boolean =
        intf.interfaceClass == UsbConstants.USB_CLASS_APP_SPEC && intf.interfaceSubclass == 0x01

    private fun extractBulkPair(intf: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (j in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(j)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
            }
        }
        return if (inEp != null && outEp != null) inEp to outEp else null
    }

    private fun findCdcBulkInterface(dev: UsbDevice): Pair<UsbInterface, Pair<UsbEndpoint, UsbEndpoint>>? {
        for (i in 0 until dev.interfaceCount) {
            val intf = dev.getInterface(i)
            if (!isDfuInterface(intf) && intf.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA) {
                val pair = extractBulkPair(intf)
                if (pair != null) return intf to pair
            }
        }
        for (i in 0 until dev.interfaceCount) {
            val intf = dev.getInterface(i)
            if (!isDfuInterface(intf)) {
                val pair = extractBulkPair(intf)
                if (pair != null) return intf to pair
            }
        }
        return null
    }

    private fun findStm32CdcDevice(usbManager: UsbManager): UsbDevice? {
        val list = usbManager.deviceList.values
        list.firstOrNull { dev ->
            dev.vendorId == STM32_VID && dev.productId == STM32_CDC_PID && findCdcBulkInterface(dev) != null
        }?.let { return it }

        list.firstOrNull { dev ->
            for (i in 0 until dev.interfaceCount) {
                val intf = dev.getInterface(i)
                if (!isDfuInterface(intf) &&
                    intf.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA &&
                    extractBulkPair(intf) != null
                ) {
                    return@firstOrNull true
                }
            }
            false
        }?.let { return it }

        list.firstOrNull { dev ->
            dev.vendorId == STM32_VID && findCdcBulkInterface(dev) != null
        }?.let { return it }

        return list.firstOrNull { dev -> findCdcBulkInterface(dev) != null }
    }

    private fun deviceToMap(usbManager: UsbManager, dev: UsbDevice): Map<String, Any?> {
        val classes = mutableListOf<Int>()
        for (i in 0 until dev.interfaceCount) {
            classes.add(dev.getInterface(i).interfaceClass)
        }
        return mapOf(
            "deviceId" to dev.deviceId,
            "deviceName" to dev.deviceName,
            "productName" to (dev.productName ?: "USB Device"),
            "manufacturerName" to (dev.manufacturerName ?: ""),
            "vendorId" to dev.vendorId,
            "productId" to dev.productId,
            "interfaceCount" to dev.interfaceCount,
            "interfaceClasses" to classes,
            "hasBulkPair" to (findCdcBulkInterface(dev) != null),
            "hasPermission" to usbManager.hasPermission(dev),
            "isOpen" to (connection != null && activeDeviceId == dev.deviceId)
        )
    }

    private fun handleFindCdcDevice(result: MethodChannel.Result) {
        ioExecutor.execute {
            try {
                val usbManager = getUsbManager()
                val dev = findStm32CdcDevice(usbManager)
                val map = dev?.let { deviceToMap(usbManager, it) }
                mainHandler.post { result.success(map) }
            } catch (e: Exception) {
                mainHandler.post {
                    result.error("CDC_FIND_ERROR", "Ошибка поиска CDC устройства: ${e.message}", null)
                }
            }
        }
    }

    private fun handleListAllUsbDevices(result: MethodChannel.Result) {
        ioExecutor.execute {
            try {
                val usbManager = getUsbManager()
                val items = usbManager.deviceList.values.map { deviceToMap(usbManager, it) }
                mainHandler.post { result.success(items) }
            } catch (e: Exception) {
                mainHandler.post {
                    result.error("USB_LIST_ERROR", "Ошибка списка USB устройств: ${e.message}", null)
                }
            }
        }
    }

    private fun cleanupPermissionReceiver() {
        permissionTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        permissionTimeoutRunnable = null
        permissionReceiver?.let {
            try {
                activity.unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        permissionReceiver = null
    }

    @Suppress("DEPRECATION")
    private fun extractDeviceFromIntent(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    private fun handleRequestCdcPermission(result: MethodChannel.Result) {
        mainHandler.post {
            val usbManager = getUsbManager()
            val dev = findStm32CdcDevice(usbManager)
            if (dev == null) {
                result.success(false)
                return@post
            }
            if (usbManager.hasPermission(dev)) {
                result.success(true)
                return@post
            }
            if (pendingPermissionResult != null) {
                result.error("PERMISSION_BUSY", "Запрос USB-разрешения CDC уже выполняется", null)
                return@post
            }

            pendingPermissionResult = result
            cleanupPermissionReceiver()

            val actionName = permissionAction
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != actionName) return
                    val mgr = getUsbManager()
                    val intentDev = extractDeviceFromIntent(intent)
                    val freshDev = findStm32CdcDevice(mgr) ?: intentDev
                    val grantedExtra = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val grantedNow = grantedExtra ||
                        (intentDev != null && mgr.hasPermission(intentDev)) ||
                        (freshDev != null && mgr.hasPermission(freshDev))

                    cleanupPermissionReceiver()
                    val pending = pendingPermissionResult
                    pendingPermissionResult = null
                    pending?.success(grantedNow)
                }
            }
            permissionReceiver = receiver

            val filter = IntentFilter(actionName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                activity.registerReceiver(receiver, filter)
            }

            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val intent = Intent(actionName).apply {
                setPackage(activity.packageName)
            }
            val pendingIntent = PendingIntent.getBroadcast(activity, 102, intent, flags)

            val timeoutRunnable = Runnable {
                val mgr = getUsbManager()
                val freshDev = findStm32CdcDevice(mgr)
                val grantedNow = freshDev != null && mgr.hasPermission(freshDev)
                cleanupPermissionReceiver()
                val pending = pendingPermissionResult
                pendingPermissionResult = null
                pending?.success(grantedNow)
            }
            permissionTimeoutRunnable = timeoutRunnable
            mainHandler.postDelayed(timeoutRunnable, 30_000L)

            usbManager.requestPermission(dev, pendingIntent)
        }
    }

    private fun handleOpenCdc(dtr: Boolean, result: MethodChannel.Result) {
        ioExecutor.execute {
            try {
                closeInternal()
                Thread.sleep(200)

                val usbManager = getUsbManager()
                var lastErr: Exception? = null
                var opened = false

                for (attempt in 1..8) {
                    try {
                        val dev = findStm32CdcDevice(usbManager)
                            ?: throw IllegalStateException("CDC устройство не найдено на шине USB")

                        if (!usbManager.hasPermission(dev)) {
                            throw SecurityException("Нет USB-разрешения для устройства ${dev.deviceName}")
                        }

                        var commIntf: UsbInterface? = null
                        for (i in 0 until dev.interfaceCount) {
                            val intf = dev.getInterface(i)
                            if (!isDfuInterface(intf) &&
                                intf.interfaceClass == UsbConstants.USB_CLASS_COMM &&
                                commIntf == null
                            ) {
                                commIntf = intf
                            }
                        }

                        val bulkPair = findCdcBulkInterface(dev)
                            ?: throw IllegalStateException("Не найдены Bulk IN/OUT эндпоинты CDC")

                        val targetBulk = bulkPair.first
                        val inEp = bulkPair.second.first
                        val outEp = bulkPair.second.second

                        val conn = usbManager.openDevice(dev)
                            ?: throw IllegalStateException("Не удалось открыть UsbDeviceConnection")

                        if (commIntf != null && commIntf.id != targetBulk.id) {
                            try {
                                conn.claimInterface(commIntf, true)
                            } catch (_: Exception) {
                            }
                        }
                        if (!conn.claimInterface(targetBulk, true)) {
                            if (commIntf != null && commIntf.id != targetBulk.id) {
                                try {
                                    conn.releaseInterface(commIntf)
                                } catch (_: Exception) {
                                }
                            }
                            conn.close()
                            throw IllegalStateException("Не удалось захватить CDC интерфейс #${targetBulk.id}")
                        }

                        connection = conn
                        ctrlInterface = commIntf
                        dataInterface = targetBulk
                        epIn = inEp
                        epOut = outEp
                        activeDeviceId = dev.deviceId

                        try {
                            sendControlLineStateInternal(conn, commIntf?.id ?: targetBulk.id, dtr = dtr, rts = false)
                        } catch (_: Exception) {
                        }

                        val sessionId = sessionCounter.incrementAndGet()
                        startReadLoop(sessionId, conn, inEp)
                        opened = true
                        break
                    } catch (e: Exception) {
                        lastErr = e
                        closeInternal()
                        Thread.sleep(250)
                    }
                }

                if (!opened) {
                    throw lastErr ?: IllegalStateException("Не удалось открыть CDC соединение")
                }

                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                closeInternal()
                mainHandler.post {
                    result.error("CDC_OPEN_ERROR", e.message ?: e.javaClass.simpleName, null)
                }
            }
        }
    }

    private fun handleSetDtr(enabled: Boolean, result: MethodChannel.Result) {
        ioExecutor.execute {
            try {
                val conn = connection ?: throw IllegalStateException("CDC соединение не открыто")
                val ifaceId = ctrlInterface?.id ?: dataInterface?.id ?: 0
                sendControlLineStateInternal(conn, ifaceId, dtr = enabled, rts = false)
                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                mainHandler.post {
                    result.error("CDC_DTR_ERROR", e.message ?: e.javaClass.simpleName, null)
                }
            }
        }
    }

    private fun sendControlLineStateInternal(
        conn: UsbDeviceConnection,
        ifaceId: Int,
        dtr: Boolean,
        rts: Boolean
    ) {
        val value = (if (dtr) 0x0001 else 0x0000) or (if (rts) 0x0002 else 0x0000)
        val ret = conn.controlTransfer(
            REQ_TYPE_CDC_OUT,
            CDC_SET_CONTROL_LINE_STATE,
            value,
            ifaceId,
            null,
            0,
            1000
        )
        if (ret < 0) {
            throw IllegalStateException("Сбой SET_CONTROL_LINE_STATE (ret=$ret)")
        }
    }

    private fun handleWriteCdc(data: ByteArray, result: MethodChannel.Result) {
        ioExecutor.execute {
            try {
                val conn = connection ?: throw IllegalStateException("CDC соединение не открыто")
                val out = epOut ?: throw IllegalStateException("Bulk OUT эндпоинт не найден")
                val packetSize = out.maxPacketSize.takeIf { it > 0 } ?: 64
                var offset = 0
                while (offset < data.size) {
                    val len = minOf(packetSize, data.size - offset)
                    val written = conn.bulkTransfer(out, data, offset, len, 1000)
                    if (written < 0) {
                        throw IllegalStateException("Сбой записи в CDC Bulk OUT (ret=$written)")
                    }
                    if (written == 0) break
                    offset += written
                }
                mainHandler.post { result.success(offset) }
            } catch (e: Exception) {
                mainHandler.post {
                    result.error("CDC_WRITE_ERROR", e.message ?: e.javaClass.simpleName, null)
                }
            }
        }
    }

    private fun startReadLoop(sessionId: Int, conn: UsbDeviceConnection, inEp: UsbEndpoint) {
        rxRunning.set(true)
        rxExecutor.execute {
            val bufSize = inEp.maxPacketSize.takeIf { it > 0 } ?: 64
            val buf = ByteArray(bufSize)
            try {
                while (rxRunning.get() && sessionCounter.get() == sessionId) {
                    val read = try {
                        conn.bulkTransfer(inEp, buf, buf.size, 200)
                    } catch (_: Exception) {
                        -1
                    }
                    if (!rxRunning.get() || sessionCounter.get() != sessionId) break
                    if (read > 0) {
                        postRxBytes(buf.copyOfRange(0, read))
                    } else if (read < -1) {
                        break
                    }
                }
            } finally {
                if (sessionCounter.get() == sessionId) {
                    rxRunning.set(false)
                }
            }
        }
    }

    @Synchronized
    fun closeInternal() {
        sessionCounter.incrementAndGet()
        rxRunning.set(false)

        val oldRx = rxExecutor
        rxExecutor = Executors.newSingleThreadExecutor()
        oldRx.shutdown()
        try {
            oldRx.awaitTermination(350, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        val conn = connection
        val bulk = dataInterface
        val ctrl = ctrlInterface
        connection = null
        dataInterface = null
        ctrlInterface = null
        epIn = null
        epOut = null
        activeDeviceId = null

        if (conn != null) {
            try {
                if (bulk != null) conn.releaseInterface(bulk)
            } catch (_: Exception) {
            }
            try {
                if (ctrl != null && ctrl.id != bulk?.id) conn.releaseInterface(ctrl)
            } catch (_: Exception) {
            }
            try {
                conn.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleCloseCdc(result: MethodChannel.Result) {
        ioExecutor.execute {
            closeInternal()
            mainHandler.post { result.success(true) }
        }
    }
}
