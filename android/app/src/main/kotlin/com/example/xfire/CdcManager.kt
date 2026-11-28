package com.example.xfire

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
import java.util.concurrent.atomic.AtomicBoolean

class CdcManager(
    private val activity: Activity,
    private val mainHandler: Handler = Handler(Looper.getMainLooper())
) {
    companion object {
        const val METHOD_CHANNEL = "xfire/cdc"
        const val EVENT_CHANNEL = "xfire/cdc_rx"
        private const val ACTION_USB_PERMISSION = "com.example.xfire.USB_CDC_PERMISSION"

        private const val STM32_VID = 0x0483
        private const val STM32_CDC_PID = 0x5740

        private const val CDC_SET_CONTROL_LINE_STATE = 0x22
        private const val CDC_SET_LINE_CODING = 0x20
        private const val REQ_TYPE_CDC_OUT = 0x21 // Host->Device | Class | Interface
    }

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val rxExecutor = Executors.newSingleThreadExecutor()
    private val rxRunning = AtomicBoolean(false)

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

    fun dispose() {
        cleanupPermissionReceiver()
        pendingPermissionResult = null
        closeInternal()
        methodChannel?.setMethodCallHandler(null)
        methodChannel = null
        eventChannel?.setStreamHandler(null)
        eventChannel = null
        ioExecutor.shutdownNow()
        rxExecutor.shutdownNow()
    }

    private fun postRxBytes(bytes: ByteArray) {
        val copy = bytes.copyOf()
        mainHandler.post {
            eventSink?.success(copy)
        }
    }

    private fun getUsbManager(): UsbManager =
        activity.getSystemService(Context.USB_SERVICE) as UsbManager

    private fun findStm32CdcDevice(usbManager: UsbManager): UsbDevice? {
        val list = usbManager.deviceList.values
        list.firstOrNull { it.vendorId == STM32_VID && it.productId == STM32_CDC_PID }?.let {
            return it
        }
        return list.firstOrNull { dev ->
            var hasCdcData = false
            for (i in 0 until dev.interfaceCount) {
                val intf = dev.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA) {
                    hasCdcData = true
                    break
                }
            }
            hasCdcData
        }
    }

    private fun handleFindCdcDevice(result: MethodChannel.Result) {
        ioExecutor.execute {
            try {
                val usbManager = getUsbManager()
                val dev = findStm32CdcDevice(usbManager)
                val map = dev?.let {
                    mapOf(
                        "deviceId" to it.deviceId,
                        "deviceName" to it.deviceName,
                        "productName" to (it.productName ?: "STM32 CDC"),
                        "vendorId" to it.vendorId,
                        "productId" to it.productId,
                        "hasPermission" to usbManager.hasPermission(it),
                        "isOpen" to (connection != null && activeDeviceId == it.deviceId)
                    )
                }
                mainHandler.post { result.success(map) }
            } catch (e: Exception) {
                mainHandler.post {
                    result.error("CDC_FIND_ERROR", "Ошибка поиска CDC устройства: ${e.message}", null)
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

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_USB_PERMISSION) return
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    cleanupPermissionReceiver()
                    val pending = pendingPermissionResult
                    pendingPermissionResult = null
                    pending?.success(granted)
                }
            }
            permissionReceiver = receiver

            val filter = IntentFilter(ACTION_USB_PERMISSION)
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
            val intent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(activity.packageName)
            }
            val pendingIntent = PendingIntent.getBroadcast(activity, 1, intent, flags)

            val timeoutRunnable = Runnable {
                val grantedNow = getUsbManager().hasPermission(dev)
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
                val usbManager = getUsbManager()
                val dev = findStm32CdcDevice(usbManager)
                    ?: throw IllegalStateException("CDC устройство (0483:5740) не найдено")

                if (!usbManager.hasPermission(dev)) {
                    throw SecurityException("Нет USB-разрешения для CDC устройства")
                }

                var commIntf: UsbInterface? = null
                var bulkIntf: UsbInterface? = null
                for (i in 0 until dev.interfaceCount) {
                    val intf = dev.getInterface(i)
                    if (intf.interfaceClass == UsbConstants.USB_CLASS_COMM && commIntf == null) {
                        commIntf = intf
                    } else if (intf.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA && bulkIntf == null) {
                        bulkIntf = intf
                    }
                }

                val targetBulk = bulkIntf ?: throw IllegalStateException("CDC Data интерфейс не найден")
                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                for (j in 0 until targetBulk.endpointCount) {
                    val ep = targetBulk.getEndpoint(j)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                        if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
                    }
                }
                if (inEp == null || outEp == null) {
                    throw IllegalStateException("Не найдены Bulk IN/OUT эндпоинты CDC")
                }

                val conn = usbManager.openDevice(dev)
                    ?: throw IllegalStateException("Не удалось открыть UsbDeviceConnection")

                if (commIntf != null) {
                    conn.claimInterface(commIntf, true)
                }
                if (!conn.claimInterface(targetBulk, true)) {
                    if (commIntf != null) conn.releaseInterface(commIntf)
                    conn.close()
                    throw IllegalStateException("Не удалось захватить CDC Data интерфейс #${targetBulk.id}")
                }

                connection = conn
                ctrlInterface = commIntf
                dataInterface = targetBulk
                epIn = inEp
                epOut = outEp
                activeDeviceId = dev.deviceId

                sendControlLineStateInternal(conn, commIntf?.id ?: 0, dtr = dtr, rts = false)
                startReadLoop()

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
                val ifaceId = ctrlInterface?.id ?: 0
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
                var offset = 0
                while (offset < data.size) {
                    val len = minOf(64, data.size - offset)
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

    private fun startReadLoop() {
        rxRunning.set(true)
        rxExecutor.execute {
            val buf = ByteArray(64)
            while (rxRunning.get()) {
                val conn = connection
                val inEp = epIn
                if (conn == null || inEp == null) break
                val read = try {
                    conn.bulkTransfer(inEp, buf, buf.size, 200)
                } catch (_: Exception) {
                    -1
                }
                if (read > 0) {
                    postRxBytes(buf.copyOfRange(0, read))
                } else if (read < -1) {
                    break
                }
            }
            rxRunning.set(false)
        }
    }

    private fun closeInternal() {
        rxRunning.set(false)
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
                if (ctrl != null) conn.releaseInterface(ctrl)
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
