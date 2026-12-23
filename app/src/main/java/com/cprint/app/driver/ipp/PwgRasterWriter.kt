package com.cprint.app.driver.ipp

import android.graphics.Bitmap
import com.cprint.app.driver.raster.CupsPageHeader
import com.cprint.app.driver.raster.CupsPixelFormat
import com.cprint.app.driver.raster.ORDER_CHUNKY
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.OutputStream

/**
 * PWG Raster (PWG 5102.4) producer for IPP Everywhere printers.
 *
 * The container is the same 1796-byte big-endian header as CUPS Raster v2
 * with the `RaS2` magic, but the body is uncompressed chunky rows and the
 * header must carry `MediaClass=PwgRaster` plus the PWG flag word in
 * cupsInteger[0] (bit 0: WithHwResolution, bit 1: RenderPath96Bit, …).
 */
object PwgRasterWriter {
    const val FLAG_WITH_HW_RESOLUTION = 0x1

    /** Header for one page of [widthPx]x[heightPx] at [dpi], K1 or RGB8. */
    fun header(widthPx: Int, heightPx: Int, dpi: Int, color: Boolean, pageSizeName: String): CupsPageHeader {
        val format = if (color) CupsPixelFormat.RGB8 else CupsPixelFormat.K1
        return CupsPageHeader(
            mediaClass = "PwgRaster",
            duplex = false,
            hwResolution = intArrayOf(dpi, dpi),
            pageSize = floatArrayOf(widthPx * 72f / dpi, heightPx * 72f / dpi),
            cupsWidth = widthPx,
            cupsHeight = heightPx,
            cupsBitsPerColor = format.bitsPerColor,
            cupsBitsPerPixel = format.bitsPerPixel,
            cupsBytesPerLine = format.bytesPerLine(widthPx, ORDER_CHUNKY),
            cupsColorOrder = ORDER_CHUNKY,
            cupsColorSpace = format.colorSpace,
            cupsNumColors = format.colors,
            cupsPageSizeName = pageSizeName,
            cupsInteger = IntArray(16).also { it[0] = FLAG_WITH_HW_RESOLUTION },
            cupsRowStep = 0
        ).also { it.cupsPageSize = floatArrayOf(it.pageSize[0], it.pageSize[1]) }
    }

    /** Writes the magic + header for one page; call once per page before its rows. */
    fun startPage(output: OutputStream, header: CupsPageHeader) {
        output.write(CupsPageHeader.MAGIC.toByteArray(Charsets.US_ASCII))
        output.write(header.encode())
    }

    /** Encodes the bitmap as uncompressed rows in the header's pixel format. */
    suspend fun writeRows(output: OutputStream, bitmap: Bitmap, format: CupsPixelFormat) {
        val width = bitmap.width
        val stripe = 16
        val pixels = IntArray(width * stripe)
        val bytes = ByteArray(format.bytesPerLine(width, ORDER_CHUNKY) * stripe)
        val lineBytes = format.bytesPerLine(width, ORDER_CHUNKY)
        var y = 0
        while (y < bitmap.height) {
            currentCoroutineContext().ensureActive()
            val rows = minOf(stripe, bitmap.height - y)
            bitmap.getPixels(pixels, 0, width, 0, y, width, rows)
            var offset = 0
            for (row in 0 until rows) {
                offset = writeRawLine(pixels, row * width, width, format, lineBytes, bytes, offset)
            }
            output.write(bytes, 0, offset)
            y += rows
        }
    }

    /** Raw (never run-length-encoded) scanlines, as PWG requires. */
    private fun writeRawLine(pixels: IntArray, base: Int, width: Int, format: CupsPixelFormat, lineBytes: Int, out: ByteArray, start: Int): Int {
        var o = start
        when (format) {
            CupsPixelFormat.K1 -> {
                java.util.Arrays.fill(out, o, o + lineBytes, 0)
                for (x in 0 until width) {
                    val p = pixels[base + x]
                    val luminance = (299 * (p ushr 16 and 0xff) + 587 * (p ushr 8 and 0xff) + 114 * (p and 0xff) + 500) / 1000
                    if (luminance < 128) out[o + (x shr 3)] = (out[o + (x shr 3)].toInt() or (0x80 ushr (x and 7))).toByte()
                }
                o += lineBytes
            }
            CupsPixelFormat.RGB8 -> {
                for (x in 0 until width) {
                    val p = pixels[base + x]
                    out[o++] = (p ushr 16 and 0xff).toByte()
                    out[o++] = (p ushr 8 and 0xff).toByte()
                    out[o++] = (p and 0xff).toByte()
                }
            }
            else -> error("PWG writer supports K1 and RGB8 only")
        }
        return o
    }
}
