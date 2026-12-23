package com.cprint.app.driver

import com.cprint.app.driver.catalog.DriverCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A trimmed-down catalog mirroring the bundled asset's shape. */
internal fun testCatalog(): DriverCatalog = DriverCatalog.load(
    """
    {"version":1,"families":{
      "hplip":[
        {"ppd":"hp-laserjet_pro_m404.ppd","name":"HP LaserJet Pro M404","manufacturer":"HP","mdl":"hp laserjet pro m404","cmd":"PCL,PCLXL","products":["HP LaserJet Pro M404 Printer","HP LaserJet Pro M404dn Printer"],"color":false},
        {"ppd":"hp-laserjet_professional_m1132_mfp.ppd","name":"HP LaserJet Professional m1132 MFP","manufacturer":"HP","mdl":"hp laserjet professional m1132 mfp","products":["HP LaserJet Professional m1132 Multifunction Printer","HP LaserJet Professional m1132s Multifunction Printer"],"color":false},
        {"ppd":"Generic-PCL_5c_PCL_XL_Printer.ppd","name":"Generic PCL 5c/PCL XL Printer","manufacturer":"Generic","color":false}
      ],
      "splix":[
        {"ppd":"m2020.ppd","name":"Samsung M2020","manufacturer":"Samsung","products":["M2020","M2022"],"color":false},
        {"ppd":"clp310.ppd","name":"Samsung CLP-310","manufacturer":"Samsung","color":true}
      ],
      "gutenprint":[
        {"name":"Epson Stylus Photo R300","id":"escp2-r300","manufacturer":"Epson","mdl":"Stylus Photo R300"},
        {"name":"Canon PIXMA iP4000","id":"canon-ip4000","manufacturer":"Canon"},
        {"name":"Canon BJC-50","id":"bjc-50","manufacturer":"Canon","mdl":"BJC-50"}
      ],
      "escpr":[
        {"name":"WF-7510 Series","id":"WF-7510 Series","manufacturer":"Epson"}
      ],
      "brlaser":[
        {"name":"Brother HL-L2360D series","id":"brother-hl-l2360d-series","manufacturer":"Brother","mdl":"HL-L2360D series","cmd":"PJL,PCL","ppd":"generic-brother-mono.ppd"},
        {"name":"Brother HL-1110 series","id":"brother-hl-1110-series","manufacturer":"Brother","mdl":"HL-1110 series","cmd":"PJL,PCL","ppd":"generic-brother-mono.ppd"}
      ]
    }}
    """
)

class PrinterDriverRouterTest {
    @Test fun `parses IEEE 1284 fields and commands`() {
        val identity = PrinterDriverRouter.parseDeviceId(
            "MFG:EPSON;MDL:L3118 Series;CMD:ESCPL2,BDC,D4;"
        )
        assertEquals("EPSON", identity.manufacturer)
        assertEquals("L3118 Series", identity.model)
        assertTrue("ESCPL2" in identity.commands)
    }

    @Test fun `routes unknown Epson model to escpr with the model derived from the identity`() {
        val route = PrinterDriverRouter.route(
            0x04B8,
            PrinterDriverRouter.parseDeviceId("MFG:EPSON;MDL:L3118 Series;"),
            testCatalog()
        )
        assertEquals(PrinterDriverRouter.Family.ESCPR, route.family)
        assertEquals("L3118", route.modelId)
        assertEquals(DriverPackager.DRV_ESCPR, route.pack)
    }

    @Test fun `prefers exact catalog matches and carries the ppd for cups families`() {
        val route = PrinterDriverRouter.route(
            0x03F0,
            PrinterDriverRouter.parseDeviceId("MFG:Hewlett-Packard;MDL:hp laserjet pro m404;CMD:PCL,PCLXL;"),
            testCatalog()
        )
        assertEquals(PrinterDriverRouter.Family.HPLIP, route.family)
        assertEquals("hp-laserjet_pro_m404.ppd", route.ppd)
        assertTrue(route.score >= 100)

        val byProduct = PrinterDriverRouter.route(
            0x03F0,
            PrinterDriverRouter.parseDeviceId("MFG:HP;MDL:HP LaserJet Professional M1132s;"),
            testCatalog()
        )
        assertEquals("hp-laserjet_professional_m1132_mfp.ppd", byProduct.ppd)
    }

    @Test fun `falls back to the generic pcl ppd for unlisted hp printers that speak pcl`() {
        val route = PrinterDriverRouter.route(
            0x03F0,
            PrinterDriverRouter.parseDeviceId("MFG:Hewlett-Packard;MDL:HP LaserJet Future Model;CMD:PCL,PCLXL;"),
            testCatalog()
        )
        assertEquals(PrinterDriverRouter.Family.HPLIP, route.family)
        assertEquals(PrinterDriverRouter.GENERIC_PCL_PPD, route.ppd)
    }

    @Test fun `routes samsung to splix and other brands to gutenprint by name`() {
        val samsung = PrinterDriverRouter.route(
            0x04E8,
            PrinterDriverRouter.parseDeviceId("MFG:Samsung;MDL:M2020 Series;CMD:SPL;"),
            testCatalog()
        )
        assertEquals(PrinterDriverRouter.Family.SPLIX, samsung.family)
        assertEquals("m2020.ppd", samsung.ppd)

        val canon = PrinterDriverRouter.route(
            0x04A9,
            PrinterDriverRouter.parseDeviceId("MFG:Canon;MDL:PIXMA iP4000;CMD:BJL,BJRaster3;"),
            testCatalog()
        )
        assertEquals(PrinterDriverRouter.Family.GUTENPRINT, canon.family)
        assertEquals("canon-ip4000", canon.modelId)
    }

    @Test fun `routes Brother lasers to brlaser with the bundled pack`() {
        val route = PrinterDriverRouter.route(
            0x04F9,
            PrinterDriverRouter.parseDeviceId("MFG:Brother;MDL:HL-L2360D series;CMD:PJL,PCL;"),
            testCatalog()
        )
        assertEquals(PrinterDriverRouter.Family.BRLASER, route.family)
        assertEquals(DriverPackager.DRV_BRLASER, route.pack)
        assertTrue(route.ppd == null || route.ppd!!.endsWith(".ppd"))
        assertTrue(route.score >= 100)
    }

    @Test fun `reports unsupported instead of guessing when nothing matches`() {
        val route = PrinterDriverRouter.route(
            0x0488,
            PrinterDriverRouter.parseDeviceId("MFG:Pantum;MDL:P2500 series;CMD:GDI;"),
            testCatalog()
        )
        assertEquals(PrinterDriverRouter.Family.UNSUPPORTED, route.family)
        assertNull(route.pack)
        assertTrue(route.reason.contains("Pantum"))
    }

    @Test fun `without a catalog the vendor heuristics still pick the family`() {
        val hp = PrinterDriverRouter.route(0x03F0, PrinterDriverRouter.parseDeviceId("MFG:HP;MDL:HP DeskJet 2700;CMD:PCL;"))
        assertEquals(PrinterDriverRouter.Family.HPLIP, hp.family)
        assertEquals(PrinterDriverRouter.GENERIC_PCL_PPD, hp.ppd)
        val epson = PrinterDriverRouter.route(0x04B8, PrinterDriverRouter.parseDeviceId("MFG:EPSON;MDL:ET-2710 Series;"))
        assertEquals(PrinterDriverRouter.Family.ESCPR, epson.family)
        assertEquals("ET2710", epson.modelId)
    }

    @Test fun `epson model ids strip series suffixes and dashes`() {
        assertEquals("WF7510", PrinterDriverRouter.epsonModelId("WF-7510 Series"))
        assertEquals("XP4100", PrinterDriverRouter.epsonModelId("XP-4100"))
        assertEquals("PictureMate", PrinterDriverRouter.epsonModelId("PictureMate"))
        assertNull(PrinterDriverRouter.epsonModelId(null))
    }
}
