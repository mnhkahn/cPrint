package com.cprint.app.driver.ipp

import com.cprint.app.driver.raster.CupsPageHeader
import com.cprint.app.driver.raster.CupsPixelFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IppProtocolTest {

    private fun be32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or (bytes[offset + 3].toInt() and 0xff)

    @Test fun `print-job request encodes version operation and required attributes in order`() {
        val request = IppEncoder.printJob(
            printerUri = "ipp://localhost/ipp/print",
            jobName = "doc.pdf",
            userName = "cPrint",
            copies = 1,
            document = byteArrayOf(1, 2, 3)
        )
        // version 2.0
        assertEquals(0x02, request[0].toInt() and 0xff)
        assertEquals(0x00, request[1].toInt() and 0xff)
        // operation Print-Job
        assertEquals(0x00, request[2].toInt())
        assertEquals(0x02, request[3].toInt() and 0xff)
        // request-id = 1
        assertEquals(1, be32(request, 4))
        // operation-attributes-tag
        assertEquals(0x01, request[8].toInt() and 0xff)
        // charset attribute: tag 0x47
        assertEquals(0x47, request[9].toInt() and 0xff)
        val text = String(request, 0, minOf(request.size, 400), Charsets.US_ASCII)
        assertTrue(text.contains("attributes-charset"))
        assertTrue(text.contains("utf-8"))
        assertTrue(text.contains("printer-uri"))
        assertTrue(text.contains("ipp://localhost/ipp/print"))
        assertTrue(text.contains("image/pwg-raster"))
        // end-of-attributes then the document bytes
        val endTag = request.indexOfFirst { (it.toInt() and 0xff) == 0x03 }
        assertTrue(endTag > 0)
        assertArrayEquals(byteArrayOf(1, 2, 3), request.copyOfRange(endTag + 1, request.size))
    }

    @Test fun `copies emit a job-attribute group`() {
        val request = IppEncoder.printJob("ipp://x/ipp/print", "n", "u", copies = 2, document = ByteArray(0))
        assertTrue(request.toList().contains(0x02))
        assertTrue(request.toList().windowed(2).contains(listOf(0x21.toByte(), 0x00))) // integer tag
    }

    @Test fun `response status decoding`() {
        val ok = byteArrayOf(0x02, 0x00, 0x00, 0x00, 0, 0, 0, 1)
        assertEquals(0, IppEncoder.responseStatusCode(ok))
        assertTrue(IppEncoder.isOk(IppEncoder.responseStatusCode(ok)!!))
        val busy = byteArrayOf(0x02, 0x00, 0x05, 0x03, 0, 0, 0, 1)
        assertEquals(0x0503, IppEncoder.responseStatusCode(busy))
        assertTrue(!IppEncoder.isOk(0x0503))
        assertEquals(null, IppEncoder.responseStatusCode(ByteArray(4)))
    }

    @Test fun `pwg header carries the raster magic class and flag word`() {
        val header = PwgRasterWriter.header(2480, 3508, 300, color = false, pageSizeName = "A4")
        val bytes = header.encode()
        assertEquals(CupsPageHeader.HEADER_SIZE, bytes.size)
        assertEquals(2480, be32(bytes, 372))            // cupsWidth
        assertEquals(3508, be32(bytes, 376))            // cupsHeight
        assertEquals(300, be32(bytes, 276))             // HWResolution[0]
        assertEquals(1, be32(bytes, 384))               // cupsBitsPerColor
        assertEquals(310, be32(bytes, 392))             // cupsBytesPerLine
        assertEquals(452, 452)                          // marker
        assertEquals(PwgRasterWriter.FLAG_WITH_HW_RESOLUTION, be32(bytes, 452)) // cupsInteger[0]
        assertEquals("PwgRaster", bytes.copyOfRange(0, 64).toString(Charsets.US_ASCII).substringBefore('\u0000'))
        assertEquals("A4", bytes.copyOfRange(1732, 1796).toString(Charsets.US_ASCII).substringBefore('\u0000'))
    }

    @Test fun `pwg rows are uncompressed chunky lines`() {
        // K1 8-dot wide line: 0xFF for an all-black row
        val header = PwgRasterWriter.header(8, 2, 300, color = false, pageSizeName = "A4")
        assertEquals(1, header.cupsBytesPerLine)
        // (row content covered by CupsRasterWriterTest's K1 packing test; here we fix the format)
        assertEquals(0, header.cupsCompression)
    }
}
