package com.cprint.app.driver.raster

import android.graphics.Bitmap
import com.cprint.app.driver.ppd.PpdFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.OutputStream

/** Pixel layouts a PPD can ask for, as a pair of (cupsColorSpace, cupsBitsPerColor). */
const val CSPACE_W = 0
const val CSPACE_RGB = 1
const val CSPACE_K = 3
const val CSPACE_CMYK = 6
const val CSPACE_RGBW = 17
const val ORDER_CHUNKY = 0
const val ORDER_BANDED = 1

enum class CupsPixelFormat(val colorSpace: Int, val bitsPerColor: Int, val colors: Int) {
    K1(CSPACE_K, 1, 1),
    W8(CSPACE_W, 8, 1),
    RGB8(CSPACE_RGB, 8, 3),
    RGBW8(CSPACE_RGBW, 8, 4),
    CMYK8(CSPACE_CMYK, 8, 4);

    val bitsPerPixel: Int get() = colors * bitsPerColor

    /** libcups rejects a header whose cupsBytesPerLine differs from this value. */
    fun bytesPerLine(width: Int, colorOrder: Int): Int =
        if (colorOrder == ORDER_CHUNKY) (width * bitsPerPixel + 7) / 8
        else ((width * bitsPerColor + 7) / 8) * colors

    /** Size of the unit the run-length codec treats as one pixel (libcups' r->bpp). */
    fun rlePixelBytes(colorOrder: Int): Int =
        if (colorOrder == ORDER_CHUNKY) (bitsPerPixel + 7) / 8 else (bitsPerColor + 7) / 8

    companion object {
        fun of(colorSpace: Int, bitsPerColor: Int): CupsPixelFormat? =
            entries.firstOrNull { it.colorSpace == colorSpace && it.bitsPerColor == bitsPerColor }
    }
}

/**
 * The 1796-byte `cups_page_header2_t` of a CUPS Raster v2 (`RaS2`) stream.
 * Every integer and float is stored big-endian on disk; strings are NUL-padded ASCII.
 */
class CupsPageHeader(
    var mediaClass: String = "",
    var mediaColor: String = "",
    var mediaType: String = "",
    var outputType: String = "",
    var advanceDistance: Int = 0,
    var duplex: Boolean = false,
    var hwResolution: IntArray = intArrayOf(300, 300),
    var imagingBoundingBox: IntArray? = null,
    var leadingEdge: Int = 0,
    var margins: IntArray = intArrayOf(0, 0),
    var manualFeed: Boolean = false,
    var mediaPosition: Int = 0,
    var numCopies: Int = 1,
    var orientation: Int = 0,
    var pageSize: FloatArray = floatArrayOf(595f, 842f),
    var tumble: Boolean = false,
    var cupsWidth: Int = 0,
    var cupsHeight: Int = 0,
    var cupsMediaType: Int = 0,
    var cupsBitsPerColor: Int = 8,
    var cupsBitsPerPixel: Int = 24,
    var cupsBytesPerLine: Int = 0,
    var cupsColorOrder: Int = ORDER_CHUNKY,
    var cupsColorSpace: Int = CSPACE_RGB,
    var cupsCompression: Int = 0,
    var cupsRowCount: Int = 0,
    var cupsRowFeed: Int = 0,
    var cupsRowStep: Int = 0,
    var cupsNumColors: Int = 3,
    var cupsBorderlessScalingFactor: Float = 1f,
    var cupsPageSize: FloatArray = floatArrayOf(595f, 842f),
    var cupsImagingBBox: FloatArray? = null,
    val cupsInteger: IntArray = IntArray(16),
    val cupsReal: FloatArray = FloatArray(16),
    val cupsString: Array<String> = Array(16) { "" },
    var cupsMarkerType: String = "",
    var cupsRenderingIntent: String = "",
    var cupsPageSizeName: String = ""
) {
    fun encode(): ByteArray {
        val out = ByteArray(HEADER_SIZE)
        putString(out, 0, mediaClass); putString(out, 64, mediaColor)
        putString(out, 128, mediaType); putString(out, 192, outputType)
        putInt(out, 256, advanceDistance); putInt(out, 260, 0); putInt(out, 264, 0); putInt(out, 268, 0)
        putInt(out, 272, duplex.toInt())
        putInt(out, 276, hwResolution[0]); putInt(out, 280, hwResolution[1])
        imagingBoundingBox?.let { box -> box.forEachIndexed { i, v -> putInt(out, 284 + i * 4, v) } }
        putInt(out, 300, 0); putInt(out, 304, 0); putInt(out, 308, leadingEdge)
        putInt(out, 312, margins[0]); putInt(out, 316, margins[1])
        putInt(out, 320, manualFeed.toInt()); putInt(out, 324, mediaPosition); putInt(out, 328, 0)
        putInt(out, 332, 0); putInt(out, 336, 0); putInt(out, 340, numCopies); putInt(out, 344, orientation)
        putInt(out, 348, 0)
        putInt(out, 352, pageSize[0].toInt()); putInt(out, 356, pageSize[1].toInt())
        putInt(out, 360, 0); putInt(out, 364, 0); putInt(out, 368, tumble.toInt())
        putInt(out, 372, cupsWidth); putInt(out, 376, cupsHeight); putInt(out, 380, cupsMediaType)
        putInt(out, 384, cupsBitsPerColor); putInt(out, 388, cupsBitsPerPixel); putInt(out, 392, cupsBytesPerLine)
        putInt(out, 396, cupsColorOrder); putInt(out, 400, cupsColorSpace); putInt(out, 404, cupsCompression)
        putInt(out, 408, cupsRowCount); putInt(out, 412, cupsRowFeed); putInt(out, 416, cupsRowStep)
        putInt(out, 420, cupsNumColors)
        putFloat(out, 424, cupsBorderlessScalingFactor)
        putFloat(out, 428, cupsPageSize[0]); putFloat(out, 432, cupsPageSize[1])
        cupsImagingBBox?.let { box -> box.forEachIndexed { i, v -> putFloat(out, 436 + i * 4, v) } }
        cupsInteger.forEachIndexed { i, v -> putInt(out, 452 + i * 4, v) }
        cupsReal.forEachIndexed { i, v -> putFloat(out, 516 + i * 4, v) }
        cupsString.forEachIndexed { i, s -> putString(out, 580 + i * 64, s) }
        putString(out, 1604, cupsMarkerType); putString(out, 1668, cupsRenderingIntent)
        putString(out, 1732, cupsPageSizeName)
        return out
    }

    private fun Boolean.toInt(): Int = if (this) 1 else 0

    companion object {
        const val MAGIC = "RaS2"
        const val HEADER_SIZE = 1796

        private fun putString(out: ByteArray, offset: Int, value: String) {
            val bytes = value.toByteArray(Charsets.US_ASCII)
            val length = minOf(63, bytes.size)
            bytes.copyInto(out, offset, 0, length)
            java.util.Arrays.fill(out, offset + length, offset + 64, 0)
        }

        private fun putInt(out: ByteArray, offset: Int, value: Int) {
            out[offset] = (value ushr 24).toByte(); out[offset + 1] = (value ushr 16).toByte()
            out[offset + 2] = (value ushr 8).toByte(); out[offset + 3] = value.toByte()
        }

        private fun putFloat(out: ByteArray, offset: Int, value: Float) =
            putInt(out, offset, value.toRawBits())

        /**
         * Builds the header the way libcups does when a CUPS filter chain runs with the
         * selected PPD choices marked: option snippets are merged in PPD order, then the
         * raster geometry is derived from the resulting page size and resolution.
         */
        fun fromPpd(
            settings: Map<String, PpdFile.Value>,
            selection: CupsPixelFormat,
            widthPx: Int,
            heightPx: Int,
            pageSizeName: String = ""
        ): CupsPageHeader {
            val header = CupsPageHeader()
            fun num(key: String): Double? = (settings[key] as? PpdFile.Value.Num)?.number
            fun bool(key: String): Boolean? = (settings[key] as? PpdFile.Value.Name)?.text?.let { it == "true" || it == "1" }
            fun str(key: String): String? = (settings[key] as? PpdFile.Value.Str)?.text
                ?: (settings[key] as? PpdFile.Value.Num)?.number?.let { if (it == Math.floor(it)) it.toInt().toString() else it.toString() }
            fun list(key: String): List<Double>? = (settings[key] as? PpdFile.Value.List)?.items?.mapNotNull { (it as? PpdFile.Value.Num)?.number }

            list("PageSize")?.takeIf { it.size >= 2 }?.let { header.pageSize = floatArrayOf(it[0].toFloat(), it[1].toFloat()) }
            list("HWResolution")?.takeIf { it.size >= 2 }?.let { header.hwResolution = intArrayOf(it[0].toInt(), it[1].toInt()) }
            list("ImagingBoundingBox")?.takeIf { it.size >= 4 }?.let {
                header.imagingBoundingBox = IntArray(4) { i -> it[i].toInt() }
                header.cupsImagingBBox = FloatArray(4) { i -> it[i].toFloat() }
            }
            list("Margins")?.takeIf { it.size >= 2 }?.let { header.margins = intArrayOf(it[0].toInt(), it[1].toInt()) }
            num("cupsColorSpace")?.let { header.cupsColorSpace = it.toInt() }
            num("cupsBitsPerColor")?.let { header.cupsBitsPerColor = it.toInt() }
            num("cupsBitsPerPixel")?.let { header.cupsBitsPerPixel = it.toInt() }
            num("cupsColorOrder")?.let { header.cupsColorOrder = it.toInt() }
            num("cupsCompression")?.let { header.cupsCompression = it.toInt() }
            num("cupsRowCount")?.let { header.cupsRowCount = it.toInt() }
            num("cupsRowFeed")?.let { header.cupsRowFeed = it.toInt() }
            num("cupsRowStep")?.let { header.cupsRowStep = it.toInt() }
            num("cupsMediaType")?.let { header.cupsMediaType = it.toInt() }
            num("MediaPosition")?.let { header.mediaPosition = it.toInt() }
            num("NumCopies")?.let { header.numCopies = it.toInt() }
            num("LeadingEdge")?.let { header.leadingEdge = it.toInt() }
            num("cupsBorderlessScalingFactor")?.let { header.cupsBorderlessScalingFactor = it.toFloat() }
            bool("Duplex")?.let { header.duplex = it }
            bool("Tumble")?.let { header.tumble = it }
            bool("ManualFeed")?.let { header.manualFeed = it }
            str("MediaType")?.let { header.mediaType = it }
            str("OutputType")?.let { header.outputType = it }
            str("cupsMarkerType")?.let { header.cupsMarkerType = it }
            str("cupsRenderingIntent")?.let { header.cupsRenderingIntent = it }
            settings.forEach { (key, value) ->
                val numeric = value as? PpdFile.Value.Num
                val slot = key.dropWhile { !it.isDigit() }.toIntOrNull()
                when {
                    key.startsWith("cupsInteger") && numeric != null && slot != null -> header.cupsInteger[slot] = numeric.int
                    key.startsWith("cupsReal") && numeric != null && slot != null -> header.cupsReal[slot] = numeric.number.toFloat()
                    key.startsWith("cupsString") && slot != null -> header.cupsString[slot] = str(key).orEmpty()
                }
            }
            header.cupsPageSize = floatArrayOf(header.pageSize[0], header.pageSize[1])
            header.cupsPageSizeName = pageSizeName
            header.cupsWidth = widthPx
            header.cupsHeight = heightPx
            header.cupsBitsPerColor = selection.bitsPerColor
            header.cupsBitsPerPixel = selection.bitsPerPixel
            header.cupsNumColors = selection.colors
            header.cupsBytesPerLine = selection.bytesPerLine(widthPx, header.cupsColorOrder)
            return header
        }
    }
}

object CupsRasterWriter {
    fun magic(): ByteArray = CupsPageHeader.MAGIC.toByteArray(Charsets.US_ASCII)

    /** Writes the page header, then every line in libcups' run-length format. */
    suspend fun writePage(bitmap: Bitmap, output: OutputStream, header: CupsPageHeader, format: CupsPixelFormat) {
        output.write(header.encode())
        val width = bitmap.width
        val stripe = 16
        val pixels = IntArray(width * stripe)
        val colorOrder = header.cupsColorOrder
        val lineBytes = format.bytesPerLine(width, colorOrder)
        val perColorBytes = (width * format.bitsPerColor + 7) / 8
        val bytes = ByteArray(lineBytes * stripe)
        val rle = CupsRle(lineBytes, format.rlePixelBytes(colorOrder))
        var y = 0
        while (y < bitmap.height) {
            currentCoroutineContext().ensureActive()
            val rows = minOf(stripe, bitmap.height - y)
            bitmap.getPixels(pixels, 0, width, 0, y, width, rows)
            for (row in 0 until rows) {
                writeLine(pixels, row * width, width, format, colorOrder, perColorBytes, bytes, row * lineBytes)
                rle.writeRow(bytes, row * lineBytes, output)
            }
            y += rows
        }
        rle.flush(output)
    }

    /** Fills one line at [start]; returns the end offset (chunky lines are contiguous, banded lines are per-color planes). */
    private fun writeLine(pixels: IntArray, base: Int, width: Int, format: CupsPixelFormat, order: Int, perColorBytes: Int, out: ByteArray, start: Int): Int {
        var o = start
        when (format) {
            CupsPixelFormat.K1 -> {
                java.util.Arrays.fill(out, o, o + perColorBytes, 0)
                for (x in 0 until width) {
                    val p = pixels[base + x]
                    val luminance = luminance(p)
                    if (luminance < 128) out[o + (x shr 3)] = (out[o + (x shr 3)].toInt() or (0x80 ushr (x and 7))).toByte()
                }
                o += perColorBytes
            }
            CupsPixelFormat.W8 -> {
                for (x in 0 until width) out[o + x] = luminance(pixels[base + x]).toByte()
                o += perColorBytes
            }
            CupsPixelFormat.RGB8 -> {
                for (x in 0 until width) {
                    val p = pixels[base + x]
                    out[o++] = (p ushr 16 and 0xff).toByte(); out[o++] = (p ushr 8 and 0xff).toByte(); out[o++] = (p and 0xff).toByte()
                }
            }
            CupsPixelFormat.RGBW8 -> {
                for (x in 0 until width) {
                    val p = pixels[base + x]
                    val r = p ushr 16 and 0xff; val g = p ushr 8 and 0xff; val b = p and 0xff
                    out[o++] = r.toByte(); out[o++] = g.toByte(); out[o++] = b.toByte()
                    out[o++] = (255 - maxOf(r, g, b)).toByte()
                }
            }
            CupsPixelFormat.CMYK8 -> {
                if (order == ORDER_CHUNKY) {
                    for (x in 0 until width) o = writeCmyk(out, o, pixels[base + x])
                } else {
                    val planes = Array(4) { IntArray(width) }
                    for (x in 0 until width) {
                        val p = pixels[base + x]
                        val c = 255 - (p ushr 16 and 0xff); val m = 255 - (p ushr 8 and 0xff); val y = 255 - (p and 0xff)
                        val k = minOf(c, m, y)
                        planes[0][x] = c - k; planes[1][x] = m - k; planes[2][x] = y - k; planes[3][x] = k
                    }
                    planes.forEach { plane -> plane.forEach { v -> out[o++] = v.toByte() } }
                }
            }
        }
        return o
    }

    private fun writeCmyk(out: ByteArray, start: Int, p: Int): Int {
        val c = 255 - (p ushr 16 and 0xff); val m = 255 - (p ushr 8 and 0xff); val y = 255 - (p and 0xff)
        val k = minOf(c, m, y)
        var o = start
        out[o++] = (c - k).toByte(); out[o++] = (m - k).toByte(); out[o++] = (y - k).toByte(); out[o++] = k.toByte()
        return o
    }

    private fun luminance(pixel: Int): Int {
        val r = pixel ushr 16 and 0xff; val g = pixel ushr 8 and 0xff; val b = pixel and 0xff
        return (299 * r + 587 * g + 114 * b + 500) / 1000
    }
}
