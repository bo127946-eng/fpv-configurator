package com.example.xfire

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
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : FlutterActivity(), EventChannel.StreamHandler {
    companion object {
        private const val DFU_CHANNEL = "xfire/dfu"
        private const val HID_METHOD_CHANNEL = "xfire/hid"
        private const val HID_EVENT_CHANNEL = "xfire/hid_rx"

        private const val ACTION_DFU_PERMISSION = "com.example.xfire.USB_DFU_PERMISSION"
        private const val ACTION_HID_PERMISSION = "com.example.xfire.USB_HID_PERMISSION"

        private const val STM32_VID = 0x0483
        private const val STM32_DFU_PID = 0xDF11

        private const val XFIRE_VID = 0x1209
        private const val XFIRE_PID = 0xAF11
        private const val HID_REPORT_SIZE = 64

        private const val USB_DIR_OUT = 0x00
        private const val USB_DIR_IN = 0x80
        private const val USB_TYPE_CLASS = 0x20
        private const val USB_RECIP_INTERFACE = 0x01

        private const val REQ_DETACH: Byte = 0x00
        private const val REQ_DNLOAD: Byte = 0x01
        private const val REQ_GETSTATUS: Byte = 0x03
        private const val REQ_CLRSTATUS: Byte = 0x04

        private const val STATE_APP_IDLE = 0
        private const val STATE_DFU_DNBUSY = 4
        private const val STATE_DFU_MANIFEST_SYNC = 6
        private const val STATE_DFU_MANIFEST = 7
        private const val STATE_DFU_ERROR = 10

        private const val FLASH_START_ADDR = 0x08000000
        private const val DFU_XFER_SIZE = 2048
    }

    private data class DfuStatus(
        val status: Int,
        val pollTimeoutMs: Int,
        val state: Int,
        val iString: Int
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val dfuExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val hidIoExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val hidReadExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var dfuChannel: MethodChannel? = null
    private var hidMethodChannel: MethodChannel? = null
    private var hidEventChannel: EventChannel? = null
    private var hidEventSink: EventChannel.EventSink? = null

    private var pendingPermissionResult: MethodChannel.Result? = null
    private var permissionReceiver: BroadcastReceiver? = null
    private var permissionTimeoutRunnable: Runnable? = null

    @Volatile
    private var hidConnection: UsbDeviceConnection? = null

    @Volatile
    private var hidClaimedInterface: UsbInterface? = null

    @Volatile
    private var hidEpIn: UsbEndpoint? = null

    @Volatile
    private var hidEpOut: UsbEndpoint? = null

    private val hidReadingActive = AtomicBoolean(false)

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger

        dfuChannel = MethodChannel(messenger, DFU_CHANNEL).also { ch ->
            ch.setMethodCallHandler { call, result ->
                when (call.method) {
                    "findDfuDevice" -> handleFindDfuDevice(result)
                    "diagDfu" -> handleDiagDfu(result)
                    "requestDfuPermission" -> handleRequestUsbPermission(
                        action = ACTION_DFU_PERMISSION,
                        deviceProvider = { mgr -> findStm32DfuDevice(mgr) },
                        onGranted = { postDfuProgress("USB permission granted", 0.06) },
                        result = result
                    )
                    "flashF411" -> {
                        val args = call.arguments as? Map<*, *>
                        val firmware = args?.get("firmware") as? ByteArray
                        val startAddress = (args?.get("startAddress") as? Number)?.toInt() ?: FLASH_START_ADDR
                        if (firmware == null || firmware.isEmpty()) {
                            result.error("INVALID_ARGS", "Empty firmware buffer", null)
                        } else {
                            handleFlashF411(firmware, startAddress, result)
                        }
                    }
                    else -> result.notImplemented()
                }
            }
        }

        hidMethodChannel = MethodChannel(messenger, HID_METHOD_CHANNEL).also { ch ->
            ch.setMethodCallHandler { call, result ->
                when (call.method) {
                    "findHidDevice" -> handleFindHidDevice(result)
                    "scanAllHid" -> handleScanAllHid(result)
                    "requestHidPermission" -> handleRequestUsbPermission(
                        action = ACTION_HID_PERMISSION,
                        deviceProvider = { mgr -> findXfireHidDevice(mgr) },
                        onGranted = {},
                        result = result
                    )
                    "connectHid" -> handleConnectHid(result)
                    "disconnectHid" -> handleDisconnectHid(result)
                    "sendReport" -> {
                        val args = call.arguments as? Map<*, *>
                        val data = args?.get("data") as? ByteArray
                        if (data == null || data.isEmpty()) {
                            result.error("INVALID_ARGS", "Empty HID report data", null)
                        } else {
                            handleSendReport(data, result)
                        }
                    }
                    else -> result.notImplemented()
                }
            }
        }

        hidEventChannel = EventChannel(messenger, HID_EVENT_CHANNEL).also { ch ->
            ch.setStreamHandler(this)
        }
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        hidEventSink = events
        startHidReadLoopIfReady()
    }

    override fun onCancel(arguments: Any?) {
        hidReadingActive.set(false)
        hidEventSink = null
    }

    private fun getUsbManager(): UsbManager =
        getSystemService(Context.USB_SERVICE) as UsbManager

    private fun postDfuProgress(status: String, progress: Double) {
        mainHandler.post {
            dfuChannel?.invokeMethod(
                "onDfuProgress",
                mapOf(
                    "status" to status,
                    "progress" to progress.coerceIn(0.0, 1.0)
                )
            )
        }
    }

    private fun findStm32DfuDevice(usbManager: UsbManager): UsbDevice? {
        val list = usbManager.deviceList.values
        list.firstOrNull { it.vendorId == STM32_VID && it.productId == STM32_DFU_PID }?.let {
            return it
        }
        return list.firstOrNull { dev ->
            var found = false
            var i = 0
            while (i in 0 until dev.interfaceCount) {
                val intf = dev.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_APP_SPEC &&
                    intf.interfaceSubclass == 0x01
                ) {
                    found = true
                    break
                }
                i++
            }
            found
        }
    }

    private fun findXfireHidDevice(usbManager: UsbManager): UsbDevice? {
        val list = usbManager.deviceList.values
        list.firstOrNull { it.vendorId == XFIRE_VID && it.productId == XFIRE_PID }?.let {
            return it
        }
        return list.firstOrNull { dev ->
            var found = false
            var i = 0
            while (i in 0 until dev.interfaceCount) {
                if (dev.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_HID) {
                    found = true
                    break
                }
                i++
            }
            found
        }
    }

    private fun isHidDevice(dev: UsbDevice): Boolean {
        var i = 0
        while (i in 0 until dev.interfaceCount) {
            if (dev.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_HID) {
                return true
            }
            i++
        }
        return false
    }

    private fun handleScanAllHid(result: MethodChannel.Result) {
        hidIoExecutor.execute {
            try {
                val usbManager = getUsbManager()
                val items = mutableListOf<String>()
                for (dev in usbManager.deviceList.values) {
                    val hidFlag = isHidDevice(dev)
                    val vidHex = "0x" + dev.vendorId.toString(16).uppercase()
                    val pidHex = "0x" + dev.productId.toString(16).uppercase()
                    val prod = dev.productName ?: "Unknown"
                    val perm = usbManager.hasPermission(dev)
                    val epSummary = buildEndpointSummary(dev)
                    items.add(
                        "id=${dev.deviceId} vid=$vidHex pid=$pidHex name=\"$prod\" hid=$hidFlag perm=$perm ep=[$epSummary]"
                    )
                }
                mainHandler.post { result.success(items) }
            } catch (e: Exception) {
                mainHandler.post {
                    result.error("HID_SCAN_ERROR", e.message ?: "HID scan failed", null)
                }
            }
        }
    }

    private fun buildEndpointSummary(dev: UsbDevice): String {
        val parts = mutableListOf<String>()
        var i = 0
        while (i in 0 until dev.interfaceCount) {
            val intf = dev.getInterface(i)
            var j = 0
            while (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                parts.add("if=${intf.id}:ep=${ep.address}:$dir:t=${ep.type}:mps=${ep.maxPacketSize}")
                j++
            }
            i++
        }
        return parts.joinToString("; ")
    }

    private fun handleDiagDfu(result: MethodChannel.Result) {
        dfuExecutor.execute {
            var conn: UsbDeviceConnection? = null
            var claimed: UsbInterface? = null
            try {
                val usbManager = getUsbManager()
                val dev = findStm32DfuDevice(usbManager)
                if (dev == null) {
                    mainHandler.post { result.success("DFU not found (VID 0x0483 PID 0xDF11)") }
                    return@execute
                }
                val perm = usbManager.hasPermission(dev)
                val vidHex = "0x" + dev.vendorId.toString(16).uppercase()
                val pidHex = "0x" + dev.productId.toString(16).uppercase()
                if (!perm) {
                    mainHandler.post {
                        result.success("DFU found id=${dev.deviceId} vid=$vidHex pid=$pidHex perm=false")
                    }
                    return@execute
                }

                var dfuIntf: UsbInterface? = null
                var i = 0
                while (i in 0 until dev.interfaceCount) {
                    val candidate = dev.getInterface(i)
                    if (candidate.interfaceClass == UsbConstants.USB_CLASS_APP_SPEC &&
                        candidate.interfaceSubclass == 0x01
                    ) {
                        dfuIntf = candidate
                        break
                    }
                    i++
                }
                val targetIntf = dfuIntf ?: dev.getInterface(0)
                conn = usbManager.openDevice(dev)
                if (conn == null) {
                    mainHandler.post {
                        result.success("DFU found id=${dev.deviceId} vid=$vidHex pid=$pidHex openDevice=null")
                    }
                    return@execute
                }
                val okClaim = conn.claimInterface(targetIntf, true)
                if (okClaim) {
                    claimed = targetIntf
                }
                val st = getDfuStatus(conn, targetIntf.id, timeoutMs = 1500)
                mainHandler.post {
                    result.success(
                        "DFU OK id=${dev.deviceId} vid=$vidHex pid=$pidHex if=${targetIntf.id} claimed=$okClaim status=${st.status} state=${st.state} poll=${st.pollTimeoutMs}ms"
                    )
                }
            } catch (e: Exception) {
                mainHandler.post {
                    result.success("DFU diag error: ${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                try {
                    if (conn != null && claimed != null) {
                        conn.releaseInterface(claimed)
                    }
                } catch (_: Exception) {
                }
                try {
                    conn?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleFindDfuDevice(result: MethodChannel.Result) {
        dfuExecutor.execute {
            try {
                val usbManager = getUsbManager()
                val dev = findStm32DfuDevice(usbManager)
                val map = dev?.let {
                    mapOf(
                        "deviceId" to it.deviceId,
                        "deviceName" to it.deviceName,
                        "productName" to (it.productName ?: "STM32F401 DFU"),
                        "vendorId" to it.vendorId,
                        "productId" to it.productId,
                        "hasPermission" to usbManager.hasPermission(it)
                    )
                }
                mainHandler.post { result.success(map) }
            } catch (e: Exception) {
                mainHandler.post {
                    result.error("FIND_ERROR", "DFU find error: ${e.message}", null)
                }
            }
        }
    }

    private fun handleFindHidDevice(result: MethodChannel.Result) {
        hidIoExecutor.execute {
            try {
                val usbManager = getUsbManager()
                val dev = findXfireHidDevice(usbManager)
                val map = dev?.let {
                    mapOf(
                        "deviceId" to it.deviceId,
                        "deviceName" to it.deviceName,
                        "productName" to (it.productName ?: "XFire"),
                        "serialNumber" to (it.serialNumber ?: ""),
                        "vendorId" to it.vendorId,
                        "productId" to it.productId,
                        "hasPermission" to usbManager.hasPermission(it),
                        "connected" to (hidConnection != null)
                    )
                }
                mainHandler.post { result.success(map) }
            } catch (e: Exception) {
                mainHandler.post {
                    result.error("FIND_ERROR", "HID find error: ${e.message}", null)
                }
            }
        }
    }

    private fun cleanupPermissionReceiver() {
        permissionTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        permissionTimeoutRunnable = null
        permissionReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        permissionReceiver = null
    }

    private fun handleRequestUsbPermission(
        action: String,
        deviceProvider: (UsbManager) -> UsbDevice?,
        onGranted: () -> Unit,
        result: MethodChannel.Result
    ) {
        mainHandler.post {
            val usbManager = getUsbManager()
            val dev = deviceProvider(usbManager)
            if (dev == null) {
                result.success(false)
                return@post
            }

            if (usbManager.hasPermission(dev)) {
                onGranted()
                result.success(true)
                return@post
            }

            if (pendingPermissionResult != null) {
                result.error("PERMISSION_BUSY", "USB permission request in progress", null)
                return@post
            }

            pendingPermissionResult = result
            cleanupPermissionReceiver()

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != action) return
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    cleanupPermissionReceiver()
                    val pending = pendingPermissionResult
                    pendingPermissionResult = null
                    if (granted) {
                        onGranted()
                    }
                    pending?.success(granted)
                }
            }
            permissionReceiver = receiver

            val filter = IntentFilter(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }

            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val intent = Intent(action).apply {
                setPackage(packageName)
            }
            val pendingIntent = PendingIntent.getBroadcast(this, 0, intent, flags)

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

    private fun handleFlashF411(firmware: ByteArray, startAddress: Int, result: MethodChannel.Result) {
        dfuExecutor.execute {
            var connection: UsbDeviceConnection? = null
            var claimedInterface: UsbInterface? = null
            try {
                val usbManager = getUsbManager()
                val device = findStm32DfuDevice(usbManager)
                    ?: throw IllegalStateException("STM32 DFU device not found")

                if (!usbManager.hasPermission(device)) {
                    throw SecurityException("No USB permission for DFU device")
                }

                postDfuProgress("Opening DFU connection...", 0.12)
                var dfuInterface: UsbInterface? = null
                var i = 0
                while (i in 0 until device.interfaceCount) {
                    val candidate = device.getInterface(i)
                    if (candidate.interfaceClass == UsbConstants.USB_CLASS_APP_SPEC &&
                        candidate.interfaceSubclass == 0x01
                    ) {
                        dfuInterface = candidate
                        break
                    }
                    i++
                }
                val targetInterface = dfuInterface ?: device.getInterface(0)
                    ?: throw IllegalStateException("DFU interface not found")

                val conn = usbManager.openDevice(device)
                    ?: throw IllegalStateException("Failed to open UsbDeviceConnection")
                connection = conn

                if (!conn.claimInterface(targetInterface, true)) {
                    throw IllegalStateException("Failed to claim DFU interface #${targetInterface.id}")
                }
                claimedInterface = targetInterface
                val interfaceId = targetInterface.id

                Thread.sleep(150)

                var status = getDfuStatus(conn, interfaceId, timeoutMs = 2000)
                if (status.state == STATE_DFU_ERROR) {
                    postDfuProgress("DFU_CLRSTATUS...", 0.14)
                    clearDfuStatus(conn, interfaceId)
                    Thread.sleep(100)
                    status = getDfuStatus(conn, interfaceId, timeoutMs = 2000)
                }
                if (status.state == STATE_APP_IDLE) {
                    postDfuProgress("DFU_DETACH...", 0.15)
                    detachApp(conn, interfaceId)
                    Thread.sleep(300)
                    getDfuStatus(conn, interfaceId, timeoutMs = 2000)
                }

                val sectorsToErase = getF411SectorsForRange(startAddress, firmware.size)
                val totalSectors = if (sectorsToErase.isEmpty()) 1 else sectorsToErase.size

                var idx = 0
                while (idx in 0 until sectorsToErase.size) {
                    val sectorAddr = sectorsToErase[idx]
                    val eraseProgress = 0.16 + (0.24 * (idx.toDouble() / totalSectors.toDouble()))
                    val addrHex = "0x" + sectorAddr.toUInt().toString(16).uppercase()
                    postDfuProgress(
                        "DFU_ERASE sector $addrHex (${idx + 1} of $totalSectors)",
                        eraseProgress
                    )
                    eraseSector(conn, interfaceId, sectorAddr)
                    waitUntilDfuReady(conn, interfaceId, extraWaitMs = 900, maxWaitMs = 8000)
                    idx++
                }

                val startHex = "0x" + startAddress.toUInt().toString(16).uppercase()
                postDfuProgress("DFU_DNLOAD set address $startHex", 0.41)
                setAddressPointer(conn, interfaceId, startAddress)
                waitUntilDfuReady(conn, interfaceId, extraWaitMs = 60, maxWaitMs = 3000)

                val rawBlocks = (firmware.size + DFU_XFER_SIZE - 1) / DFU_XFER_SIZE
                val totalBlocks = if (rawBlocks <= 0) 1 else rawBlocks
                var offset = 0
                var blockIndex = 0
                while (offset < firmware.size) {
                    val rem = firmware.size - offset
                    val chunkSize = if (DFU_XFER_SIZE < rem) DFU_XFER_SIZE else rem
                    val chunk = firmware.copyOfRange(offset, offset + chunkSize)
                    val wBlockNum = blockIndex + 2

                    val writeProgress = 0.42 + (0.50 * ((blockIndex + 1).toDouble() / totalBlocks.toDouble()))
                    postDfuProgress(
                        "DFU_DNLOAD block ${blockIndex + 1} of $totalBlocks ($chunkSize B)",
                        writeProgress
                    )

                    dnloadBlock(conn, interfaceId, wBlockNum, chunk)
                    waitUntilDfuReady(conn, interfaceId, extraWaitMs = 60, maxWaitMs = 4000)

                    offset += chunkSize
                    blockIndex++
                }

                postDfuProgress("DFU_MANIFEST finalize...", 0.94)
                dnloadBlock(conn, interfaceId, 2, ByteArray(0))
                try {
                    getDfuStatus(conn, interfaceId, timeoutMs = 2000)
                } catch (_: Exception) {
                }

                postDfuProgress("DFU_MANIFEST reboot...", 0.98)
                try {
                    Thread.sleep(250)
                } catch (_: Exception) {
                }

                postDfuProgress("fc401.bin flash complete", 1.0)
                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                postDfuProgress("DFU error: $msg", 0.0)
                mainHandler.post {
                    result.error("DFU_ERROR", msg, null)
                }
            } finally {
                try {
                    if (connection != null && claimedInterface != null) {
                        connection.releaseInterface(claimedInterface)
                    }
                } catch (_: Exception) {
                }
                try {
                    connection?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun getF411SectorsForRange(startAddr: Int, length: Int): List<Int> {
        val effLen = if (length <= 0) 1L else length.toLong()
        val endAddr = startAddr.toLong() + effLen - 1L
        val sStart = startAddr.toLong()
        val ranges = listOf(
            Pair(0x08000000L, 0x08003FFFL),
            Pair(0x08004000L, 0x08007FFFL),
            Pair(0x08008000L, 0x0800BFFFL),
            Pair(0x0800C000L, 0x0800FFFFL),
            Pair(0x08010000L, 0x0801FFFFL),
            Pair(0x08020000L, 0x0803FFFFL),
            Pair(0x08040000L, 0x0805FFFFL),
            Pair(0x08060000L, 0x0807FFFFL)
        )
        val matched = mutableListOf<Int>()
        for (pair in ranges) {
            if (endAddr >= pair.first && sStart <= pair.second) {
                matched.add(pair.first.toInt())
            }
        }
        return if (matched.isEmpty()) listOf(0x08000000) else matched
    }

    private fun detachApp(conn: UsbDeviceConnection, interfaceId: Int) {
        val sent = conn.controlTransfer(
            USB_DIR_OUT or USB_TYPE_CLASS or USB_RECIP_INTERFACE,
            REQ_DETACH.toInt(),
            0,
            interfaceId,
            null,
            0,
            1000
        )
        if (sent < 0) throw IllegalStateException("DFU_DETACH failed ($sent)")
    }

    private fun clearDfuStatus(conn: UsbDeviceConnection, interfaceId: Int) {
        val sent = conn.controlTransfer(
            USB_DIR_OUT or USB_TYPE_CLASS or USB_RECIP_INTERFACE,
            REQ_CLRSTATUS.toInt(),
            0,
            interfaceId,
            null,
            0,
            1000
        )
        if (sent < 0) throw IllegalStateException("DFU_CLRSTATUS failed ($sent)")
    }

    private fun getDfuStatus(conn: UsbDeviceConnection, interfaceId: Int, timeoutMs: Int = 1500): DfuStatus {
        val buf = ByteArray(6)
        val read = conn.controlTransfer(
            USB_DIR_IN or USB_TYPE_CLASS or USB_RECIP_INTERFACE,
            REQ_GETSTATUS.toInt(),
            0,
            interfaceId,
            buf,
            buf.size,
            timeoutMs
        )
        if (read < 6) {
            throw IllegalStateException("DFU_GETSTATUS failed (read $read bytes)")
        }
        val bStatus = buf[0].toInt() and 0xFF
        val pollTimeout = ((buf[1].toInt() and 0xFF)) or
            ((buf[2].toInt() and 0xFF) shl 8) or
            ((buf[3].toInt() and 0xFF) shl 16)
        val bState = buf[4].toInt() and 0xFF
        val iString = buf[5].toInt() and 0xFF
        return DfuStatus(bStatus, pollTimeout, bState, iString)
    }

    private fun eraseSector(conn: UsbDeviceConnection, interfaceId: Int, sectorAddr: Int) {
        val cmd = ByteArray(5)
        cmd[0] = 0x41.toByte()
        val addrBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sectorAddr).array()
        System.arraycopy(addrBuf, 0, cmd, 1, 4)
        dnloadBlock(conn, interfaceId, 0, cmd)
    }

    private fun setAddressPointer(conn: UsbDeviceConnection, interfaceId: Int, address: Int) {
        val cmd = ByteArray(5)
        cmd[0] = 0x21.toByte()
        val addrBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(address).array()
        System.arraycopy(addrBuf, 0, cmd, 1, 4)
        dnloadBlock(conn, interfaceId, 0, cmd)
    }

    private fun dnloadBlock(conn: UsbDeviceConnection, interfaceId: Int, wBlockNum: Int, data: ByteArray) {
        val sent = conn.controlTransfer(
            USB_DIR_OUT or USB_TYPE_CLASS or USB_RECIP_INTERFACE,
            REQ_DNLOAD.toInt(),
            wBlockNum,
            interfaceId,
            if (data.isEmpty()) null else data,
            data.size,
            3000
        )
        if (sent < 0) {
            throw IllegalStateException("DFU_DNLOAD failed (wBlockNum=$wBlockNum, ret=$sent)")
        }
    }

    private fun waitUntilDfuReady(
        conn: UsbDeviceConnection,
        interfaceId: Int,
        extraWaitMs: Long = 50L,
        maxWaitMs: Long = 6000L
    ) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var lastStatus: DfuStatus? = null

        while (System.currentTimeMillis() < deadline) {
            val st = getDfuStatus(conn, interfaceId, timeoutMs = 2000)
            lastStatus = st

            if (st.state == STATE_DFU_ERROR) {
                try {
                    clearDfuStatus(conn, interfaceId)
                } catch (_: Exception) {
                }
                val stHex = "0x" + st.status.toString(16)
                throw IllegalStateException("DFU controller error (status=$stHex)")
            }

            if (st.state != STATE_DFU_DNBUSY && st.state != STATE_DFU_MANIFEST_SYNC && st.state != STATE_DFU_MANIFEST) {
                if (extraWaitMs > 0) {
                    Thread.sleep(extraWaitMs)
                }
                return
            }

            val rawPoll = st.pollTimeoutMs.toLong()
            val clampedPoll = if (rawPoll < 25L) 25L else if (rawPoll > 250L) 250L else rawPoll
            val rem = deadline - System.currentTimeMillis()
            val remaining = if (rem < 0L) 0L else rem
            if (remaining <= 0L) break
            val sleepMs = if (clampedPoll < remaining) clampedPoll else remaining
            Thread.sleep(sleepMs)
        }

        throw IllegalStateException(
            "DFU ready timeout (state=${lastStatus?.state}, status=${lastStatus?.status}, poll=${lastStatus?.pollTimeoutMs}ms)"
        )
    }

    private fun handleConnectHid(result: MethodChannel.Result) {
        hidIoExecutor.execute {
            try {
                closeHidConnectionLocked()
                val usbManager = getUsbManager()
                val device = findXfireHidDevice(usbManager)
                    ?: throw IllegalStateException("XFire HID device not found")

                if (!usbManager.hasPermission(device)) {
                    throw SecurityException("No USB permission for XFire HID")
                }

                var hidIntf: UsbInterface? = null
                var i = 0
                while (i in 0 until device.interfaceCount) {
                    val candidate = device.getInterface(i)
                    if (candidate.interfaceClass == UsbConstants.USB_CLASS_HID) {
                        hidIntf = candidate
                        break
                    }
                    i++
                }
                val targetIntf = hidIntf ?: device.getInterface(0)
                    ?: throw IllegalStateException("HID interface not found")

                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                var j = 0
                while (j in 0 until targetIntf.endpointCount) {
                    val ep = targetIntf.getEndpoint(j)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT) {
                        if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) {
                            inEp = ep
                        } else if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) {
                            outEp = ep
                        }
                    }
                    j++
                }
                if (inEp == null || outEp == null) {
                    throw IllegalStateException("Interrupt IN or OUT endpoint not found")
                }

                val conn = usbManager.openDevice(device)
                    ?: throw IllegalStateException("Failed to open UsbDeviceConnection")

                if (!conn.claimInterface(targetIntf, true)) {
                    conn.close()
                    throw IllegalStateException("Failed to claim HID interface #${targetIntf.id}")
                }

                hidConnection = conn
                hidClaimedInterface = targetIntf
                hidEpIn = inEp
                hidEpOut = outEp

                startHidReadLoopIfReady()
                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                closeHidConnectionLocked()
                mainHandler.post {
                    result.error("HID_CONNECT_ERROR", e.message ?: "HID connect failed", null)
                }
            }
        }
    }

    private fun handleDisconnectHid(result: MethodChannel.Result) {
        hidIoExecutor.execute {
            hidReadingActive.set(false)
            closeHidConnectionLocked()
            mainHandler.post { result.success(true) }
        }
    }

    private fun handleSendReport(data: ByteArray, result: MethodChannel.Result) {
        hidIoExecutor.execute {
            try {
                val conn = hidConnection ?: throw IllegalStateException("HID device not connected")
                val outEndpoint = hidEpOut ?: throw IllegalStateException("OUT endpoint unavailable")

                val packet = ByteArray(HID_REPORT_SIZE)
                val copyLen = if (data.size < HID_REPORT_SIZE) data.size else HID_REPORT_SIZE
                System.arraycopy(data, 0, packet, 0, copyLen)

                val sent = conn.bulkTransfer(outEndpoint, packet, packet.size, 500)
                if (sent < 0) {
                    throw IllegalStateException("HID send failed (ret=$sent)")
                }
                mainHandler.post { result.success(sent) }
            } catch (e: Exception) {
                mainHandler.post {
                    result.error("HID_SEND_ERROR", e.message ?: "HID send failed", null)
                }
            }
        }
    }

    private fun startHidReadLoopIfReady() {
        val conn = hidConnection ?: return
        val inEndpoint = hidEpIn ?: return
        if (hidEventSink == null) return
        if (!hidReadingActive.compareAndSet(false, true)) return

        hidReadExecutor.execute {
            val buf = ByteArray(HID_REPORT_SIZE)
            while (hidReadingActive.get() && hidConnection === conn) {
                val read = conn.bulkTransfer(inEndpoint, buf, buf.size, 100)
                if (read > 0 && hidReadingActive.get()) {
                    val copy = buf.copyOf(read)
                    mainHandler.post {
                        if (hidReadingActive.get()) {
                            hidEventSink?.success(copy)
                        }
                    }
                }
            }
            hidReadingActive.set(false)
        }
    }

    private fun closeHidConnectionLocked() {
        hidReadingActive.set(false)
        val conn = hidConnection
        val intf = hidClaimedInterface
        hidConnection = null
        hidClaimedInterface = null
        hidEpIn = null
        hidEpOut = null
        try {
            if (conn != null && intf != null) {
                conn.releaseInterface(intf)
            }
        } catch (_: Exception) {
        }
        try {
            conn?.close()
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        hidReadingActive.set(false)
        cleanupPermissionReceiver()
        pendingPermissionResult = null
        closeHidConnectionLocked()

        dfuChannel?.setMethodCallHandler(null)
        dfuChannel = null
        hidMethodChannel?.setMethodCallHandler(null)
        hidMethodChannel = null
        hidEventChannel?.setStreamHandler(null)
        hidEventChannel = null
        hidEventSink = null

        hidReadExecutor.shutdownNow()
        hidIoExecutor.shutdownNow()
        dfuExecutor.shutdown()
        super.onDestroy()
    }
}
