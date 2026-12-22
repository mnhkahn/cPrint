package com.cprint.app.driver

import com.cprint.app.driver.PrinterDriverRouter.Family
import com.cprint.app.driver.catalog.DriverCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverCatalogTest {
    private val catalog = testCatalog()

    @Test fun `normalization ignores case punctuation and marketing words`() {
        assertEquals("l3118", DriverCatalog.normalize("L3110 Series".replace("3110", "3118")))
        assertEquals("hp laserjet pro m404", DriverCatalog.normalize("HP  LaserJet Pro   M404 Printer"))
        assertEquals("m2020", DriverCatalog.normalize("M2020 series printer"))
    }

    @Test fun `vendor aliases keep hp and hewlett packard in the same family`() {
        assertTrue(DriverCatalog.sameVendor("Hewlett-Packard", "HP"))
        assertTrue(DriverCatalog.sameVendor("hp", "Hewlett Packard"))
        assertTrue(DriverCatalog.sameVendor("Xerox", "Fuji Xerox"))
        assertTrue(DriverCatalog.sameVendor("", "Anything"))
        assertFalse(DriverCatalog.sameVendor("HP", "Canon"))
    }

    @Test fun `match ranks exact over prefix over token subset`() {
        val exact = catalog.match(Family.HPLIP, "HP LaserJet Pro M404", null, "HP")
        assertEquals("hp-laserjet_pro_m404.ppd", exact?.model?.ppd)
        val product = catalog.match(Family.HPLIP, "LaserJet Professional m1132s", null, "Hewlett-Packard")
        assertEquals("hp-laserjet_professional_m1132_mfp.ppd", product?.model?.ppd)
        val none = catalog.match(Family.SPLIX, "CLP-310N", null, "Samsung")
        assertEquals("clp310.ppd", none?.model?.ppd)
        assertNull(catalog.match(Family.SPLIX, "Completely Different", null, "Samsung"))
    }

    @Test fun `match rejects models from another vendor`() {
        assertNull(catalog.match(Family.GUTENPRINT, "PIXMA iP4000", null, "Epson"))
        assertEquals("canon-ip4000", catalog.match(Family.GUTENPRINT, "PIXMA iP4000", null, "Canon")?.model?.id)
    }

    @Test fun `match prefers the 1284 device id when present`() {
        val hit = catalog.match(Family.GUTENPRINT, "Canon BJC-50", "BJC-50", "Canon")
        assertEquals("bjc-50", hit?.model?.id)
        assertTrue(hit!!.score >= 100)
    }
}
