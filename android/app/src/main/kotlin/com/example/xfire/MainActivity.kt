package com.example.xfire

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    companion object {
        private const val HOST_CHANNEL_NAME = "xfire/usb_host"
        private const val DFU_CHANNEL_NAME = "xfire/usb_dfu"
        private const val ACTION_USB_PERMISSION = "com.example.xfire.USB_PERMISSION"
        private const val STM32_DFU_VID = 0x0483
        private const val STM32_DFU_PID = 0xDF11

        // USB DFU class requests (AN3156)
        private const val DFU_DETACH = 0
        private const val DFU_DNLOAD = 1
        private const val DFU_GETSTATUS = 3
        private const val DFU_CLRSTATUS = 4
        private const val DFU_ABORT = 6
    }

    private lateinit var usbManager: UsbManager
    private var hostChannel: MethodChannel? = null
    private var dfuChannel: MethodChannel? = null

    private val hostErrors = mutableListOf<String>()
    private var lastPermissionGranted: Boolean? = null
    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }

            when (action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    notifyBusEvent("ATTACHED", device, null)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    notifyBusEvent("DETACHED", device, null)
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    lastPermissionGranted = granted
                    if (!granted) {
                        recordHostError("USB_PERM", "Разрешение на доступ к USB отклонено пользователем (${describeDevice(device)})")
                    }
                    notifyBusEvent("PERMISSION", device, granted)
                }
            }
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        hostChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, HOST_CHANNEL_NAME)
        hostChannel?.setMethodCallHandler(::handleHostCall)

        dfuChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, DFU_CHANNEL_NAME)
        dfuChannel?.setMethodCallHandler(::handleDfuCall)

        registerUsbReceiver()
    }

    override fun onDestroy() {
        unregisterUsbReceiver()
        hostChannel?.setMethodCallHandler(null)
        dfuChannel?.setMethodCallHandler(null)
        super.onDestroy()
    }

    private fun registerUsbReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun unregisterUsbReceiver() {
        if (!receiverRegistered) return
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
        receiverRegistered = false
    }

    private fun recordHostError(tag: String, message: String) {
        val line = "[$tag] $message"
        if (hostErrors.isEmpty() || hostErrors.last() != line) {
            hostErrors.add(line)
            if (hostErrors.size > 100) {
                hostErrors.removeAt(0)
            }
        }
        runOnUiThread {
            hostChannel?.invokeMethod("onHostError", mapOf("tag" to tag, "message" to message))
        }
    }

    private fun notifyBusEvent(event: String, device: UsbDevice?, granted: Boolean?) {
        runOnUiThread {
            hostChannel?.invokeMethod(
                "onBusEvent",
                mapOf(
                    "event" to event,
                    "device" to describeDevice(device),
                    "granted" to granted
                )
            )
        }
    }

    private fun describeDevice(device: UsbDevice?): String {
        if (device == null) return "unknown_device"
        val name = device.productName?.takeIf { it.isNotBlank() } ?: device.deviceName
        val vid = String.format("0x%04X", device.vendorId)
        val pid = String.format("0x%04X", device.productId)
        return "$name (id=${device.deviceId}, VID=$vid, PID=$pid)"
    }

    private fun handleHostCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getHostBusDump" -> {
                try {
                    result.success(buildHostBusDump())
                } catch (e: Exception) {
                    recordHostError("HOST_DUMP", e.message ?: e.javaClass.simpleName)
                    result.error("HOST_DUMP_ERR", e.message, null)
                }
            }
            "clearHostErrors" -> {
                hostErrors.clear()
                result.success(true)
            }
            "requestDevicePermission" -> {
                val targetId = (call.argument<Number>("deviceId"))?.toInt()
                val dev = usbManager.deviceList.values.firstOrNull { it.deviceId == targetId }
                if (dev == null) {
                    result.success(false)
                    return
                }
                if (usbManager.hasPermission(dev)) {
                    lastPermissionGranted = true
                    result.success(true)
                    return
                }
                requestPermission(dev)
                result.success(false)
            }
            else -> result.notImplemented()
        }
    }

    private fun requestPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val intent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(packageName)
        }
        val pi = PendingIntent.getBroadcast(this, device.deviceId, intent, flags)
        usbManager.requestPermission(device, pi)
    }

    private fun buildHostBusDump(): Map<String, Any?> {
        val hasHost = packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        if (!hasHost) {
            recordHostError("USB_HOST", "Устройство не поддерживает FEATURE_USB_HOST")
        }

        val devMaps = usbManager.deviceList.values.map { dev ->
            val vid = dev.vendorId
            val pid = dev.productId
            val hasPerm = usbManager.hasPermission(dev)
            val intfDescriptions = mutableListOf<String>()

            for (i in 0 until dev.interfaceCount) {
                val intf: UsbInterface = dev.getInterface(i)
                val eps = mutableListOf<String>()
                for (e in 0 until intf.endpointCount) {
                    val ep: UsbEndpoint = intf.getEndpoint(e)
                    val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                    val typ = when (ep.type) {
                        UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                        UsbConstants.USB_ENDPOINT_XFER_INT -> "INT"
                        UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "CTRL"
                        UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
                        else -> "T${ep.type}"
                    }
                    eps.add("$dir/$typ(${ep.maxPacketSize}B)")
                }
                intfDescriptions.add("IF${intf.id}[cl=${intf.interfaceClass},sub=${intf.interfaceSubclass},pr=${intf.interfaceProtocol}:${eps.joinToString(",")}]")
            }

            mapOf(
                "deviceId" to dev.deviceId,
                "deviceName" to dev.deviceName,
                "productName" to (dev.productName ?: ""),
                "vendorId" to vid,
                "productId" to pid,
                "vidHex" to String.format("0x%04X", vid),
                "pidHex" to String.format("0x%04X", pid),
                "hasPermission" to hasPerm,
                "interfaces" to intfDescriptions.joinToString(" ; ")
            )
        }

        return mapOf(
            "hasUsbHostFeature" to hasHost,
            "lastPermissionGranted" to lastPermissionGranted,
            "devices" to devMaps,
            "errors" to hostErrors.toList()
        )
    }

    // ======================================================
    // STM32 ROM DFU (VID 0x0483, PID 0xDF11)
    // ======================================================
    private fun handleDfuCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "flashFirmware" -> {
                val bytes = call.argument<ByteArray>("firmware")
                val startAddr = (call.argument<Number>("startAddress")?.toLong()) ?: 0x08000000L
                if (bytes == null || bytes.isEmpty()) {
                    result.error("DFU_EMPTY", "Пустой образ прошивки", null)
                    return
                }
                Thread {
                    try {
                        flashStm32Dfu(bytes, startAddr) { stage, pct ->
                            runOnUiThread {
                                dfuChannel?.invokeMethod(
                                    "onProgress",
                                    mapOf("message" to stage, "progress" to pct)
                                )
                            }
                        }
                        runOnUiThread { result.success(true) }
                    } catch (e: Exception) {
                        val msg = e.message ?: e.javaClass.simpleName
                        recordHostError("DFU_ERR", msg)
                        runOnUiThread { result.error("DFU_FAILED", msg, null) }
                    }
                }.start()
            }
            else -> result.notImplemented()
        }
    }

    private fun findDfuDevice(): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull {
            it.vendorId == STM32_DFU_VID && it.productId == STM32_DFU_PID
        }
    }

    private fun flashStm32Dfu(
        firmware: ByteArray,
        startAddress: Long,
        onProgress: (String, Double) -> Unit
    ) {
        val device = findDfuDevice()
            ?: throw IllegalStateException("STM32 DFU (0483:DF11) не найден на USB-шине")

        if (!usbManager.hasPermission(device)) {
            requestPermission(device)
            throw SecurityException("Нет разрешения Android USB Host для ${describeDevice(device)}. Подтвердите запрос и повторите.")
        }

        var dfuInterface: UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val cand = device.getInterface(i)
            // DFU application/runtime class = 0xFE, subclass = 0x01
            if (cand.interfaceClass == 0xFE && cand.interfaceSubclass == 0x01) {
                dfuInterface = cand
                break
            }
        }
        if (dfuInterface == null && device.interfaceCount > 0) {
            dfuInterface = device.getInterface(0)
        }
        val intf = dfuInterface ?: throw IllegalStateException("У DFU устройства нет интерфейсов")

        val conn: UsbDeviceConnection = usbManager.openDevice(device)
            ?: throw IllegalStateException("openDevice == null для ${describeDevice(device)}")

        try {
            if (!conn.claimInterface(intf, true)) {
                throw IllegalStateException("claimInterface == false для интерфейса ${intf.id}")
            }

            onProgress("DFU_CLRSTATUS: сброс статуса DFU...", 0.10)
            val st0 = dfuGetStatus(conn, intf.id)
            if (st0.isNotEmpty() && (st0[4].toInt() and 0xFF) != 0) {
                dfuClrStatus(conn, intf.id)
            }

            // Стирание памяти STM32F401 (128 KB: секторы 0..4 либо mass erase 0x41)
            onProgress("DFU_ERASE: стирание Flash STM32F401...", 0.20)
            val eraseCmd = byteArrayOf(0x41)
            dfuDnload(conn, intf.id, 0, eraseCmd)
            waitDfuReady(conn, intf.id, timeoutMs = 8000, stageLabel = "DFU_ERASE")

            // Установка адреса загрузки (Set Address Pointer: 0x21 + 4 байта little-endian)
            onProgress("DFU_DNLOAD: установка адреса 0x${startAddress.toString(16).uppercase()}...", 0.25)
            val addrCmd = byteArrayOf(
                0x21,
                (startAddress and 0xFF).toByte(),
                ((startAddress shr 8) and 0xFF).toByte(),
                ((startAddress shr 16) and 0xFF).toByte(),
                ((startAddress shr 24) and 0xFF).toByte()
            )
            dfuDnload(conn, intf.id, 0, addrCmd)
            waitDfuReady(conn, intf.id, timeoutMs = 3000, stageLabel = "DFU_SET_ADDR")

            // Запись прошивки блоками по 2048 байт (wBlockNum >= 2 для данных в AN3156)
            val chunkSize = 2048
            var offset = 0
            var blockNum = 2
            val totalBytes = firmware.size.coerceAtLeast(1)

            while (offset < firmware.size) {
                val end = (offset + chunkSize).coerceAtMost(firmware.size)
                val chunk = firmware.copyOfRange(offset, end)
                dfuDnload(conn, intf.id, blockNum, chunk)
                waitDfuReady(conn, intf.id, timeoutMs = 4000, stageLabel = "DFU_DNLOAD")

                offset = end
                blockNum++
                val pct = 0.25 + 0.65 * (offset.toDouble() / totalBytes.toDouble())
                onProgress("DFU_DNLOAD: записано $offset / ${firmware.size} байт", pct)
            }

            // Выход из состояния записи (DNLOAD с нулевой длиной -> MANIFEST)
            onProgress("DFU_MANIFEST: завершение записи и перезапуск...", 0.94)
            dfuDnload(conn, intf.id, 0, ByteArray(0))
            val statusResp = dfuGetStatus(conn, intf.id)
            if (statusResp.size >= 4) {
                val pollMs = ((statusResp[1].toInt() and 0xFF) or
                    ((statusResp[2].toInt() and 0xFF) shl 8) or
                    ((statusResp[3].toInt() and 0xFF) shl 16)).coerceIn(10, 2000)
                Thread.sleep(pollMs.toLong())
            }
            try {
                dfuGetStatus(conn, intf.id)
            } catch (_: Exception) {
                // Устройство может отвалиться при перезапуске прошивки — это нормально
            }

            onProgress("COMPLETE: прошивка завершена", 1.0)
        } finally {
            try {
                conn.releaseInterface(intf)
            } catch (_: Exception) {
            }
            try {
                conn.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun dfuDnload(conn: UsbDeviceConnection, intfId: Int, blockNum: Int, data: ByteArray) {
        val sent = conn.controlTransfer(
            0x21, // Host-to-Device, Class, Interface
            DFU_DNLOAD,
            blockNum,
            intfId,
            if (data.isEmpty()) null else data,
            data.size,
            3000
        )
        if (sent < 0) {
            throw IllegalStateException("DFU_DNLOAD сбой (block=$blockNum, code=$sent)")
        }
    }

    private fun dfuGetStatus(conn: UsbDeviceConnection, intfId: Int): ByteArray {
        val buf = ByteArray(6)
        val read = conn.controlTransfer(
            0xA1, // Device-to-Host, Class, Interface
            DFU_GETSTATUS,
            0,
            intfId,
            buf,
            buf.size,
            3000
        )
        if (read < 6) {
            throw IllegalStateException("DFU_GETSTATUS сбой (read=$read)")
        }
        return buf
    }

    private fun dfuClrStatus(conn: UsbDeviceConnection, intfId: Int) {
        conn.controlTransfer(0x21, DFU_CLRSTATUS, 0, intfId, null, 0, 2000)
    }

    private fun waitDfuReady(
        conn: UsbDeviceConnection,
        intfId: Int,
        timeoutMs: Long,
        stageLabel: String
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val st = dfuGetStatus(conn, intfId)
            val statusCode = st[0].toInt() and 0xFF
            val pollTimeout = ((st[1].toInt() and 0xFF) or
                ((st[2].toInt() and 0xFF) shl 8) or
                ((st[3].toInt() and 0xFF) shl 16)).coerceIn(5, 1000)
            val state = st[4].toInt() and 0xFF

            if (statusCode != 0x00) {
                throw IllegalStateException("$stageLabel: DFU status error=0x${statusCode.toString(16)}")
            }
            // state 5 = dfuDNLOAD-IDLE, state 2 = dfuIDLE
            if (state == 5 || state == 2) {
                return
            }
            Thread.sleep(pollTimeout.toLong())
        }
        throw IllegalStateException("$stageLabel: таймаут ожидания готовности DFU")
    }
}
