package com.cprint.app.data.repository

import com.cprint.app.analytics.PrintPipelineException
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.media.ExifInterface
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import com.cprint.app.domain.model.KnownPrinters
import com.cprint.app.domain.model.PrintJob
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.domain.repository.PrinterDeviceStatus
import com.cprint.app.domain.repository.UsbPrintRepository
import com.cprint.app.domain.repository.UsbPrinterInfo
import com.cprint.app.driver.PrintDriverEngine
import com.cprint.app.driver.PrinterDriverRouter
import com.cprint.app.driver.catalog.DriverCatalog
import com.cprint.app.util.UsbUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Implementation of UsbPrintRepository for USB printer communication
 */
@Singleton
class UsbPrintRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context
) : UsbPrintRepository {

    private val usbManager: UsbManager by lazy {
        context.getSystemService(Context.USB_SERVICE) as UsbManager
    }

    private var currentDevice: UsbDevice? = null
    @Volatile private var currentConnection: UsbDeviceConnection? = null
    private var bulkOutEndpoint: UsbEndpoint? = null
    private var bulkInEndpoint: UsbEndpoint? = null
    private var ieee1284DeviceId: String? = null
    private var driverRoute: PrinterDriverRouter.Route? = null

    private val _printProgress = MutableStateFlow(0)
    override fun getPrintProgress(): Flow<Int> = _printProgress.asStateFlow()
    private val _printWaiting = MutableStateFlow(false)
    override fun getPrintWaiting(): Flow<Boolean> = _printWaiting.asStateFlow()

    private val usbOutput = Mutex()
    @Volatile private var isCancelled = false
    private val maxImagePixels = MAX_IMAGE_PIXELS
    private val driverCatalog: DriverCatalog? by lazy {
        runCatching { DriverCatalog.load(context) }
            .onFailure { Timber.w(it, "Driver catalog unavailable; routing falls back to vendor heuristics") }
            .getOrNull()
    }
    internal var transferFactory: (
        connection: UsbDeviceConnection,
        endpoint: UsbEndpoint,
        isConnected: () -> Boolean,
        disconnect: () -> Unit
    ) -> UsbPrintTransfer = { conn, ep, isConn, disc ->
        UsbPrintTransfer(conn, ep, isConn, disc)
    }
    internal var reconnectProvider: () -> Boolean = ::tryAutoReconnect

    fun isConnectedTo(device: UsbDevice): Boolean =
        currentDevice?.deviceName == device.deviceName &&
            currentConnection != null && bulkOutEndpoint != null && driverRoute != null

    override suspend fun sendPrintJob(job: PrintJob, settings: PrintSettings): Result<Unit> = withUsbOutput {
        android.util.Log.d("UsbPrintRepo", "sendPrintJob STARTED for: ${job.documentName}")
        Timber.d("sendPrintJob started for: ${job.documentName}, type: ${job.documentType}")
        var stage = "connection"
        val result = withContext(Dispatchers.IO) {
            try {
                isCancelled = false
                _printProgress.value = 0
                _printWaiting.value = false

                // Check USB connection and try to auto-reconnect if needed
                var connection = currentConnection
                android.util.Log.d("UsbPrintRepo", "currentConnection=$connection")
                if (connection == null) {
                    android.util.Log.w("UsbPrintRepo", "No USB connection available, attempting auto-reconnect...")
                    val reconnected = tryAutoReconnect()
                    if (!reconnected) {
                        android.util.Log.e("UsbPrintRepo", "Auto-reconnect failed - cannot print")
                        return@withContext Result.failure(IllegalStateException("打印机未连接，请重新插拔打印机"))
                    }
                    connection = currentConnection
                    android.util.Log.d("UsbPrintRepo", "Auto-reconnect successful, connection=$connection")
                }

                // Verify connection and endpoint
                checkNotNull(connection) { "打印机连接异常" }
                checkNotNull(bulkOutEndpoint) { "打印机端点未初始化" }
                Timber.d("USB connection verified: device=${currentDevice?.deviceName}, endpoint=$bulkOutEndpoint")

                // IPP-over-USB printers (interface 7/1/4) with no legacy print
                // interface take the driverless route; everything else keeps its family.
                val device = currentDevice
                if (device != null && !hasLegacyPrintInterface(device)) {
                    val ippInterface = com.cprint.app.driver.ipp.IppUsbTransport.findIppInterface(device)
                    if (ippInterface != null) {
                        stage = "ipp"
                        return@withContext printViaIppOverUsb(device, job, settings)
                    }
                }

                // Prepare print data based on document type and settings
                Log.i("UsbPrintRepo", "Preparing print data: type=${job.documentType}")
                stage = "render"
                val prepareStarted = SystemClock.elapsedRealtime()
                val prepareUptime = SystemClock.uptimeMillis()
                val printData = preparePrintData(job, settings)
                val prepareMs = SystemClock.elapsedRealtime() - prepareStarted
                val prepareSuspendedMs = (prepareMs - (SystemClock.uptimeMillis() - prepareUptime)).coerceAtLeast(0)
                Log.i("UsbPrintRepo", "Print data prepared: ${printData.size} bytes in $prepareMs ms, suspended=$prepareSuspendedMs ms")

                // Validate print data
                if (printData.isEmpty()) {
                    Timber.e("Print data is empty!")
                    return@withContext Result.failure(IllegalStateException("打印数据为空"))
                }
                if (printData.size < 100) {
                    Timber.w("Print data is suspiciously small: ${printData.size} bytes")
                }

                // Send data in chunks
                // Limit data size to prevent hanging
                val maxDataSize = 64 * 1024 * 1024 // Driver output can exceed the old ESC/P prototype limit.
                if (printData.size > maxDataSize) {
                    Timber.w("Print data too large (${printData.size} bytes), truncating to ${maxDataSize} bytes")
                    // Return error instead of printing partial data
                    return@withContext Result.failure(
                        IllegalStateException("文档过大，请尝试打印较少页数")
                    )
                }

                stage = "transfer"
                val transferStarted = SystemClock.elapsedRealtime()
                val transferUptime = SystemClock.uptimeMillis()
                val totalCopies = job.copies.coerceAtLeast(1)
                val totalBytes = printData.size.toLong() * totalCopies
                var bytesSent = 0L
                Log.i("UsbPrintRepo", "USB transfer started: $totalBytes bytes, $totalCopies copies")
                val printContext = currentCoroutineContext()
                try {
                    transferWithZeroByteRecovery(
                        data = printData,
                        copies = totalCopies,
                        checkActive = {
                            printContext.ensureActive()
                            if (isCancelled) throw CancellationException("打印已取消")
                        },
                        onWaiting = { waiting ->
                            if (waiting != _printWaiting.value) {
                                val status = if (waiting) "waiting for write" else "write wait ended"
                                Log.i("UsbPrintRepo", "USB $status: $bytesSent/$totalBytes bytes confirmed")
                            }
                            _printWaiting.value = waiting
                        },
                        onBytesSent = { written ->
                            bytesSent += written
                            _printProgress.value = (bytesSent * 100 / totalBytes).toInt()
                        }
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val transferMs = SystemClock.elapsedRealtime() - transferStarted
                    val suspendedMs = (transferMs - (SystemClock.uptimeMillis() - transferUptime)).coerceAtLeast(0)
                    Log.w("UsbPrintRepo", "USB transfer failed: $bytesSent/$totalBytes bytes, elapsed=$transferMs ms, suspended=$suspendedMs ms")
                    throw IOException("${error.message}（已确认发送 $bytesSent / $totalBytes 字节）", error)
                }

                val transferMs = SystemClock.elapsedRealtime() - transferStarted
                val transferSuspendedMs = (transferMs - (SystemClock.uptimeMillis() - transferUptime)).coerceAtLeast(0)
                Log.i("UsbPrintRepo", "USB transfer complete: $bytesSent/$totalBytes bytes in $transferMs ms, suspended=$transferSuspendedMs ms")

                _printProgress.value = 100
                Timber.d("Print job sent successfully")
                Result.success(Unit)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to send print job: ${e.message}")
                Result.failure(e)
            }
        }
        val error = result.exceptionOrNull()
        if (error == null) result else Result.failure(PrintPipelineException(stage, error))
    }

    internal fun transferWithZeroByteRecovery(
        data: ByteArray,
        copies: Int,
        checkActive: () -> Unit,
        onWaiting: (Boolean) -> Unit,
        onBytesSent: (Int) -> Unit
    ) {
        var totalSent = 0L
        var retried = false
        while (true) {
            val activeConnection = checkNotNull(currentConnection) { "打印机连接异常" }
            val activeEndpoint = checkNotNull(bulkOutEndpoint) { "打印机端点未初始化" }
            try {
                transferFactory(
                    activeConnection,
                    activeEndpoint,
                    { currentConnection === activeConnection },
                    { disconnect(activeConnection) }
                ).send(
                    data = data,
                    copies = copies,
                    checkActive = checkActive,
                    onWaiting = onWaiting,
                    onBytesSent = { written ->
                        totalSent += written
                        onBytesSent(written)
                    }
                )
                return
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Only safe to reopen and retry when zero bytes have been accepted by the printer.
                if (totalSent > 0L || retried) throw error
                retried = true
                Log.w("UsbPrintRepo", "Zero-byte USB write failure (${error.message}); reopening connection once")
                disconnect(activeConnection)
                if (!reconnectProvider()) throw error
            }
        }
    }

    private suspend fun <T> withUsbOutput(block: suspend () -> Result<T>): Result<T> {
        if (!usbOutput.tryLock()) return Result.failure(IllegalStateException("打印机正在处理其他任务"))
        try {
            return block()
        } finally {
            usbOutput.unlock()
        }
    }

    override suspend fun sendRawData(data: ByteArray): Result<Unit> = withUsbOutput {
        sendRawDataOnIo(data)
    }

    private suspend fun sendRawDataOnIo(data: ByteArray): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val connection = checkNotNull(currentConnection) { "No USB connection" }
            val endpoint = checkNotNull(bulkOutEndpoint) { "No output endpoint" }
            var offset = 0
            while (offset < data.size) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                check(!isCancelled) { "打印已取消" }
                val remaining = data.size - offset
                val written = connection.bulkTransfer(endpoint, data, offset, remaining, 5000)
                // Never reconnect and replay a chunk in the middle of a driver
                // stream: the device may already have consumed part of it.
                check(written in 1..remaining) { "USB bulk transfer failed at $offset/${data.size}: $written" }
                offset += written
            }
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Failed to send raw data")
            Result.failure(e)
        }
    }

    override suspend fun sendPclData(pclData: ByteArray): Result<Unit> {
        // PCL data is sent as raw bytes
        return sendRawData(pclData)
    }

    override suspend fun sendEscPData(escpData: ByteArray): Result<Unit> {
        // ESC/P data is sent as raw bytes
        return sendRawData(escpData)
    }

    override suspend fun sendPostScriptData(psData: ByteArray): Result<Unit> {
        // PostScript data is sent as raw bytes
        return sendRawData(psData)
    }

    override suspend fun queryPrinterStatus(): Result<PrinterDeviceStatus> = withUsbOutput {
        withContext(Dispatchers.IO) {
            try {
                val connection = currentConnection
                    ?: return@withContext Result.failure(IllegalStateException("No USB connection"))

                val inEndpoint = bulkInEndpoint
                    ?: return@withContext Result.failure(IllegalStateException("No input endpoint"))

                // Send status request command (IEEE 1284 Device ID request)
                val statusRequest = byteArrayOf(0x1B, 0x01) // ESC + status request

                val bytesWritten = connection.bulkTransfer(
                    bulkOutEndpoint,
                    statusRequest,
                    statusRequest.size,
                    1000
                )

                if (bytesWritten < 0) {
                    return@withContext Result.failure(Exception("Failed to send status request"))
                }

                // Read response
                val buffer = ByteArray(64)
                val bytesRead = connection.bulkTransfer(
                    inEndpoint,
                    buffer,
                    buffer.size,
                    2000
                )

                if (bytesRead > 0) {
                    val response = buffer.copyOf(bytesRead)
                    val status = parsePrinterStatus(response)
                    Result.success(status)
                } else {
                    // Return default status if no response
                    Result.success(
                        PrinterDeviceStatus(
                            isOnline = true,
                            isReady = true,
                            paperOut = false,
                            paperJam = false,
                            coverOpen = false,
                            tonerLow = false,
                            errorCode = null
                        )
                    )
                }
            } catch (e: Exception) {
                Timber.e(e, "Failed to query printer status")
                Result.failure(e)
            }
        }
    }

    override suspend fun cancelPrint(): Result<Unit> {
        isCancelled = true
        return Result.success(Unit)
    }

    override suspend fun isPrinterReady(): Boolean {
        val status = queryPrinterStatus().getOrNull()
        return status?.isReady == true
    }

    override suspend fun getPrinterInfo(): Result<UsbPrinterInfo> {
        val device = currentDevice
            ?: return Result.failure(IllegalStateException("No USB device connected"))

        return Result.success(
            UsbPrinterInfo(
                vendorId = device.vendorId,
                productId = device.productId,
                manufacturer = device.manufacturerName ?: "Unknown",
                productName = device.productName ?: "Unknown",
                serialNumber = device.serialNumber,
                protocol = detectProtocol(device),
                deviceId = ieee1284DeviceId,
                detectedModel = driverRoute?.modelId,
                driverFamily = driverRoute?.family?.name
            )
        )
    }

    /**
     * Connect to a USB printer device
     */
    @Synchronized
    fun connect(device: UsbDevice, connection: UsbDeviceConnection): Boolean {
        if (currentConnection != null && currentConnection !== connection) disconnect()
        currentDevice = device
        currentConnection = connection

        // Find printer interface and endpoints
        for (i in 0 until device.interfaceCount) {
            val usbInterface = device.getInterface(i)
            if (usbInterface.interfaceClass == UsbConstants.USB_CLASS_PRINTER) {
                if (connection.claimInterface(usbInterface, true)) {
                    findEndpoints(usbInterface)
                    ieee1284DeviceId = UsbUtils.readIeee1284DeviceId(device, connection)
                    val identity = PrinterDriverRouter.parseDeviceId(ieee1284DeviceId)
                    driverRoute = PrinterDriverRouter.route(device.vendorId, identity, driverCatalog)
                    Timber.i(
                        "Printer identified: mfg=${identity.manufacturer}, model=${identity.model}, " +
                            "route=${driverRoute?.family}, reason=${driverRoute?.reason}"
                    )
                    return bulkOutEndpoint != null
                }
            }
        }

        return false
    }

    /**
     * Disconnect from current printer
     */
    @Synchronized
    fun disconnect() = disconnect(currentConnection)

    @Synchronized
    private fun disconnect(expected: UsbDeviceConnection?) {
        if (currentConnection !== expected) return
        val device = currentDevice
        expected?.let { connection ->
            synchronized(connection) {
                if (device != null) {
                    for (i in 0 until device.interfaceCount) {
                        connection.releaseInterface(device.getInterface(i))
                    }
                }
                connection.close()
                currentConnection = null
            }
        }

        currentDevice = null
        bulkOutEndpoint = null
        bulkInEndpoint = null
        ieee1284DeviceId = null
        driverRoute = null
    }

    /**
     * Find bulk transfer endpoints
     */
    private fun findEndpoints(usbInterface: UsbInterface) {
        for (i in 0 until usbInterface.endpointCount) {
            val endpoint = usbInterface.getEndpoint(i)
            when (endpoint.type) {
                UsbConstants.USB_ENDPOINT_XFER_BULK -> {
                    if (endpoint.direction == UsbConstants.USB_DIR_OUT) {
                        bulkOutEndpoint = endpoint
                    } else if (endpoint.direction == UsbConstants.USB_DIR_IN) {
                        bulkInEndpoint = endpoint
                    }
                }
            }
        }
    }

    /**
     * Detect printer protocol based on device descriptors
     */
    private fun detectProtocol(device: UsbDevice): String {
        for (i in 0 until device.interfaceCount) {
            val usbInterface = device.getInterface(i)
            if (usbInterface.interfaceClass == UsbConstants.USB_CLASS_PRINTER) {
                return when (usbInterface.interfaceProtocol) {
                    1 -> "Unidirectional"
                    2 -> "Bidirectional"
                    3 -> "IEEE 1284.4"
                    else -> "Unknown"
                }
            }
        }
        return "Unknown"
    }

    /**
     * Parse printer status response
     */
    private fun parsePrinterStatus(data: ByteArray): PrinterDeviceStatus {
        // Simplified status parsing - actual implementation would depend on printer protocol
        return PrinterDeviceStatus(
            isOnline = data.isNotEmpty(),
            isReady = data.getOrNull(0)?.toInt()?.and(0x10) != 0,
            paperOut = data.getOrNull(0)?.toInt()?.and(0x01) != 0,
            paperJam = data.getOrNull(0)?.toInt()?.and(0x02) != 0,
            coverOpen = data.getOrNull(0)?.toInt()?.and(0x04) != 0,
            tonerLow = data.getOrNull(0)?.toInt()?.and(0x08) != 0,
            errorCode = if (data.size > 1) data[1].toInt() else null
        )
    }

    private fun hasLegacyPrintInterface(device: android.hardware.usb.UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == android.hardware.usb.UsbConstants.USB_CLASS_PRINTER &&
                iface.interfaceSubclass == 1 && iface.interfaceProtocol in 1..3
            ) return true
        }
        return false
    }

    /** Driverless path for IPP-over-USB-only printers: render to PWG raster and post. */
    private suspend fun printViaIppOverUsb(
        device: android.hardware.usb.UsbDevice,
        job: PrintJob,
        settings: PrintSettings
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val transport = com.cprint.app.driver.ipp.IppUsbTransport.open(usbManager, device)
            ?: return@withContext Result.failure(IllegalStateException("无法打开 IPP-over-USB 通道，请重新插拔打印机"))
        val job2 = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        try {
            val printer = com.cprint.app.driver.ipp.IppUsbPrinter(transport)
            _printProgress.value = 0
            val pagesToPrint = settings.pageRange?.toPageIndexes(job.totalPages) ?: (0 until job.totalPages).toList()
            val renderPage: suspend (index: Int, widthPx: Int, heightPx: Int) -> android.graphics.Bitmap = { index, widthPx, heightPx ->
                when (job.documentType) {
                    "application/pdf" -> {
                        context.contentResolver.openFileDescriptor(Uri.parse(job.documentUri), "r")!!.use { pfd ->
                            android.graphics.pdf.PdfRenderer(pfd).use { renderer ->
                                renderer.openPage(pagesToPrint[index]).use { page ->
                                    val bitmap = android.graphics.Bitmap.createBitmap(widthPx, heightPx, android.graphics.Bitmap.Config.ARGB_8888)
                                    bitmap.eraseColor(android.graphics.Color.WHITE)
                                    page.render(
                                        bitmap, null,
                                        PrintDriverEngine.pageToRasterMatrix(
                                            page.width, page.height, widthPx, heightPx, settings.orientation
                                        ),
                                        android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_PRINT
                                    )
                                    bitmap
                                }
                            }
                        }
                    }
                    else -> throw IllegalArgumentException("IPP 直连暂只支持 PDF，图片请转 PDF 后打印")
                }
            }
            val result = printer.print(
                pageCount = pagesToPrint.size,
                settings = settings,
                jobName = job.documentName,
                checkActive = { job2?.ensureActive(); check(!isCancelled) { "打印已取消" } },
                renderPage = renderPage
            )
            _printProgress.value = 100
            Timber.d("IPP print ok: ${result.statusText}, ${result.bytesSent} bytes")
            Result.success(Unit)
        } finally {
            transport.close()
        }
    }

    /**
     * Prepare print data based on document type and settings
     */
    private suspend fun preparePrintData(job: PrintJob, settings: PrintSettings): ByteArray {
        return when {
            job.documentType == "application/pdf" -> preparePdfData(job, settings)
            job.documentType.startsWith("image/") -> prepareImageData(job, settings)
            else -> throw IllegalArgumentException("Unsupported document type: ${job.documentType}")
        }
    }

    private fun requireSupportedRoute(): PrinterDriverRouter.Route {
        val route = driverRoute ?: throw IllegalStateException("尚未识别打印机驱动，请重新连接打印机")
        if (route.family == PrinterDriverRouter.Family.UNSUPPORTED) {
            throw IllegalStateException("暂不支持这台打印机: ${route.reason}")
        }
        return route
    }

    /**
     * Renders the selected PDF pages through the routed native driver.
     */
    private suspend fun preparePdfData(job: PrintJob, settings: PrintSettings): ByteArray {
        android.util.Log.d("UsbPrintRepo", "preparePdfData START for: ${job.documentName}")
        Timber.d("Preparing PDF data for: ${job.documentName}, URI: ${job.documentUri}")

        return try {
            val pagesToPrint = settings.pageRange?.toPageIndexes(job.totalPages)
                ?: (0 until job.totalPages).toList()
            val route = requireSupportedRoute()
            val driverOutput = PrintDriverEngine.renderPdfForUsb(
                context = context,
                documentUri = job.documentUri,
                pageIndexes = pagesToPrint,
                settings = settings,
                route = route
            )
            val result = driverOutput.bytes
            Timber.d("${route.family} driver prepared ${result.size} bytes for ${pagesToPrint.count()} pages; exit=${driverOutput.exitCode}")
            dumpDriverOutput(route, result)
            result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e("UsbPrintRepo", "preparePdfData EXCEPTION: ${e.message}", e)
            Timber.e(e, "Failed to prepare PDF data: ${e.message}")
            throw IllegalStateException("驱动未能生成打印数据: ${e.message}", e)
        }
    }

    /**
     * Decodes an image (honouring EXIF orientation) and sends it through the same
     * driver pipeline as a one-page PDF.
     */
    private suspend fun prepareImageData(job: PrintJob, settings: PrintSettings): ByteArray {
        val route = requireSupportedRoute()
        val source = decodeImage(job.documentUri) ?: throw IllegalStateException("无法读取图片: ${job.documentName}")
        return try {
            val driverOutput = PrintDriverEngine.renderBitmapForUsb(context, source, settings, route)
            val result = driverOutput.bytes
            Timber.d("${route.family} driver prepared ${result.size} bytes for image ${job.documentName}; exit=${driverOutput.exitCode}")
            dumpDriverOutput(route, result)
            result
        } finally {
            source.recycle()
        }
    }

    private fun decodeImage(documentUri: String): Bitmap? {
        val uri = Uri.parse(documentUri)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth.toLong() * bounds.outHeight / (sample.toLong() * sample) > maxImagePixels) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: return null
        val orientation = context.contentResolver.openInputStream(uri)?.use { stream ->
            runCatching { ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
                .getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) bitmap.recycle()
        return rotated
    }

    /** Preserves the exact driver output for diagnosis on a debug build. */
    private fun dumpDriverOutput(route: PrinterDriverRouter.Route, result: ByteArray) {
        if (!com.cprint.app.BuildConfig.DEBUG) return
        try {
            val debugFile = java.io.File(context.getExternalFilesDir(null), "cprint_${route.family.name.lowercase()}_data.bin")
            debugFile.writeBytes(result)
            android.util.Log.d("UsbPrintRepo", "${route.family} driver data dumped to: ${debugFile.absolutePath} (${result.size} bytes)")
        } catch (e: Exception) {
            android.util.Log.e("UsbPrintRepo", "Failed to dump debug file: ${e.message}")
        }
    }

    /**
     * Try to auto-reconnect to a USB printer
     * Called when connection is lost (e.g., after app restart)
     */
    private fun tryAutoReconnect(): Boolean {
        android.util.Log.d("UsbPrintRepo", "tryAutoReconnect START")
        try {
            val devices = usbManager.deviceList.values
            android.util.Log.d("UsbPrintRepo", "Found ${devices.size} USB devices")

            devices.forEach { device ->
                val isPrinter = (0 until device.interfaceCount).any { i ->
                    device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_PRINTER
                }
                val hasPermission = usbManager.hasPermission(device)
                android.util.Log.d("UsbPrintRepo", "Device: ${device.deviceName}, isPrinter=$isPrinter, hasPermission=$hasPermission")
            }

            // Match the same devices accepted by USB discovery. Some vendor
            // devices do not expose USB_CLASS_PRINTER but are supported by a
            // known driver route, so restricting this to the class alone makes
            // system-print jobs fail after the process is recreated.
            val printerDevice = devices.firstOrNull { device ->
                val isPrinter = (0 until device.interfaceCount).any { i ->
                    device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_PRINTER
                }
                (isPrinter || KnownPrinters.findPrinter(device.vendorId, device.productId) != null) &&
                    usbManager.hasPermission(device)
            }

            printerDevice?.let { device ->
                android.util.Log.d("UsbPrintRepo", "Found printer device for auto-reconnect: ${device.deviceName}")
                val connection = usbManager.openDevice(device)
                if (connection != null) {
                    android.util.Log.d("UsbPrintRepo", "Device opened, attempting to connect...")
                    val success = connect(device, connection)
                    if (success) {
                        android.util.Log.d("UsbPrintRepo", "Auto-reconnect successful for ${device.deviceName}")
                        return true
                    } else {
                        android.util.Log.e("UsbPrintRepo", "Failed to claim interface during auto-reconnect")
                        connection.close()
                    }
                } else {
                    android.util.Log.e("UsbPrintRepo", "Failed to open device during auto-reconnect")
                }
            } ?: run {
                android.util.Log.w("UsbPrintRepo", "No printer device found with permission for auto-reconnect")
            }
        } catch (e: Exception) {
            android.util.Log.e("UsbPrintRepo", "Exception during auto-reconnect: ${e.message}", e)
        }
        android.util.Log.d("UsbPrintRepo", "tryAutoReconnect FAILED")
        return false
    }


    companion object {
        private const val MAX_IMAGE_PIXELS = 24_000_000L
    }
}
