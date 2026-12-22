package com.cprint.app.driver

import org.robolectric.RuntimeEnvironment
import com.cprint.app.driver.PrinterDriverRouter.Family
import com.cprint.app.driver.catalog.DriverCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = android.app.Application::class, sdk = [28])
class DriverCatalogAssetTest {
    @Test fun `bundled catalog covers every family and routes real identities`() {
        val catalog = DriverCatalog.load(RuntimeEnvironment.getApplication())
        assertTrue(catalog.models(Family.HPLIP).size > 800)
        assertTrue(catalog.models(Family.SPLIX).size > 80)
        assertTrue(catalog.models(Family.GUTENPRINT).size > 1500)
        assertEquals("m2020.ppd", catalog.match(Family.SPLIX, "M2020 Series", null, "Samsung")?.model?.ppd)
        assertEquals("hp-laserjet_professional_m1132_mfp.ppd", catalog.match(Family.HPLIP, "hp laserjet professional m1132 mfp", "hp laserjet professional m1132 mfp", "Hewlett-Packard")?.model?.ppd)
    }
}
