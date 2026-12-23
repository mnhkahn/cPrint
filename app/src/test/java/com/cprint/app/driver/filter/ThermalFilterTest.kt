package com.cprint.app.driver.filter

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import com.cprint.app.driver.PrinterDriverRouter
import com.cprint.app.driver.testCatalog
import com.cprint.app.driver.PrinterDriverRouter.Family
import com.cprint.app.domain.model.PaperSize
import com.cprint.app.domain.model.PrintSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class ThermalFilterTest {

    private fun routeOf(family: Family) = PrinterDriverRouter.Route(family, null, "test", reason = "test")

    private fun io(output: ByteArrayOutputStream) = DriverFilter.Io(
        output,
        java.io.ByteArrayInputStream(ByteArray(0)),
        java.io.ByteArrayInputStream(ByteArray(0))
    )

    @Test fun `escpos emits init paper-size raster and cut`() = runBlocking {
        val filter = EscPosFilter()
        val plan = filter.plan(java.io.File("/dev/null"), routeOf(Family.ESCPOS), PrintSettings(paperSize = PaperSize.LETTER))
        val output = ByteArrayOutputStream()
        val bitmap = Bitmap.createBitmap(8, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLACK) // every dot dark
        try {
            filter.writePage(bitmap, io(output), plan, 0)
            filter.finish(io(output), plan)
        } finally {
            bitmap.recycle()
        }
        val bytes = output.toByteArray()
        // ESC @ init
        assertEquals(0x1B, bytes[0].toInt() and 0xff)
        assertEquals(0x40, bytes[1].toInt() and 0xff)
        // GS ( L paper size: 576 dots for letter/80mm plan width
        val gs = bytes.indexOfFirst { it.toInt() == 0x1D }
        assertEquals(0x28, bytes[gs + 1].toInt() and 0xff)
        assertEquals(0x4C, bytes[gs + 2].toInt() and 0xff)
        // GS v 0 raster header: m=0, xL/xH=1 (8 dots -> 1 byte/row), yL=2
        val raster = output.toByteArray().toList().windowed(8).indexOfFirst {
            it[0] == 0x1D.toByte() && it[1] == 0x76.toByte() && it[2] == 0x30.toByte() && it[3] == 0x00.toByte()
        }
        assertTrue(raster >= 0)
        val body = bytes.copyOfRange(raster + 8, bytes.size)
        // 2 rows of 1 byte, all bits set: 0xFF 0xFF
        assertEquals(0xFF.toByte(), body[0])
        assertEquals(0xFF.toByte(), body[1])
        // finish: cut GS V B 0
        assertTrue(bytes.size >= 4)
        assertEquals(0x1D, bytes[bytes.size - 4].toInt() and 0xff)
        assertEquals(0x56, bytes[bytes.size - 3].toInt() and 0xff)
        assertEquals(0x42, bytes[bytes.size - 2].toInt() and 0xff)
    }

    @Test fun `escpos packs dark pixels MSB-first per row`() = runBlocking {
        val filter = EscPosFilter()
        val plan = filter.plan(java.io.File("/dev/null"), routeOf(Family.ESCPOS), PrintSettings(paperSize = PaperSize.LETTER))
        val bitmap = Bitmap.createBitmap(10, 1, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        bitmap.setPixel(0, 0, Color.BLACK)
        bitmap.setPixel(7, 0, Color.BLACK)
        bitmap.setPixel(9, 0, Color.rgb(10, 10, 10))
        val output = ByteArrayOutputStream()
        try {
            filter.writeRaster(output, bitmap, 10)
        } finally {
            bitmap.recycle()
        }
        val bytes = output.toByteArray()
        // find GS v 0 header, row bytes follow
        val raster = bytes.toList().windowed(8).indexOfFirst {
            it[0] == 0x1D.toByte() && it[1] == 0x76.toByte() && it[2] == 0x30.toByte()
        }
        val rowByte = bytes[raster + 8]
        assertEquals(0x81.toByte(), rowByte) // bits 0 and 7 dark, bit 9 falls into next (absent) byte
    }

    @Test fun `zpl wraps page in XA XZ and writes GFA hex raster`() = runBlocking {
        val filter = ZplFilter()
        val plan = filter.plan(java.io.File("/dev/null"), routeOf(Family.ZPL), PrintSettings(paperSize = PaperSize.LETTER))
        val output = ByteArrayOutputStream()
        val bitmap = Bitmap.createBitmap(8, 3, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLACK)
        try {
            filter.writePage(bitmap, io(output), plan, 0)
        } finally {
            bitmap.recycle()
        }
        val text = output.toString("US-ASCII")
        assertTrue(text.startsWith("^XA\r\n"))
        assertTrue(text.contains("^LL3\r\n"))
        assertTrue(text.contains("^GFA,3,3,1,\r\nFF\r\n:\r\n:\r\n"))
        assertTrue(text.endsWith("^XZ\r\n"))
    }

    @Test fun `both internal filters bypass native process`() {
        assertTrue(EscPosFilter().internal)
        assertTrue(ZplFilter().internal)
        assertTrue(!CupsFilter().internal)
        assertTrue(!GutenprintFilter().internal)
    }

    @Test fun `routes advertises escpos and zpl families before vendor families`() {
        val catalog = testCatalog()
        val escpos = PrinterDriverRouter.route(
            0x04B8,
            PrinterDriverRouter.parseDeviceId("MFG:EPSON;MDL:TM-P20;CMD:ESC/POS;"),
            catalog
        )
        assertEquals(Family.ESCPOS, escpos.family)

        val zebra = PrinterDriverRouter.route(
            0x0A5F,
            PrinterDriverRouter.parseDeviceId("MFG:Zebra Technologies;MDL:ZD421;CMD:ZPL,EPL;"),
            catalog
        )
        assertEquals(Family.ZPL, zebra.family)

        // Epson inkjet still routes to escpr: its CMD has no ESC/POS
        val inkjet = PrinterDriverRouter.route(
            0x04B8,
            PrinterDriverRouter.parseDeviceId("MFG:EPSON;MDL:L3110 Series;CMD:ESCPL2,BDC,D4;"),
            catalog
        )
        assertEquals(Family.ESCPR, inkjet.family)
    }
}
