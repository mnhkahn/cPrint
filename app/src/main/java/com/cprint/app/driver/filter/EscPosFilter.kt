package com.cprint.app.driver.filter

import android.graphics.Bitmap
import com.cprint.app.domain.model.PaperSize
import com.cprint.app.domain.model.PrintSettings
import java.io.File
import com.cprint.app.driver.PrinterDriverRouter.Route
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.OutputStream

/**
 * ESC/POS for thermal receipt printers (Epson TM, Rongta, Xprinter, Gprinter, …):
 * ESC @ init, GS ( L paper-size, per band GS v 0 monochrome raster, then paper cut.
 * Encodes in-process — no native driver is involved.
 */
class EscPosFilter : DriverFilter {
    override val internal: Boolean get() = true

    override fun plan(library: File, route: Route, settings: PrintSettings): DriverFilter.Plan {
        val dotsPerLine = when (settings.paperSize) {
            PaperSize.A5, PaperSize.A4 -> 576 // 80mm head at default 576-dot width
            else -> 384 // 58mm head
        }
        return DriverFilter.Plan(
            argv = arrayOf(ESC_POS_SYNTHETIC),
            env = emptyMap(),
            dpiX = DPI, dpiY = DPI,
            widthPx = dotsPerLine,
            heightPx = (settings.paperSize.heightMm / 25.4f * DPI).toInt()
        )
    }

    override suspend fun writePage(bitmap: Bitmap, io: DriverFilter.Io, plan: DriverFilter.Plan, pageIndex: Int) {
        io.stdin.write(ESC_AT)
        if (pageIndex == 0) io.stdin.write(paperSizeCommand(plan.widthPx))
        writeRaster(io.stdin, bitmap, plan.widthPx)
        io.stdin.write(FEED_LINES)
    }

    override suspend fun finish(io: DriverFilter.Io, plan: DriverFilter.Plan) {
        // Full cut at the current position (supported by most receipt heads; ignored otherwise).
        io.stdin.write(CUT_FULL)
    }

    internal fun paperSizeCommand(widthDots: Int): ByteArray = byteArrayOf(
        0x1D, 0x28, 0x4C, 0x04, 0x00, 0x30, 0x41, (widthDots and 0xff).toByte(), (widthDots shr 8 and 0xff).toByte()
    )

    /**
     * Band-at-a-time GS v 0 raster: m=0 (normal, monochrome), one bitmap per
     * [BAND_HEIGHT]-row band so large pages stream instead of buffering whole pages.
     */
    internal suspend fun writeRaster(output: OutputStream, bitmap: Bitmap, widthDots: Int) {
        val width = minOf(bitmap.width, widthDots)
        val height = bitmap.height
        val rowBytes = (width + 7) / 8
        val pixels = IntArray(width)
        val row = ByteArray(rowBytes)
        var y = 0
        while (y < height) {
            currentCoroutineContext().ensureActive()
            val bandRows = minOf(BAND_HEIGHT, height - y)
            output.write(byteArrayOf(0x1D, 0x76, 0x30, 0x00, (rowBytes and 0xff).toByte(), (rowBytes shr 8 and 0xff).toByte(), (bandRows and 0xff).toByte(), (bandRows shr 8 and 0xff).toByte()))
            for (bandRow in 0 until bandRows) {
                bitmap.getPixels(pixels, 0, width, 0, y + bandRow, width, 1)
                java.util.Arrays.fill(row, 0)
                for (x in 0 until width) {
                    val pixel = pixels[x]
                    val luminance = (299 * (pixel ushr 16 and 0xff) + 587 * (pixel ushr 8 and 0xff) + 114 * (pixel and 0xff) + 500) / 1000
                    if (luminance < 128) row[x shr 3] = (row[x shr 3].toInt() or (0x80 ushr (x and 7))).toByte()
                }
                output.write(row)
            }
            y += bandRows
        }
    }

    companion object {
        /** Marks plans that never touch a native library. */
        const val ESC_POS_SYNTHETIC = "internal://escpos"

        private const val DPI = 203 // 8 dots/mm standard thermal head
        private const val BAND_HEIGHT = 256

        private val ESC_AT = byteArrayOf(0x1B, 0x40)
        private val FEED_LINES = byteArrayOf(0x1B, 0x64, 0x03)
        private val CUT_FULL = byteArrayOf(0x1D, 0x56, 0x42, 0x00)
    }
}
