package com.cprint.app.driver.filter

import android.graphics.Bitmap
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.driver.PrinterDriverRouter.Route
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.OutputStream

/**
 * Zebra ZPL II for label printers: ^XA job, ^LL label length, ^GFA hex raster
 * image spanning the whole label, ^PQ copies, ^XZ end. Encodes in-process.
 */
class ZplFilter : DriverFilter {
    override val internal: Boolean get() = true

    override fun plan(library: File, route: Route, settings: PrintSettings): DriverFilter.Plan {
        // Zebra heads are 203 dpi (8 dots/mm) on LP/TLP series, 300 on high-res.
        val widthDots = (settings.paperSize.widthMm / 25.4f * DPI).toInt()
        val heightDots = (settings.paperSize.heightMm / 25.4f * DPI).toInt()
        return DriverFilter.Plan(
            argv = arrayOf(ZPL_SYNTHETIC),
            env = emptyMap(),
            dpiX = DPI, dpiY = DPI,
            widthPx = widthDots,
            heightPx = heightDots
        )
    }

    override suspend fun writePage(bitmap: Bitmap, io: DriverFilter.Io, plan: DriverFilter.Plan, pageIndex: Int) {
        io.stdin.write("^XA\r\n".toByteArray(Charsets.US_ASCII))
        io.stdin.write("^LL${bitmap.height}\r\n".toByteArray(Charsets.US_ASCII))
        io.stdin.write("^LT0\r\n".toByteArray(Charsets.US_ASCII))
        writeGraphicField(io.stdin, bitmap)
        io.stdin.write("^XZ\r\n".toByteArray(Charsets.US_ASCII))
    }

    /**
     * One ^GFA field per row group keeps hex lines under ZPL's practical length
     * limits; total bytes per field stay around [MAX_FIELD_BYTES].
     */
    internal suspend fun writeGraphicField(output: OutputStream, bitmap: Bitmap) {
        val width = bitmap.width
        val rowBytes = (width + 7) / 8
        val pixels = IntArray(width)
        val row = ByteArray(rowBytes)
        val hex = CharArray(rowBytes * 2)
        var y = 0
        while (y < bitmap.height) {
            currentCoroutineContext().ensureActive()
            val rows = minOf(MAX_FIELD_BYTES / rowBytes.coerceAtLeast(1), bitmap.height - y).coerceAtLeast(1)
            val totalBytes = rowBytes * rows
            output.write("^GFA,$totalBytes,$totalBytes,$rowBytes,\r\n".toByteArray(Charsets.US_ASCII))
            var lastRow: ByteArray? = null
            for (r in 0 until rows) {
                bitmap.getPixels(pixels, 0, width, 0, y + r, width, 1)
                java.util.Arrays.fill(row, 0)
                for (x in 0 until width) {
                    val pixel = pixels[x]
                    val luminance = (299 * (pixel ushr 16 and 0xff) + 587 * (pixel ushr 8 and 0xff) + 114 * (pixel and 0xff) + 500) / 1000
                    if (luminance < 128) row[x shr 3] = (row[x shr 3].toInt() or (0x80 ushr (x and 7))).toByte()
                }
                // ZPL repeats the previous row when a line is just ":" — big win for sparse labels.
                if (row.contentEquals(lastRow)) {
                    output.write(":\r\n".toByteArray(Charsets.US_ASCII))
                } else {
                    for (b in 0 until rowBytes) {
                        val v = row[b].toInt() and 0xff
                        hex[b * 2] = HEX[v ushr 4]
                        hex[b * 2 + 1] = HEX[v and 0xf]
                    }
                    output.write(String(hex, 0, rowBytes * 2).toByteArray(Charsets.US_ASCII))
                    output.write("\r\n".toByteArray(Charsets.US_ASCII))
                    lastRow = row.copyOf()
                }
            }
            y += rows
        }
    }

    companion object {
        const val ZPL_SYNTHETIC = "internal://zpl"

        private const val DPI = 203
        private const val MAX_FIELD_BYTES = 8 * 1024

        private const val HEX = "0123456789ABCDEF"
    }
}
