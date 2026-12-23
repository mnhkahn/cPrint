package com.cprint.app.driver.ipp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.cprint.app.domain.model.ColorMode
import com.cprint.app.domain.model.Orientation
import timber.log.Timber
import java.io.ByteArrayOutputStream

/**
 * Drives one IPP-over-USB printer: renders pages to PWG Raster, wraps them in a
 * single Print-Job and posts them over the USB HTTP channel.
 */
class IppUsbPrinter(private val transport: IppUsbTransport) {

    class Result(val bytesSent: Int, val statusText: String)

    /**
     * Prints [renderPage]'s already-rasterized bitmaps (portrait sheet order, same
     * convention as every other family) as one PWG Raster Print-Job.
     * [onProgress] unused here; rendering contributes up to [renderShare] of progress
     * via the caller's own reporting.
     */
    suspend fun print(
        pageCount: Int,
        settings: com.cprint.app.domain.model.PrintSettings,
        jobName: String,
        userName: String = "cPrint",
        dpi: Int = 300,
        renderShare: Int = 40,
        checkActive: () -> Unit,
        renderPage: suspend (index: Int, widthPx: Int, heightPx: Int) -> Bitmap
    ): Result {
        val widthPx = (settings.paperSize.widthMm / 25.4f * dpi).toInt()
        val heightPx = (settings.paperSize.heightMm / 25.4f * dpi).toInt()
        val color = settings.colorMode == ColorMode.COLOR
        val format = if (color) CupsPixelFormatCompat.RGB8 else CupsPixelFormatCompat.K1

        val document = ByteArrayOutputStream(2 * 1024 * 1024)
        for (index in 0 until pageCount) {
            checkActive()
            val bitmap = renderPage(index, widthPx, heightPx)
            try {
                val header = PwgRasterWriter.header(bitmap.width, bitmap.height, dpi, color, settings.paperSize.value)
                PwgRasterWriter.startPage(document, header)
                PwgRasterWriter.writeRows(document, bitmap, format)
            } finally {
                bitmap.recycle()
            }
        }
        val raster = document.toByteArray()
        if (raster.isEmpty()) throw IllegalStateException("PWG 光栅为空")

        val request = IppEncoder.printJob(
            printerUri = "ipp://localhost/ipp/print",
            jobName = jobName,
            userName = userName,
            copies = settings.copies,
            document = raster
        )
        Timber.d("IPP: posting ${request.size} bytes (${raster.size} raster) for $pageCount page(s)")
        val response = transport.post("/ipp/print", "application/ipp", request, checkActive)
        val status = IppEncoder.responseStatusCode(response.body)
            ?: throw IllegalStateException("IPP 响应无法解析（HTTP ${response.status}）")
        if (!IppEncoder.isOk(status)) throw IllegalStateException(IppEncoder.statusText(status))
        return Result(bytesSent = request.size, statusText = IppEncoder.statusText(status))
    }
}

/** Local alias so this file does not pull the raster enum's companion internals. */
private typealias CupsPixelFormatCompat = com.cprint.app.driver.raster.CupsPixelFormat
