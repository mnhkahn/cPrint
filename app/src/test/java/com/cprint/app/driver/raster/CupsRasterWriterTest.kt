package com.cprint.app.driver.raster

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import com.cprint.app.driver.ppd.PpdFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class CupsRasterWriterTest {

    private fun be32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)

    private fun beFloat(bytes: ByteArray, offset: Int): Float = Float.fromBits(be32(bytes, offset))

    private fun str(bytes: ByteArray, offset: Int, length: Int = 64): String =
        bytes.copyOfRange(offset, offset + length).toString(Charsets.US_ASCII).substringBefore('\u0000')

    @Test fun `header is 1796 bytes big endian with fields at the cups_page_header2_t offsets`() {
        val header = CupsPageHeader(
            duplex = true, tumble = true, hwResolution = intArrayOf(600, 600),
            pageSize = floatArrayOf(595f, 842f), mediaPosition = 7, numCopies = 1,
            cupsWidth = 4960, cupsHeight = 7016, cupsBitsPerColor = 1, cupsBitsPerPixel = 1,
            cupsBytesPerLine = 620, cupsColorSpace = CSPACE_K, cupsColorOrder = ORDER_CHUNKY,
            cupsPageSizeName = "A4", cupsInteger = IntArray(16).also { it[0] = 26 }
        )
        val bytes = header.encode()
        assertEquals(CupsPageHeader.HEADER_SIZE, bytes.size)
        assertEquals(1, be32(bytes, 272))            // Duplex
        assertEquals(1, be32(bytes, 368))            // Tumble
        assertEquals(600, be32(bytes, 276))          // HWResolution[0]
        assertEquals(600, be32(bytes, 280))          // HWResolution[1]
        assertEquals(595, be32(bytes, 352))          // PageSize[0]
        assertEquals(7, be32(bytes, 324))            // MediaPosition
        assertEquals(4960, be32(bytes, 372))         // cupsWidth
        assertEquals(7016, be32(bytes, 376))         // cupsHeight
        assertEquals(1, be32(bytes, 384))            // cupsBitsPerColor
        assertEquals(620, be32(bytes, 392))          // cupsBytesPerLine
        assertEquals(CSPACE_K, be32(bytes, 400))     // cupsColorSpace
        assertEquals(26, be32(bytes, 452))           // cupsInteger[0]
        assertEquals(842f, beFloat(bytes, 432), 0f)  // cupsPageSize[1]
        assertEquals("A4", str(bytes, 1732))         // cupsPageSizeName
        assertEquals(0, be32(bytes, 404))            // cupsCompression = none
    }

    /** Port of libcups' _cupsRasterReadPixels so tests decode exactly what hpcups will. */
    private fun decodeCupsRaster(bytes: ByteArray, header: CupsPageHeader): ByteArray {
        val lineBytes = header.cupsBytesPerLine
        val bpp = if (header.cupsColorOrder == ORDER_CHUNKY) (header.cupsBitsPerPixel + 7) / 8 else (header.cupsBitsPerColor + 7) / 8
        val rows = ArrayList<ByteArray>()
        var pos = CupsPageHeader.HEADER_SIZE
        var remaining = header.cupsHeight
        while (remaining > 0) {
            val repeat = (bytes[pos++].toInt() and 0xff) + 1
            val row = ByteArray(lineBytes)
            var filled = 0
            while (filled < lineBytes) {
                val b = bytes[pos++].toInt() and 0xff
                when {
                    b == 128 -> { val fill = if (header.cupsColorSpace == CSPACE_RGB || header.cupsColorSpace == CSPACE_W) 0xff else 0; java.util.Arrays.fill(row, filled, lineBytes, fill.toByte()); filled = lineBytes }
                    b and 128 != 0 -> { var n = (257 - b) * bpp; if (n > lineBytes - filled) n = lineBytes - filled; System.arraycopy(bytes, pos, row, filled, n); pos += n; filled += n }
                    else -> { var n = (b + 1) * bpp; if (n > lineBytes - filled) n = lineBytes - filled; System.arraycopy(bytes, pos, row, filled, bpp); pos += bpp; filled += bpp; while (n > bpp) { System.arraycopy(row, filled - bpp, row, filled, bpp); filled += bpp; n -= bpp } }
                }
            }
            repeat(remaining.coerceAtMost(repeat)) { rows.add(row) }
            remaining -= repeat
        }
        return rows.fold(ByteArray(0)) { acc, r -> acc + r }
    }

    private fun rowsOf(vararg rows: ByteArray): ByteArray = rows.fold(ByteArray(0)) { acc, r -> acc + r }

    @Test fun `K1 packs dark pixels MSB-first with 1 meaning black`() = runBlocking {
        val bitmap = Bitmap.createBitmap(10, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        bitmap.setPixel(0, 0, Color.BLACK)
        bitmap.setPixel(7, 0, Color.BLACK)
        bitmap.setPixel(9, 0, Color.rgb(10, 10, 10))
        bitmap.setPixel(3, 1, Color.BLACK)
        val header = CupsPageHeader(cupsWidth = 10, cupsHeight = 2, cupsBitsPerColor = 1, cupsBitsPerPixel = 1,
            cupsBytesPerLine = 2, cupsColorSpace = CSPACE_K, cupsNumColors = 1)
        val out = ByteArrayOutputStream()
        CupsRasterWriter.writePage(bitmap, out, header, CupsPixelFormat.K1)
        val bytes = out.toByteArray()
        assertArrayEquals(byteArrayOf(0x81.toByte(), 0x40, 0x10, 0), decodeCupsRaster(bytes, header))
    }

    @Test fun `RGB8 and W8 write chunky rows and banded CMYK8 writes per-color planes`() = runBlocking {
        val bitmap = Bitmap.createBitmap(3, 1, Bitmap.Config.ARGB_8888)
        bitmap.setPixel(0, 0, Color.rgb(10, 20, 30))
        bitmap.setPixel(1, 0, Color.rgb(200, 100, 50))
        bitmap.setPixel(2, 0, Color.WHITE)

        val rgb = ByteArrayOutputStream()
        val rgbHeader = CupsPageHeader(cupsWidth = 3, cupsHeight = 1, cupsColorSpace = CSPACE_RGB, cupsBitsPerPixel = 24, cupsBytesPerLine = 9, cupsNumColors = 3)
        CupsRasterWriter.writePage(bitmap, rgb, rgbHeader, CupsPixelFormat.RGB8)
        assertArrayEquals(byteArrayOf(10, 20, 30, 200.toByte(), 100, 50, 255.toByte(), 255.toByte(), 255.toByte()), decodeCupsRaster(rgb.toByteArray(), rgbHeader))

        val gray = ByteArrayOutputStream()
        val grayHeader = CupsPageHeader(cupsWidth = 3, cupsHeight = 1, cupsColorSpace = CSPACE_W, cupsBitsPerPixel = 8, cupsBytesPerLine = 3, cupsNumColors = 1)
        CupsRasterWriter.writePage(bitmap, gray, grayHeader, CupsPixelFormat.W8)
        val grayBody = decodeCupsRaster(gray.toByteArray(), grayHeader)
        assertEquals(3, grayBody.size)
        assertEquals(255.toByte(), grayBody[2])

        val banded = ByteArrayOutputStream()
        val bandedHeader = CupsPageHeader(cupsWidth = 3, cupsHeight = 1, cupsColorSpace = CSPACE_CMYK, cupsColorOrder = ORDER_BANDED,
            cupsBitsPerColor = 8, cupsBitsPerPixel = 32, cupsBytesPerLine = 12, cupsNumColors = 4)
        CupsRasterWriter.writePage(bitmap, banded, bandedHeader, CupsPixelFormat.CMYK8)
        // pixel 0: rgb(10,20,30) -> c=245 m=235 y=225 k=225; pixel 1: rgb(200,100,50) -> k=55. Banded: C row, M row, Y row, K row.
        assertArrayEquals(byteArrayOf(20, 0, 0, 10, 100, 0, 0, 150.toByte(), 0, 225.toByte(), 55, 0), decodeCupsRaster(banded.toByteArray(), bandedHeader))
    }

    @Test fun `run-length encoding groups identical rows and repeats pixel runs`() {
        val codec = CupsRle(9, 3)
        val white = ByteArray(9) { 0xff.toByte() }
        val out = ByteArrayOutputStream()
        codec.writeRow(white, 0, out)
        codec.writeRow(white, 0, out)
        codec.writeRow(white, 0, out)
        codec.flush(out)
        val encoded = out.toByteArray()
        // 3 identical rows -> [2] + one PackBits row of three white pixels -> [2][2][ff ff ff]
        assertArrayEquals(byteArrayOf(2, 2, 0xff.toByte(), 0xff.toByte(), 0xff.toByte()), encoded)

        val mixed = byteArrayOf(1, 2, 3, 1, 2, 3, 9, 9, 9)
        val out2 = ByteArrayOutputStream()
        CupsRle(9, 3).apply { writeRow(mixed, 0, out2); flush(out2) }
        // [0] new row, run of 2 pixels [1][1 2 3], then single pixel as repeat-1 [0][9 9 9]
        assertArrayEquals(byteArrayOf(0, 1, 1, 2, 3, 0, 9, 9, 9), out2.toByteArray())
    }

    @Test fun `fromPpd mirrors marked PPD choices into the header`() {
        val ppd = PpdFile.parse(java.io.File("x.ppd"), """
            *DefaultPageSize: A4
            *DefaultColorModel: Gray
            *PageSize A4: "<</cupsInteger0 26/PageSize[595 842]/ImagingBBox null>>setpagedevice"
            *ColorModel Gray/Grayscale: "<</cupsColorSpace 3/cupsBitsPerColor 1/cupsRowCount 1/cupsRowStep 2>>setpagedevice"
            *Duplex DuplexTumble/Short Edge: "<</Duplex true/Tumble true>>setpagedevice"
            *OutputMode Best/Best: "<</OutputType(1)/HWResolution[1200 600]>>setpagedevice"
            *MediaType Plain/Plain Paper: "<</MediaType(Plain)/cupsMediaType 0>>setpagedevice"
            *InputSlot Upper/Upper Tray: "<</MediaPosition 1>>setpagedevice"
        """.trimIndent())
        val settings = ppd.settings(mapOf("PageSize" to "A4", "ColorModel" to "Gray", "Duplex" to "DuplexTumble", "OutputMode" to "Best"))
        val header = CupsPageHeader.fromPpd(settings, CupsPixelFormat.K1, 9917, 7016, pageSizeName = "A4")
        assertEquals(1200, header.hwResolution[0])
        assertEquals(600, header.hwResolution[1])
        assertEquals(595f, header.pageSize[0])
        assertEquals(26, header.cupsInteger[0])
        assertEquals(CSPACE_K, header.cupsColorSpace)
        assertEquals(1, header.cupsBitsPerColor)
        assertEquals(2, header.cupsRowStep)
        assertEquals(1, header.cupsRowCount)
        assertTrue(header.duplex)
        assertTrue(header.tumble)
        assertEquals("1", header.outputType)
        assertEquals(9917, header.cupsWidth)
        assertEquals((9917 + 7) / 8, header.cupsBytesPerLine)
        assertEquals("A4", header.cupsPageSizeName)
    }
}
