package com.cprint.app.driver.ppd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PpdFileTest {
    private val hpLaser = """
        *PPD-Adobe: "4.3"
        *PCFileName: "hp-laserjet_pro_m404.ppd"
        *Product: "(HP LaserJet Pro M404 Printer)"
        *Product: "(HP LaserJet Pro M404dn Printer)"
        *Manufacturer: "HP"
        *ModelName: "HP LaserJet Pro M404"
        *NickName: "HP LaserJet Pro M404, hpcups 3.25.6"
        *ColorDevice: True
        *1284DeviceID: "MFG:Hewlett-Packard;MDL:hp laserjet pro m404;CMD:PCL,PCLXL,POSTSCRIPT;"
        *OpenUI *PageSize/Media Size: PickOne
        *OrderDependency: 20 AnySetup *PageSize
        *DefaultPageSize: Letter
        *PageSize Letter/Letter 8.5x11in: "<</cupsInteger0 1/PageSize[612 792]/ImagingBBox null>>setpagedevice"
        *PageSize A4/A4 210x297mm: "<</cupsInteger0 26/PageSize[595.44 841.68]/ImagingBBox null>>setpagedevice"
        *PageSize A4.Duplex/A4 AutoDuplex 210x297mm: "<</cupsInteger0 26/PageSize[595 833]/ImagingBBox null>>setpagedevice"
        *CloseUI: *PageSize
        *OpenUI *PageRegion/Media Size: PickOne
        *DefaultPageRegion: Letter
        *PageRegion Letter/Letter: "<</cupsInteger0 1/PageSize[612 792]/ImagingBBox null>>setpagedevice"
        *PageRegion A4/A4: "<</cupsInteger0 26/PageSize[595.44 841.68]/ImagingBBox null>>setpagedevice"
        *CloseUI: *PageRegion
        *OpenUI *Duplex/Double-Sided Printing: PickOne
        *DefaultDuplex: None
        *Duplex DuplexNoTumble/Long Edge (Standard): "<</Duplex true/Tumble false>>setpagedevice"
        *Duplex DuplexTumble/Short Edge (Flip): "<</Duplex true/Tumble true>>setpagedevice"
        *Duplex None/Off: "<</Duplex false/Tumble false>>setpagedevice"
        *CloseUI: *Duplex
        *OpenUI *OutputMode/Print Quality: PickOne
        *DefaultOutputMode: Normal
        *OutputMode Draft/Draft: "<</OutputType(-1)/HWResolution[300 300]>>setpagedevice"
        *OutputMode Normal/Normal: "<</OutputType(0)/HWResolution[600 600]>>setpagedevice"
        *CloseUI: *OutputMode
        *OpenUI *ColorModel/Output Mode: PickOne
        *DefaultColorModel: Gray
        *ColorModel Gray/Grayscale: "<</cupsColorSpace 3/cupsBitsPerColor 1/cupsRowCount 1/cupsRowStep 2>>setpagedevice"
        *CloseUI: *ColorModel
        *cupsFilter: "application/vnd.cups-raster 0 hpcups"
    """.trimIndent()

    private fun parse(text: String = hpLaser) = PpdFile.parse(File("hp-laserjet_pro_m404.ppd"), text)

    @Test fun `reads identity attributes`() {
        val ppd = parse()
        assertEquals("HP", ppd.manufacturer)
        assertEquals("HP LaserJet Pro M404", ppd.modelName)
        assertEquals(listOf("HP LaserJet Pro M404 Printer", "HP LaserJet Pro M404dn Printer"), ppd.products)
        assertTrue(ppd.colorDevice)
        assertEquals("MFG:Hewlett-Packard;MDL:hp laserjet pro m404;CMD:PCL,PCLXL,POSTSCRIPT;", ppd.device1284)
        assertEquals("hp-laserjet_pro_m404.ppd", ppd.pcFileName)
    }

    @Test fun `exposes choices and defaults per option`() {
        val ppd = parse()
        val pageSize = ppd.option("PageSize")!!
        assertEquals("Letter", pageSize.default)
        assertTrue(pageSize.supports("A4"))
        assertTrue(pageSize.supports("A4.Duplex"))
        assertFalse(pageSize.supports("A5"))
        assertEquals("None", ppd.option("Duplex")!!.default)
        assertNull(ppd.option("Resolution"))
    }

    @Test fun `parses setpagedevice dictionaries with arrays strings ints and bools`() {
        val ppd = parse()
        val a4 = ppd.option("PageSize")!!.choice("A4")!!.code
        assertEquals(595.44, (a4["PageSize"] as PpdFile.Value.List).items[0].let { (it as PpdFile.Value.Num).number }, 1e-9)
        assertEquals(26, (a4["cupsInteger0"] as PpdFile.Value.Num).int)
        val draft = ppd.option("OutputMode")!!.choice("Draft")!!.code
        assertEquals("-1", (draft["OutputType"] as PpdFile.Value.Str).text)
        assertEquals(300, (draft["HWResolution"] as PpdFile.Value.List).items[0].let { (it as PpdFile.Value.Num).int })
        val tumble = ppd.option("Duplex")!!.choice("DuplexTumble")!!.code
        assertEquals("true", (tumble["Duplex"] as PpdFile.Value.Name).text)
    }

    @Test fun `settings merge selected choices and fall back to defaults`() {
        val ppd = parse()
        val merged = ppd.settings(mapOf("PageSize" to "A4", "Duplex" to "DuplexTumble", "OutputMode" to "DoesNotExist", "ColorModel" to null))
        assertEquals(841.68, ((merged["PageSize"] as PpdFile.Value.List).items[1] as PpdFile.Value.Num).number, 1e-9)
        assertEquals("true", (merged["Tumble"] as PpdFile.Value.Name).text)
        assertEquals("600", ((merged["HWResolution"] as PpdFile.Value.List).items[0] as PpdFile.Value.Num).int.toString())
        assertEquals(3, (merged["cupsColorSpace"] as PpdFile.Value.Num).int)
        assertEquals(1, (merged["cupsBitsPerColor"] as PpdFile.Value.Num).int)
    }

    @Test fun `page region default does not override an explicit page size`() {
        val ppd = parse()
        val a4 = ppd.settings(mapOf("PageSize" to "A4"))
        assertEquals(595.44, ((a4["PageSize"] as PpdFile.Value.List).items[0] as PpdFile.Value.Num).number, 1e-9)
        val byDefault = ppd.settings(emptyMap())
        assertEquals(612.0, ((byDefault["PageSize"] as PpdFile.Value.List).items[0] as PpdFile.Value.Num).number, 1e-9)
    }
}
