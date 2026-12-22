package com.cprint.app.driver.filter

import com.cprint.app.domain.model.ColorMode
import com.cprint.app.domain.model.DuplexMode
import com.cprint.app.domain.model.PaperSize
import com.cprint.app.domain.model.PrintQuality
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.driver.PrinterDriverRouter
import com.cprint.app.driver.PrinterDriverRouter.Family
import com.cprint.app.driver.ppd.PpdFile
import com.cprint.app.driver.raster.CupsPixelFormat
import com.cprint.app.driver.raster.ORDER_BANDED
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CupsFilterTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val hpPpdText = """
        *DefaultPageSize: Letter
        *PageSize Letter/Letter: "<</cupsInteger0 1/PageSize[612 792]>>setpagedevice"
        *PageSize A4/A4: "<</cupsInteger0 26/PageSize[595 842]>>setpagedevice"
        *PageSize A4.Duplex/A4: "<</cupsInteger0 26/PageSize[595 833]>>setpagedevice"
        *DefaultDuplex: None
        *Duplex None/Off: "<</Duplex false/Tumble false>>setpagedevice"
        *Duplex DuplexNoTumble/Long Edge: "<</Duplex true/Tumble false>>setpagedevice"
        *Duplex DuplexTumble/Short Edge: "<</Duplex true/Tumble true>>setpagedevice"
        *DefaultOutputMode: Normal
        *OutputMode Draft/Draft: "<</OutputType(-1)/HWResolution[300 300]>>setpagedevice"
        *OutputMode Normal/Normal: "<</OutputType(0)/HWResolution[600 600]>>setpagedevice"
        *OutputMode Best/Best: "<</OutputType(1)/HWResolution[600 600]>>setpagedevice"
        *DefaultColorModel: Gray
        *ColorModel Gray/Grayscale: "<</cupsColorSpace 3/cupsBitsPerColor 1/cupsRowCount 1/cupsRowStep 2>>setpagedevice"
        *ColorModel RGB/Color: "<</cupsColorSpace 17/cupsBitsPerColor 8>>setpagedevice"
    """.trimIndent()

    private val samsungPpdText = """
        *DefaultPageSize: A4
        *PageSize A4/A4: "<</PageSize[595 842]>>setpagedevice"
        *PageSize Letter/US Letter: "<</PageSize[612 792]>>setpagedevice"
        *DefaultResolution: 600dpi
        *Resolution 300dpi/300 DPI: "<</HWResolution[300 300]/cupsBitsPerColor 1>>setpagedevice"
        *Resolution 600dpi/600 DPI: "<</HWResolution[600 600]/cupsBitsPerColor 1>>setpagedevice"
        *Resolution 1200dpi/1200 DPI: "<</HWResolution[1200 1200]/cupsBitsPerColor 1>>setpagedevice"
        *DefaultColorModel: Gray
        *ColorModel Gray/Grayscale: "<</cupsColorSpace 3/cupsBitsPerColor 1>>setpagedevice"
        *ColorModel Color/Color: "<</cupsColorSpace 6/cupsColorOrder 1/cupsBitsPerColor 8>>setpagedevice"
    """.trimIndent()

    private val hpPpd = PpdFile.parse(java.io.File("hp.ppd"), hpPpdText)
    private val samsungPpd = PpdFile.parse(java.io.File("m2020.ppd"), samsungPpdText)
    private val filter = CupsFilter()

    @Test fun `maps settings onto hp choices with the duplex page variant`() {
        val selection = filter.selectOptions(
            hpPpd,
            PrintSettings(paperSize = PaperSize.A4, quality = PrintQuality.BEST, colorMode = ColorMode.GRAYSCALE, duplexMode = DuplexMode.SHORT_EDGE)
        )
        assertEquals("A4.Duplex", selection["PageSize"])
        assertEquals("Best", selection["OutputMode"])
        assertEquals("Gray", selection["ColorModel"])
        assertEquals("DuplexTumble", selection["Duplex"])
    }

    @Test fun `draft picks the lowest samsung resolution and color picks the cmyk model`() {
        val draft = filter.selectOptions(samsungPpd, PrintSettings(paperSize = PaperSize.LETTER, quality = PrintQuality.DRAFT, colorMode = ColorMode.COLOR))
        assertEquals("Letter", draft["PageSize"])
        assertEquals("300dpi", draft["Resolution"])
        assertEquals("Color", draft["ColorModel"])
        val best = filter.selectOptions(samsungPpd, PrintSettings(quality = PrintQuality.HIGH, colorMode = ColorMode.GRAYSCALE))
        assertEquals("1200dpi", best["Resolution"])
        assertEquals("Gray", best["ColorModel"])
        assertNull(best["Duplex"])
    }

    @Test fun `unsupported paper falls back to the ppd default and normal quality keeps the default resolution`() {
        val selection = filter.selectOptions(samsungPpd, PrintSettings(paperSize = PaperSize.B5, quality = PrintQuality.NORMAL))
        assertNull(selection["PageSize"])
        assertEquals("600dpi", selection["Resolution"])
        assertEquals("Color", selection["ColorModel"])
    }

    @Test fun `plan builds cups filter argv env and raster geometry from the installed ppd`() {
        val dir = temp.newFolder("drv_splix")
        java.io.File(dir, "ppd").mkdirs()
        java.io.File(dir, "ppd/m2020.ppd").writeText(samsungPpdText)
        val library = java.io.File(dir, "libdrvsplixJNI.so")
        val route = PrinterDriverRouter.Route(Family.SPLIX, null, "m2020", ppd = "m2020.ppd", reason = "test")

        val mono = filter.plan(library, route, PrintSettings(quality = PrintQuality.HIGH, colorMode = ColorMode.GRAYSCALE)) as CupsFilter.CupsPlan
        assertArrayEquals(
            arrayOf(library.absolutePath, "1", "cprint", "cPrint", "1", "PageSize=A4 ColorModel=Gray Resolution=1200dpi"),
            mono.argv
        )
        assertEquals(java.io.File(dir, "ppd/m2020.ppd").absolutePath, mono.env["PPD"])
        assertEquals(dir.absolutePath, mono.env["CUPS_DATADIR"])
        assertEquals(1200, mono.dpiX)
        assertEquals(Math.round(595.0 / 72 * 1200).toInt(), mono.widthPx)
        assertEquals(Math.round(842.0 / 72 * 1200).toInt(), mono.heightPx)
        assertEquals(CupsPixelFormat.K1, mono.format)
        assertEquals("A4", mono.header.cupsPageSizeName)
        assertEquals((mono.widthPx + 7) / 8, mono.header.cupsBytesPerLine)
        assertEquals(1, mono.header.cupsBitsPerColor)
        assertEquals(842f, mono.header.cupsPageSize[1], 0.01f)

        val color = filter.plan(library, route, PrintSettings(colorMode = ColorMode.COLOR)) as CupsFilter.CupsPlan
        assertEquals(CupsPixelFormat.CMYK8, color.format)
        assertEquals(ORDER_BANDED, color.header.cupsColorOrder)
        assertEquals(600, color.dpiX)
        assertTrue(color.argv.last().contains("ColorModel=Color"))
    }
}
