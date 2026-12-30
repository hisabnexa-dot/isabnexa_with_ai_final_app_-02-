package com.example.core.export

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class PrinterDeviceInfo(
    val name: String,
    val address: String,
    val isPaired: Boolean,
    val isLikelyPrinter: Boolean
)

sealed interface BluetoothPrinterState {
    data object Disconnected : BluetoothPrinterState
    data class Connecting(val name: String, val address: String) : BluetoothPrinterState
    data class Connected(val name: String, val address: String) : BluetoothPrinterState
    data class Printing(val name: String, val jobLabel: String) : BluetoothPrinterState
    data class Error(val message: String, val address: String = "") : BluetoothPrinterState
}

object BluetoothPrinterManager {
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val PRINTER_KEYWORDS = listOf(
        "printer", "pos", "thermal", "mpt", "rpp", "rp-", "rp ", "xp-", "xp ",
        "58mm", "80mm", "bt-58", "bt-80", "zj-", "zj ", "innerprinter",
        "bixolon", "epson", "star", "sunmi", "rongta", "gprinter", "munbyn",
        "niimbot", "hprt", "milestone", "xprinter", "goojprt", "pt-210", "pt-280",
        "mht", "hoin", "sprt", "sewoo", "citizens", "bema", "tsc"
    )

    private const val DOTS_58MM = 384
    private const val DOTS_80MM = 576
    private const val CHUNK_ROWS = 48
    private const val SOCKET_WRITE_CHUNK = 512

    private val socketMutex = Mutex()
    private var activeSocket: BluetoothSocket? = null
    private var activeAddress: String = ""
    private var activeName: String = ""
    private var discoveryReceiver: BroadcastReceiver? = null

    @Volatile
    var cachedPrinterName: String = ""
        private set

    @Volatile
    var cachedPrinterAddress: String = ""
        private set

    @Volatile
    var cachedPaperWidthMm: Int = 80
        private set

    @Volatile
    var cachedAutoPrint: Boolean = true
        private set

    private val _state = MutableStateFlow<BluetoothPrinterState>(BluetoothPrinterState.Disconnected)
    val state: StateFlow<BluetoothPrinterState> = _state.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<PrinterDeviceInfo>>(emptyList())
    val discoveredDevices: StateFlow<List<PrinterDeviceInfo>> = _discoveredDevices.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    fun syncPreferences(
        printerName: String,
        printerAddress: String,
        paperWidthMm: Int,
        autoPrint: Boolean
    ) {
        cachedPrinterName = printerName.trim()
        cachedPrinterAddress = printerAddress.trim()
        cachedPaperWidthMm = if (paperWidthMm == 58) 58 else 80
        cachedAutoPrint = autoPrint
    }

    fun shouldAutoPrint(): Boolean {
        return cachedAutoPrint && cachedPrinterAddress.isNotBlank()
    }

    fun isConnectedTo(address: String): Boolean {
        val sock = activeSocket
        return sock != null && sock.isConnected &&
            address.isNotBlank() &&
            activeAddress.equals(address, ignoreCase = true)
    }

    fun hasActiveConnection(): Boolean {
        val sock = activeSocket
        return sock != null && sock.isConnected && activeAddress.isNotBlank()
    }

    fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            emptyArray()
        }
    }

    fun hasConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun hasScanPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun adapter(context: Context): BluetoothAdapter? {
        val mgr = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    fun isBluetoothSupported(context: Context): Boolean = adapter(context) != null

    fun isBluetoothEnabled(context: Context): Boolean {
        return runCatching { adapter(context)?.isEnabled == true }.getOrDefault(false)
    }

    private fun isLikelyPrinterDevice(name: String, device: BluetoothDevice?): Boolean {
        val lower = name.lowercase(Locale.US)
        if (PRINTER_KEYWORDS.any { lower.contains(it) }) return true
        return runCatching {
            device?.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.IMAGING
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    fun getPairedDevices(context: Context): List<PrinterDeviceInfo> {
        if (!hasConnectPermission(context)) return emptyList()
        val btAdapter = adapter(context) ?: return emptyList()
        if (!btAdapter.isEnabled) return emptyList()
        return runCatching {
            btAdapter.bondedDevices.orEmpty().map { dev ->
                val rawName = runCatching { dev.name }.getOrNull().orEmpty().trim()
                val label = rawName.ifBlank { dev.address }
                PrinterDeviceInfo(
                    name = label,
                    address = dev.address,
                    isPaired = true,
                    isLikelyPrinter = isLikelyPrinterDevice(label, dev)
                )
            }.sortedWith(
                compareByDescending<PrinterDeviceInfo> { it.isLikelyPrinter }
                    .thenBy { it.name.lowercase(Locale.US) }
            )
        }.getOrDefault(emptyList())
    }

    @SuppressLint("MissingPermission")
    fun startDiscovery(context: Context) {
        val appCtx = context.applicationContext
        if (!hasConnectPermission(appCtx) || !hasScanPermission(appCtx)) return
        val btAdapter = adapter(appCtx) ?: return
        if (!btAdapter.isEnabled) return

        stopDiscovery(appCtx)

        val paired = getPairedDevices(appCtx)
        _discoveredDevices.value = paired

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        } ?: return
                        val addr = device.address ?: return
                        val rawName = runCatching { device.name }.getOrNull().orEmpty().trim()
                        val displayName = rawName.ifBlank { addr }
                        val isBonded = runCatching {
                            device.bondState == BluetoothDevice.BOND_BONDED
                        }.getOrDefault(false)
                        val info = PrinterDeviceInfo(
                            name = displayName,
                            address = addr,
                            isPaired = isBonded,
                            isLikelyPrinter = isLikelyPrinterDevice(displayName, device)
                        )
                        val current = _discoveredDevices.value.toMutableList()
                        val idx = current.indexOfFirst { it.address.equals(addr, ignoreCase = true) }
                        if (idx >= 0) {
                            val existing = current[idx]
                            current[idx] = existing.copy(
                                name = if (rawName.isNotBlank()) rawName else existing.name,
                                isPaired = existing.isPaired || info.isPaired,
                                isLikelyPrinter = existing.isLikelyPrinter || info.isLikelyPrinter
                            )
                        } else {
                            current.add(info)
                        }
                        _discoveredDevices.value = current.sortedWith(
                            compareByDescending<PrinterDeviceInfo> { it.isPaired }
                                .thenByDescending { it.isLikelyPrinter }
                                .thenBy { it.name.lowercase(Locale.US) }
                        )
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        _isScanning.value = false
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        runCatching {
            ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            discoveryReceiver = receiver
            if (btAdapter.isDiscovering) {
                btAdapter.cancelDiscovery()
            }
            val started = btAdapter.startDiscovery()
            _isScanning.value = started
        }.onFailure {
            _isScanning.value = false
            discoveryReceiver = null
        }
    }

    @SuppressLint("MissingPermission")
    fun stopDiscovery(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            discoveryReceiver?.let { appCtx.unregisterReceiver(it) }
        }
        discoveryReceiver = null
        if (hasScanPermission(appCtx)) {
            runCatching {
                val btAdapter = adapter(appCtx)
                if (btAdapter?.isDiscovering == true) {
                    btAdapter.cancelDiscovery()
                }
            }
        }
        _isScanning.value = false
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(
        context: Context,
        name: String,
        address: String,
        isBn: Boolean = true
    ): Result<Unit> = withContext(Dispatchers.IO) {
        socketMutex.withLock {
            connectInternal(context.applicationContext, name, address, isBn)
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectInternal(
        appCtx: Context,
        name: String,
        address: String,
        isBn: Boolean
    ): Result<Unit> {
        val cleanAddr = address.trim()
        if (cleanAddr.isBlank()) {
            val msg = if (isBn) "প্রিন্টার নির্বাচন করা হয়নি" else "No printer selected"
            _state.value = BluetoothPrinterState.Error(msg)
            return Result.failure(IllegalArgumentException(msg))
        }
        if (!hasConnectPermission(appCtx)) {
            val msg = if (isBn) "ব্লুটুথ পারমিশন প্রয়োজন" else "Bluetooth permission required"
            _state.value = BluetoothPrinterState.Error(msg, cleanAddr)
            return Result.failure(SecurityException(msg))
        }
        val btAdapter = adapter(appCtx)
        if (btAdapter == null) {
            val msg = if (isBn) "এই ডিভাইসে ব্লুটুথ নেই" else "Bluetooth is not supported on this device"
            _state.value = BluetoothPrinterState.Error(msg, cleanAddr)
            return Result.failure(IllegalStateException(msg))
        }
        if (!btAdapter.isEnabled) {
            val msg = if (isBn) "ব্লুটুথ চালু করুন" else "Please turn on Bluetooth"
            _state.value = BluetoothPrinterState.Error(msg, cleanAddr)
            return Result.failure(IllegalStateException(msg))
        }

        val currentSocket = activeSocket
        if (currentSocket != null && currentSocket.isConnected && activeAddress.equals(cleanAddr, ignoreCase = true)) {
            val label = name.ifBlank { activeName.ifBlank { cleanAddr } }
            activeName = label
            _state.value = BluetoothPrinterState.Connected(label, cleanAddr)
            return Result.success(Unit)
        }

        closeSocketInternal()

        val displayName = name.ifBlank { cleanAddr }
        _state.value = BluetoothPrinterState.Connecting(displayName, cleanAddr)

        if (hasScanPermission(appCtx)) {
            runCatching {
                if (btAdapter.isDiscovering) btAdapter.cancelDiscovery()
            }
        }

        val device = runCatching { btAdapter.getRemoteDevice(cleanAddr) }.getOrNull()
        if (device == null) {
            val msg = if (isBn) "প্রিন্টার ডিভাইস পাওয়া যায়নি" else "Printer device not found"
            _state.value = BluetoothPrinterState.Error(msg, cleanAddr)
            return Result.failure(IllegalStateException(msg))
        }

        val resolvedName = name.ifBlank {
            runCatching { device.name }.getOrNull().orEmpty().trim().ifBlank { cleanAddr }
        }

        var connectedSocket: BluetoothSocket? = null
        var lastError: Throwable? = null

        val attempts = listOf(
            { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) }
        )

        for (factory in attempts) {
            val sock = runCatching { factory() }.getOrNull() ?: continue
            try {
                sock.connect()
                if (sock.isConnected) {
                    connectedSocket = sock
                    break
                } else {
                    runCatching { sock.close() }
                }
            } catch (t: Throwable) {
                lastError = t
                runCatching { sock.close() }
            }
        }

        return if (connectedSocket != null) {
            activeSocket = connectedSocket
            activeAddress = cleanAddr
            activeName = resolvedName
            _state.value = BluetoothPrinterState.Connected(resolvedName, cleanAddr)
            Result.success(Unit)
        } else {
            val reason = lastError?.localizedMessage.orEmpty()
            val msg = if (isBn) {
                "প্রিন্টারে কানেক্ট করা যায়নি। প্রিন্টার চালু ও পেয়ার আছে কিনা দেখুন।"
            } else {
                "Could not connect to printer. Check power & pairing.${if (reason.isNotBlank()) " ($reason)" else ""}"
            }
            _state.value = BluetoothPrinterState.Error(msg, cleanAddr)
            Result.failure(lastError ?: IllegalStateException(msg))
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        socketMutex.withLock {
            closeSocketInternal()
            _state.value = BluetoothPrinterState.Disconnected
        }
    }

    private fun closeSocketInternal() {
        runCatching { activeSocket?.outputStream?.flush() }
        runCatching { activeSocket?.close() }
        activeSocket = null
        activeAddress = ""
        activeName = ""
    }

    suspend fun printTestPage(
        context: Context,
        shopName: String,
        addressOverride: String = "",
        nameOverride: String = "",
        paperWidthMm: Int = cachedPaperWidthMm,
        isBn: Boolean = true
    ): Result<Unit> = withContext(Dispatchers.IO) {
        socketMutex.withLock {
            val appCtx = context.applicationContext
            val targetAddr = addressOverride.ifBlank { activeAddress.ifBlank { cachedPrinterAddress } }
            val targetName = nameOverride.ifBlank { activeName.ifBlank { cachedPrinterName.ifBlank { targetAddr } } }
            val connectRes = ensureConnectedInternal(appCtx, targetName, targetAddr, isBn)
            if (connectRes.isFailure) return@withLock connectRes

            val widthDots = if (paperWidthMm == 58) DOTS_58MM else DOTS_80MM
            _state.value = BluetoothPrinterState.Printing(activeName.ifBlank { targetName }, if (isBn) "টেস্ট প্রিন্ট" else "Test Print")

            val result = runCatching {
                val bmp = renderTestReceiptBitmap(
                    shopName = shopName.ifBlank { "HisabNexa POS" },
                    printerName = activeName.ifBlank { targetName },
                    printerAddress = activeAddress.ifBlank { targetAddr },
                    paperWidthMm = if (paperWidthMm == 58) 58 else 80,
                    widthDots = widthDots,
                    isBn = isBn
                )
                try {
                    writeBitmapAsEscPos(activeSocket!!.outputStream, bmp)
                } finally {
                    bmp.recycle()
                }
            }
            handlePostPrintResult(result, activeName.ifBlank { targetName }, activeAddress.ifBlank { targetAddr }, isBn)
        }
    }

    suspend fun printPdf(
        context: Context,
        pdfFile: File,
        jobLabel: String,
        paperWidthMm: Int = cachedPaperWidthMm,
        isBn: Boolean = true
    ): Result<Unit> = withContext(Dispatchers.IO) {
        socketMutex.withLock {
            val appCtx = context.applicationContext
            val targetAddr = activeAddress.ifBlank { cachedPrinterAddress }
            val targetName = activeName.ifBlank { cachedPrinterName.ifBlank { targetAddr } }
            val connectRes = ensureConnectedInternal(appCtx, targetName, targetAddr, isBn)
            if (connectRes.isFailure) return@withLock connectRes

            val widthDots = if (paperWidthMm == 58) DOTS_58MM else DOTS_80MM
            _state.value = BluetoothPrinterState.Printing(activeName.ifBlank { targetName }, jobLabel)

            val result = runCatching {
                val out = activeSocket!!.outputStream
                // Initialize printer once per job
                out.write(byteArrayOf(0x1B, 0x40))
                out.flush()

                ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        if (renderer.pageCount <= 0) {
                            throw IllegalStateException(if (isBn) "খালি PDF ফাইল" else "Empty PDF file")
                        }
                        for (pageIdx in 0 until renderer.pageCount) {
                            renderer.openPage(pageIdx).use { page ->
                                val scale = widthDots.toFloat() / page.width.coerceAtLeast(1).toFloat()
                                val targetH = (page.height * scale).toInt().coerceIn(80, 4200)
                                val bmp = Bitmap.createBitmap(widthDots, targetH, Bitmap.Config.ARGB_8888)
                                try {
                                    bmp.eraseColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                                    val trimmed = trimVerticalWhitespace(bmp, paddingPx = 12)
                                    try {
                                        writeBitmapRasterChunks(out, trimmed)
                                    } finally {
                                        if (trimmed !== bmp) trimmed.recycle()
                                    }
                                    // Small feed between pages
                                    if (pageIdx < renderer.pageCount - 1) {
                                        out.write(byteArrayOf(0x1B, 0x64, 0x02))
                                        out.flush()
                                    }
                                } finally {
                                    bmp.recycle()
                                }
                            }
                        }
                    }
                }

                // Feed 4 lines & partial cut (safely ignored by non-cutter printers)
                out.write(byteArrayOf(0x1B, 0x64, 0x04))
                out.write(byteArrayOf(0x1D, 0x56, 0x42, 0x00))
                out.flush()
            }

            handlePostPrintResult(result, activeName.ifBlank { targetName }, activeAddress.ifBlank { targetAddr }, isBn)
        }
    }

    private fun ensureConnectedInternal(
        appCtx: Context,
        name: String,
        address: String,
        isBn: Boolean
    ): Result<Unit> {
        val sock = activeSocket
        if (sock != null && sock.isConnected && activeAddress.isNotBlank()) {
            return Result.success(Unit)
        }
        return connectInternal(appCtx, name, address, isBn)
    }

    private fun handlePostPrintResult(
        result: Result<Unit>,
        name: String,
        address: String,
        isBn: Boolean
    ): Result<Unit> {
        return if (result.isSuccess) {
            _state.value = BluetoothPrinterState.Connected(name, address)
            Result.success(Unit)
        } else {
            val err = result.exceptionOrNull()
            // Close broken socket so next print cleanly reconnects
            closeSocketInternal()
            val msg = if (isBn) {
                "প্রিন্ট পাঠানো যায়নি। প্রিন্টারটি চালু ও কাছাকাছি আছে কিনা দেখুন।"
            } else {
                "Failed to send print data: ${err?.localizedMessage ?: "Connection lost"}"
            }
            _state.value = BluetoothPrinterState.Error(msg, address)
            Result.failure(err ?: IllegalStateException(msg))
        }
    }

    private suspend fun writeBitmapAsEscPos(out: OutputStream, bitmap: Bitmap) {
        out.write(byteArrayOf(0x1B, 0x40)) // ESC @ initialize
        out.flush()
        writeBitmapRasterChunks(out, bitmap)
        out.write(byteArrayOf(0x1B, 0x64, 0x04)) // Feed 4 lines
        out.write(byteArrayOf(0x1D, 0x56, 0x42, 0x00)) // Partial cut with feed
        out.flush()
    }

    /**
     * Converts a bitmap into ESC/POS GS v 0 raster bit-image chunks so Bengali and English
     * text, logos, tables, and IMEI/license numbers print accurately on all thermal printers.
     */
    private suspend fun writeBitmapRasterChunks(out: OutputStream, bitmap: Bitmap) {
        val width = bitmap.width
        val height = bitmap.height
        val widthBytes = (width + 7) / 8
        val pixels = IntArray(width * CHUNK_ROWS)

        var y = 0
        while (y < height) {
            val rows = minOf(CHUNK_ROWS, height - y)
            bitmap.getPixels(pixels, 0, width, 0, y, width, rows)

            val chunk = ByteArrayOutputStream(8 + widthBytes * rows)
            // GS v 0 m xL xH yL yH
            chunk.write(0x1D)
            chunk.write(0x76)
            chunk.write(0x30)
            chunk.write(0x00)
            chunk.write(widthBytes and 0xFF)
            chunk.write((widthBytes shr 8) and 0xFF)
            chunk.write(rows and 0xFF)
            chunk.write((rows shr 8) and 0xFF)

            for (row in 0 until rows) {
                val rowOffset = row * width
                for (bx in 0 until widthBytes) {
                    var b = 0
                    val startX = bx * 8
                    for (bit in 0 until 8) {
                        val px = startX + bit
                        if (px < width) {
                            val color = pixels[rowOffset + px]
                            val alpha = (color ushr 24) and 0xFF
                            if (alpha > 128) {
                                val r = (color ushr 16) and 0xFF
                                val g = (color ushr 8) and 0xFF
                                val bl = color and 0xFF
                                // Perceptual luminance; slightly aggressive threshold for sharp thermal text
                                val luma = (299 * r + 587 * g + 114 * bl) / 1000
                                if (luma < 178) {
                                    b = b or (1 shl (7 - bit))
                                }
                            }
                        }
                    }
                    chunk.write(b)
                }
            }

            val bytes = chunk.toByteArray()
            var offset = 0
            while (offset < bytes.size) {
                val len = minOf(SOCKET_WRITE_CHUNK, bytes.size - offset)
                out.write(bytes, offset, len)
                offset += len
            }
            out.flush()
            delay(18L)
            y += rows
        }
    }

    private fun trimVerticalWhitespace(source: Bitmap, paddingPx: Int): Bitmap {
        val w = source.width
        val h = source.height
        val step = 2
        val rowPixels = IntArray(w)
        var firstInkRow = -1
        var lastInkRow = -1

        for (y in 0 until h step step) {
            source.getPixels(rowPixels, 0, w, 0, y, w, 1)
            var hasInk = false
            for (x in 0 until w step 2) {
                val c = rowPixels[x]
                val a = (c ushr 24) and 0xFF
                if (a > 128) {
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    if ((299 * r + 587 * g + 114 * b) / 1000 < 235) {
                        hasInk = true
                        break
                    }
                }
            }
            if (hasInk) {
                if (firstInkRow == -1) firstInkRow = y
                lastInkRow = y
            }
        }

        if (firstInkRow == -1 || lastInkRow <= firstInkRow) return source
        val top = (firstInkRow - paddingPx).coerceAtLeast(0)
        val bottom = (lastInkRow + paddingPx + 4).coerceAtMost(h)
        val cropH = (bottom - top).coerceAtLeast(24)
        if (top == 0 && cropH == h) return source
        return runCatching { Bitmap.createBitmap(source, 0, top, w, cropH) }.getOrDefault(source)
    }

    private fun renderTestReceiptBitmap(
        shopName: String,
        printerName: String,
        printerAddress: String,
        paperWidthMm: Int,
        widthDots: Int,
        isBn: Boolean
    ): Bitmap {
        val pad = 16
        val contentW = widthDots - pad * 2
        val titleTp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = if (paperWidthMm == 58) 28f else 34f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val bodyTp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = if (paperWidthMm == 58) 20f else 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        val boldTp = TextPaint(bodyTp).apply {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            strokeWidth = 2f
            style = Paint.Style.STROKE
            pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
        }

        fun layout(text: String, tp: TextPaint, align: Layout.Alignment = Layout.Alignment.ALIGN_CENTER): StaticLayout {
            return StaticLayout.Builder.obtain(text, 0, text.length, tp, contentW)
                .setAlignment(align)
                .setIncludePad(false)
                .build()
        }

        val nowText = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.US).format(Date())
        val lShop = layout(shopName, titleTp)
        val lBadge = layout(
            if (isBn) "ব্লুটুথ প্রিন্টার কানেকশন সফল!" else "Bluetooth Printer Connected!",
            boldTp
        )
        val lPrinter = layout("${if (isBn) "প্রিন্টার" else "Printer"}: $printerName", bodyTp, Layout.Alignment.ALIGN_NORMAL)
        val lMac = layout("MAC: $printerAddress", bodyTp, Layout.Alignment.ALIGN_NORMAL)
        val lPaper = layout(
            "${if (isBn) "পেপার সাইজ" else "Paper"}: ${paperWidthMm}mm",
            bodyTp,
            Layout.Alignment.ALIGN_NORMAL
        )
        val lTime = layout("${if (isBn) "সময়" else "Time"}: $nowText", bodyTp, Layout.Alignment.ALIGN_NORMAL)
        val lFoot = layout(
            if (isBn) "এখন থেকে প্রিন্ট বাটনে চাপ দিলে অটোমেটিক প্রিন্ট হবে।" else "Auto-print is ready for all receipts.",
            bodyTp
        )

        val totalH = 24 + lShop.height + 12 + lBadge.height + 24 +
            lPrinter.height + 8 + lMac.height + 8 + lPaper.height + 8 + lTime.height +
            24 + lFoot.height + 28

        val bmp = Bitmap.createBitmap(widthDots, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)

        fun drawAt(l: StaticLayout, y: Float) {
            canvas.save()
            canvas.translate(pad.toFloat(), y)
            l.draw(canvas)
            canvas.restore()
        }

        var y = 18f
        drawAt(lShop, y)
        y += lShop.height + 10f
        drawAt(lBadge, y)
        y += lBadge.height + 12f
        canvas.drawLine(pad.toFloat(), y, (widthDots - pad).toFloat(), y, dashPaint)
        y += 12f
        drawAt(lPrinter, y)
        y += lPrinter.height + 8f
        drawAt(lMac, y)
        y += lMac.height + 8f
        drawAt(lPaper, y)
        y += lPaper.height + 8f
        drawAt(lTime, y)
        y += lTime.height + 12f
        canvas.drawLine(pad.toFloat(), y, (widthDots - pad).toFloat(), y, dashPaint)
        y += 12f
        drawAt(lFoot, y)

        return bmp
    }
}
