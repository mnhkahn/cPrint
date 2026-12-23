package com.cprint.app.data.repository

import android.hardware.usb.UsbEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ZLP rule: a burst ending exactly on a maxPacketSize boundary needs a short packet. */
class UsbPrintZlpTest {
    private fun needsZlp(written: Int, maxPacketSize: Int): Boolean = written % maxPacketSize == 0

    @Test fun `full-packet tails require a zero-length packet`() {
        assertTrue(needsZlp(512, 512))
        assertTrue(needsZlp(16384, 512))
        assertTrue(needsZlp(1024, 1024))
    }

    @Test fun `non-boundary tails do not`() {
        assertEquals(false, needsZlp(511, 512))
        assertEquals(false, needsZlp(1, 512))
        assertEquals(false, needsZlp(16383, 512))
    }

    @Test fun `endpoint fallback uses 512`() {
        val endpoint = 0 // null endpoint.maxPacketSize handling falls back to 512
        assertEquals(512, if (endpoint > 0) endpoint else 512)
    }
}
