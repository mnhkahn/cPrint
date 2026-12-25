package com.cprint.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.pdf.PdfRenderer
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterInfo
import android.print.PrinterId
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.cprint.app.R
import com.cprint.app.analytics.DocumentSource
import com.cprint.app.domain.model.ColorMode
import com.cprint.app.domain.model.DuplexMode
import com.cprint.app.domain.model.KnownPrinters
import com.cprint.app.domain.model.Orientation
import com.cprint.app.domain.model.PaperSize
import com.cprint.app.domain.model.PageRange as CPrintPageRange
import com.cprint.app.domain.model.PrintQuality
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.domain.repository.UsbPrintRepository
import com.cprint.app.domain.usecase.print.CreatePrintJobUseCase
import com.cprint.app.presentation.preview.PrintPreviewActivity
import com.cprint.app.util.UsbUtils
import com.google.gson.Gson
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentHashMap.newKeySet
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Android system print-service bridge for cPrint USB printers.
 *
 * The platform owns the print dialog and passes a rendered PDF to this service
 * after a cPrint printer is selected. We persist that PDF in private cache and
 * send it through the existing cPrint job and USB-driver pipeline.
 */
@AndroidEntryPoint
class CPrintPrintService : PrintService() {

    @Inject lateinit var createPrintJob: CreatePrintJobUseCase
    @Inject lateinit var usbPrintRepository: UsbPrintRepository
    @Inject lateinit var executionGuard: PrintExecutionGuard

    // PrintJob and PrintDocument enforce main-thread access, even for getters.
    // Only file/PDF work and the USB pipeline may run on IO.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val printerIdByLocalId = ConcurrentHashMap<String, PrinterId>()
    private val activeJobs = ConcurrentHashMap<String, Job>()
    // Print framework callbacks are not guaranteed to be delivered only once.
    // Keep this separate from activeJobs so the check-and-add is atomic.
    private val enqueuedSystemJobIds = newKeySet<String>()
    private val printMutex = Mutex()
    private var printingJobId: String? = null

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession =
        CPrintPrinterDiscoverySession()

    override fun onPrintJobQueued(printJob: PrintJob) {
        val key = printJob.id.toString()
        if (!enqueuedSystemJobIds.add(key)) {
            Timber.w("Ignoring duplicate callback for system print job $key")
            return
        }
        activeJobs[key] = serviceScope.launch {
            printMutex.withLock {
                printingJobId = key
                try {
                    processPrintJob(printJob)
                } finally {
                    printingJobId = null
                }
            }
        }.also { job ->
            job.invokeOnCompletion {
                activeJobs.remove(key)
                enqueuedSystemJobIds.remove(key)
            }
        }
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        val key = printJob.id.toString()
        // Cancelling a waiting job must not stop another job's USB transfer.
        if (printingJobId == key) {
            serviceScope.launch { usbPrintRepository.cancelPrint() }
        }
        activeJobs[key]?.cancel()
        printJob.cancel()
    }

    override fun onDestroy() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
        enqueuedSystemJobIds.clear()
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun processPrintJob(systemJob: PrintJob) {
        var savedPdf: File? = null
        try {
            if (!systemJob.isQueued || !systemJob.start()) return

            val info = systemJob.info
            val docName = info.label.ifBlank { "document.pdf" }
            // Obtain the descriptor on Main, but consume its pipe on IO.
            val data = checkNotNull(systemJob.document.data) { "The system print document is unavailable" }
            val file = withContext(Dispatchers.IO) {
                pruneOldSystemPrintFiles()
                val target = createSystemPrintFile(docName)
                savedPdf = target
                ParcelFileDescriptor.AutoCloseInputStream(data).use { input ->
                    FileOutputStream(target).use { destination -> input.copyTo(destination) }
                }
                check(target.length() > 0L) { "The system print document is empty" }
                getPdfPageCount(target)
                target
            }
            val settings = info.attributes.toPrintSettings().copy(
                copies = info.copies.coerceAtLeast(1),
                pageRange = info.pages.toCPrintPageRange()
            )
            val documentUri = FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                file
            ).toString()

            val previewIntent = PrintPreviewActivity.createIntent(this, documentUri).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra("document_source", DocumentSource.SYSTEM_PRINT.name)
                putExtra(PrintPreviewActivity.EXTRA_INITIAL_SETTINGS, Gson().toJson(settings))
            }
            postHandoffNotification(docName, previewIntent)
            runCatching { startActivity(previewIntent) }
                .onFailure { Timber.w(it, "Unable to launch preview directly from background print service") }

            if (!systemJob.isCancelled) {
                systemJob.setProgress(1f)
                systemJob.complete()
            }
        } catch (error: CancellationException) {
            savedPdf?.delete()
            systemJob.cancel()
            throw error
        } catch (error: Exception) {
            savedPdf?.delete()
            Timber.e(error, "System print job failed")
            if (!systemJob.isCancelled) {
                systemJob.fail(error.message ?: "Unable to process print job")
            }
        }
    }

    private fun createSystemPrintFile(label: String): File {
        val dir = File(filesDir, SYSTEM_PRINT_DIR).apply { mkdirs() }
        val sanitized = label.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            .trim('_')
            .ifBlank { "document" }
        val base = if (sanitized.endsWith(".pdf", ignoreCase = true)) {
            sanitized.dropLast(4)
        } else {
            sanitized
        }.take(48)
        return File(dir, "${base}-${System.currentTimeMillis()}.pdf")
    }

    private fun pruneOldSystemPrintFiles() {
        val dir = File(filesDir, SYSTEM_PRINT_DIR)
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: return
        val cutoff = System.currentTimeMillis() - SYSTEM_PRINT_RETENTION_MS
        files.forEachIndexed { index, file ->
            if (index >= MAX_SYSTEM_PRINT_FILES || file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }

    private fun postHandoffNotification(documentName: String, previewIntent: Intent) {
        runCatching {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    HANDOFF_CHANNEL_ID,
                    "系统打印预览提醒",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
            val pendingIntent = PendingIntent.getActivity(
                this,
                documentName.hashCode(),
                previewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(this, HANDOFF_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_print)
                .setContentTitle("已接收打印文档，点击预览并打印")
                .setContentText(documentName)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            manager.notify(HANDOFF_NOTIFICATION_ID, notification)
        }.onFailure { Timber.w(it, "Failed to post system print handoff notification") }
    }

    private fun getPdfPageCount(file: File): Int =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer -> renderer.pageCount.coerceAtLeast(1) }
        }

    private fun PrintAttributes.toPrintSettings(): PrintSettings = PrintSettings(
        copies = 1,
        paperSize = mediaSize.toCPrintPaperSize(),
        orientation = if (mediaSize?.isPortrait == false) Orientation.LANDSCAPE else Orientation.PORTRAIT,
        colorMode = if (colorMode == PrintAttributes.COLOR_MODE_MONOCHROME) ColorMode.GRAYSCALE else ColorMode.COLOR,
        duplexMode = when (duplexMode) {
            PrintAttributes.DUPLEX_MODE_LONG_EDGE -> DuplexMode.LONG_EDGE
            PrintAttributes.DUPLEX_MODE_SHORT_EDGE -> DuplexMode.SHORT_EDGE
            else -> DuplexMode.SINGLE
        },
        quality = PrintQuality.NORMAL
    )

    private fun PrintAttributes.MediaSize?.toCPrintPaperSize(): PaperSize = when (this?.id) {
        PrintAttributes.MediaSize.ISO_A3.id -> PaperSize.A3
        PrintAttributes.MediaSize.ISO_A5.id -> PaperSize.A5
        PrintAttributes.MediaSize.NA_LETTER.id -> PaperSize.LETTER
        PrintAttributes.MediaSize.NA_LEGAL.id -> PaperSize.LEGAL
        else -> PaperSize.A4
    }

    private fun Array<PageRange>?.toCPrintPageRange(): CPrintPageRange? {
        if (isNullOrEmpty() || any { it == PageRange.ALL_PAGES }) return null
        val value = joinToString(",") { range ->
            if (range.start == range.end) "${range.start + 1}" else "${range.start + 1}-${range.end + 1}"
        }
        return CPrintPageRange.parse(value)
    }

    private inner class CPrintPrinterDiscoverySession : PrinterDiscoverySession() {
        override fun onStartPrinterDiscovery(priorityList: MutableList<PrinterId>) {
            addPrinters(discoverPrinters(priorityList))
        }

        override fun onStopPrinterDiscovery() = Unit

        override fun onValidatePrinters(printerIds: MutableList<PrinterId>) {
            updateRequestedPrinters(printerIds)
        }

        override fun onStartPrinterStateTracking(printerId: PrinterId) {
            updateRequestedPrinters(listOf(printerId))
        }

        private fun updateRequestedPrinters(ids: List<PrinterId>) {
            val available = discoverPrinters(ids).filter { it.id in ids }
            val unavailable = ids.filter { id -> available.none { it.id == id } }.map { id ->
                PrinterInfo.Builder(id, resolveUnavailablePrinterName(id), PrinterInfo.STATUS_UNAVAILABLE)
                    .setDescription("Printer disconnected; reconnect USB")
                    .setCapabilities(buildCapabilities(id))
                    .build()
            }
            addPrinters(available + unavailable)
        }

        override fun onStopPrinterStateTracking(printerId: PrinterId) = Unit

        override fun onDestroy() {
            printerIdByLocalId.clear()
        }
    }

    private fun discoverPrinters(requestedIds: List<PrinterId> = emptyList()): List<PrinterInfo> {
        val usbManager = getSystemService(USB_SERVICE) as UsbManager
        val devices = usbManager.deviceList.values.filter(::isSupportedPrinter)
        return devices
            .map { device ->
                // USB bus paths change after reconnecting. The spooler persists
                // this ID and may track it before starting discovery.
                val baseId = "${device.vendorId}:${device.productId}"
                val sameModelCount = devices.count {
                    it.vendorId == device.vendorId && it.productId == device.productId
                }
                val localId = if (sameModelCount == 1) baseId else "$baseId:${device.deviceName}"
                val printerId = printerIdByLocalId.getOrPut(localId) { generatePrinterId(localId) }
                val name = resolvePrinterName(usbManager, device, baseId)
                // A physically attached printer must remain selectable. Reporting it
                // as STATUS_UNAVAILABLE when USB permission has not yet been
                // granted makes Android render it in the list but disable taps,
                // leaving the user with no path to start a print job.
                PrinterInfo.Builder(printerId, name, PrinterInfo.STATUS_IDLE)
                    .setDescription(if (usbManager.hasPermission(device)) "Connected via USB" else "Open the print service app to grant USB access")
                    .setCapabilities(buildCapabilities(printerId))
                    .build()
            }.let { printers ->
                // Keep IDs saved by older releases usable after a USB reconnect.
                // Alias only when VID/PID identifies one attached printer.
                val aliases = requestedIds.filter { requested -> printers.none { it.id == requested } }
                    .mapNotNull { requested ->
                        val prefix = requested.localId.split(":").take(2).joinToString(":")
                        val match = printers.singleOrNull {
                            it.id.localId.split(":").take(2).joinToString(":") == prefix
                        } ?: return@mapNotNull null
                        PrinterInfo.Builder(requested, match.name, match.status)
                            .setDescription(match.description.orEmpty())
                            .setCapabilities(buildCapabilities(requested))
                            .build()
                    }
                // Do not list the same physical printer twice when migrating a
                // favorite saved under the old bus-path ID.
                printers.filter { printer ->
                    aliases.none { alias ->
                        alias.id.localId.substringBefore(":/") == printer.id.localId
                    }
                } + aliases
            }
    }

    private fun isSupportedPrinter(device: UsbDevice): Boolean =
        (0 until device.interfaceCount).any { index ->
            device.getInterface(index).interfaceClass == UsbConstants.USB_CLASS_PRINTER
        } || KnownPrinters.findPrinter(device.vendorId, device.productId) != null

    private fun buildCapabilities(printerId: PrinterId): PrinterCapabilitiesInfo =
        PrinterCapabilitiesInfo.Builder(printerId)
            .addMediaSize(PrintAttributes.MediaSize.ISO_A4, true)
            .addMediaSize(PrintAttributes.MediaSize.ISO_A5, false)
            .addMediaSize(PrintAttributes.MediaSize.NA_LETTER, false)
            .addResolution(PrintAttributes.Resolution("cprint-300dpi", "300 DPI", 300, 300), true)
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .setColorModes(
                PrintAttributes.COLOR_MODE_COLOR or PrintAttributes.COLOR_MODE_MONOCHROME,
                PrintAttributes.COLOR_MODE_COLOR
            )
            .setDuplexModes(
                PrintAttributes.DUPLEX_MODE_NONE or PrintAttributes.DUPLEX_MODE_LONG_EDGE or PrintAttributes.DUPLEX_MODE_SHORT_EDGE,
                PrintAttributes.DUPLEX_MODE_NONE
            )
            .build()

    private fun resolvePrinterName(usbManager: UsbManager, device: UsbDevice, baseId: String): String {
        KnownPrinters.findExactPrinter(device.vendorId, device.productId)?.let { exact ->
            return "${exact.manufacturer} ${exact.model}".also { cachePrinterName(baseId, it) }
        }
        val usbDisplayName = buildUsbDisplayName(
            runCatching { device.manufacturerName }.getOrNull(),
            runCatching { device.productName }.getOrNull()
        )
        if (usbDisplayName != null) {
            return usbDisplayName.also { cachePrinterName(baseId, it) }
        }
        getCachedPrinterName(baseId)?.let { return it }
        if (runCatching { usbManager.hasPermission(device) }.getOrDefault(false)) {
            val ieeeName = runCatching {
                usbManager.openDevice(device)?.let { conn ->
                    try {
                        UsbUtils.readIeee1284DeviceId(device, conn)?.let(UsbUtils::parseIeee1284ModelName)
                    } finally {
                        conn.close()
                    }
                }
            }.getOrNull()
            if (!ieeeName.isNullOrBlank()) {
                return ieeeName.also { cachePrinterName(baseId, it) }
            }
        }
        KnownPrinters.findPrinter(device.vendorId, device.productId)?.let { fallback ->
            return "${fallback.manufacturer} ${fallback.model}".also { cachePrinterName(baseId, it) }
        }
        return GENERIC_PRINTER_NAME
    }

    private fun buildUsbDisplayName(manufacturer: String?, product: String?): String? {
        val cleanProduct = product?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val cleanManufacturer = manufacturer?.trim()?.takeIf { it.isNotBlank() }
        return when {
            cleanManufacturer == null -> cleanProduct
            cleanProduct.startsWith(cleanManufacturer, ignoreCase = true) -> cleanProduct
            else -> "$cleanManufacturer $cleanProduct"
        }
    }

    private fun resolveUnavailablePrinterName(printerId: PrinterId): String {
        val parts = printerId.localId.split(":")
        if (parts.size >= 2) {
            val vid = parts[0].toIntOrNull()
            val pid = parts[1].toIntOrNull()
            if (vid != null && pid != null) {
                val baseId = "$vid:$pid"
                getCachedPrinterName(baseId)?.let { return it }
                KnownPrinters.findExactPrinter(vid, pid)?.let { return "${it.manufacturer} ${it.model}" }
                KnownPrinters.findPrinter(vid, pid)?.let { return "${it.manufacturer} ${it.model}" }
            }
        }
        return GENERIC_PRINTER_NAME
    }

    private fun cachePrinterName(baseId: String, name: String) {
        if (name.isBlank() || name == GENERIC_PRINTER_NAME) return
        runCatching {
            getSharedPreferences(PRINTER_NAMES_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(baseId, name)
                .apply()
        }
    }

    private fun getCachedPrinterName(baseId: String): String? =
        runCatching {
            getSharedPreferences(PRINTER_NAMES_PREFS, Context.MODE_PRIVATE)
                .getString(baseId, null)
                ?.takeIf { it.isNotBlank() && it != GENERIC_PRINTER_NAME }
        }.getOrNull()

    private companion object {
        const val GENERIC_PRINTER_NAME = "USB printer"
        const val PRINTER_NAMES_PREFS = "cprint_printer_names"
        const val SYSTEM_PRINT_DIR = "system-print-jobs"
        const val MAX_SYSTEM_PRINT_FILES = 15
        const val SYSTEM_PRINT_RETENTION_MS = 24 * 60 * 60 * 1000L
        const val HANDOFF_CHANNEL_ID = "system_print_handoff_channel"
        const val HANDOFF_NOTIFICATION_ID = 1003
    }
}
