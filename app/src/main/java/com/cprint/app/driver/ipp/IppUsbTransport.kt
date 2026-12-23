package com.cprint.app.driver.ipp

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * HTTP transport over an IPP-over-USB interface (USB printer class 7,
 * subclass 1, protocol 4). Each such interface is one independent HTTP
 * channel: requests stream to the bulk-OUT endpoint, responses stream back
 * on bulk-IN, exactly what ipp-usb does on desktop Linux.
 */
class IppUsbTransport(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface
) {
    private val bulkOut = endpointOf(usbInterface, UsbConstants.USB_DIR_OUT)
        ?: throw IOException("IPP-over-USB 接口缺少 bulk-OUT 端点")
    private val bulkIn = endpointOf(usbInterface, UsbConstants.USB_DIR_IN)
        ?: throw IOException("IPP-over-USB 接口缺少 bulk-IN 端点")

    private fun endpointOf(iface: UsbInterface, direction: Int) =
        (0 until iface.endpointCount).map(iface::getEndpoint).firstOrNull {
            it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction
        }
    private val maxPacket = bulkOut.maxPacketSize.takeIf { it > 0 } ?: 512

    class Response(val status: Int, val body: ByteArray)

    fun close() {
        connection.releaseInterface(usbInterface)
    }

    /** POSTs [body] to [path] and returns the HTTP response body. */
    fun post(path: String, contentType: String, body: ByteArray, checkActive: () -> Unit): Response {
        val request = buildRequest(path, contentType, body)
        writeAll(request, checkActive)
        if (lastWriteWasFullPacket()) writeZlp(checkActive)
        return readResponse(checkActive)
    }

    private fun buildRequest(path: String, contentType: String, body: ByteArray): ByteArray {
        val headers = buildString {
            append("POST ").append(path).append(" HTTP/1.1\r\n")
            append("Host: localhost\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        return headers + body
    }

    private var lastWriteWasFullPacket = false

    private fun writeAll(data: ByteArray, checkActive: () -> Unit) {
        var offset = 0
        while (offset < data.size) {
            checkActive()
            val length = minOf(16 * 1024, data.size - offset)
            val written = connection.bulkTransfer(bulkOut, data, offset, length, WRITE_TIMEOUT_MS)
            if (written <= 0) throw IOException("IPP-over-USB 写入失败（offset=$offset）")
            lastWriteWasFullPacket = written % maxPacket == 0
            offset += written
        }
    }

    private fun lastWriteWasFullPacket(): Boolean = lastWriteWasFullPacket

    private fun writeZlp(checkActive: () -> Unit) {
        checkActive()
        connection.bulkTransfer(bulkOut, ByteArray(0), 0, 0, WRITE_TIMEOUT_MS)
    }

    private fun readResponse(checkActive: () -> Unit): Response {
        // Stream the response until the header block ends and Content-Length is satisfied.
        val raw = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var headerEnd = -1
        var contentLength = -1
        var total = 0
        val deadline = System.currentTimeMillis() + READ_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            checkActive()
            val n = connection.bulkTransfer(bulkIn, buffer, buffer.size, READ_CHUNK_TIMEOUT_MS)
            if (n <= 0) continue
            raw.write(buffer, 0, n)
            total += n
            val bytes = raw.toByteArray()
            if (headerEnd < 0) {
                headerEnd = indexOfHeaderEnd(bytes)
                if (headerEnd >= 0) {
                    contentLength = contentLengthOf(bytes, headerEnd)
                }
            }
            if (headerEnd >= 0 && contentLength >= 0 && total >= headerEnd + contentLength) break
        }
        if (headerEnd < 0) throw IOException("IPP-over-USB 响应无 HTTP 头")
        val bytes = raw.toByteArray()
        val status = statusLine(bytes)
        val body = bytes.copyOfRange(headerEnd, bytes.size)
        return Response(status, body)
    }

    private fun indexOfHeaderEnd(bytes: ByteArray): Int {
        val eol = byteArrayOf(0x0D, 0x0A, 0x0D, 0x0A)
        outer@ for (i in 0..bytes.size - 4) {
            for (j in 0 until 4) if (bytes[i + j] != eol[j]) continue@outer
            return i + 4
        }
        return -1
    }

    private fun statusLine(bytes: ByteArray): Int {
        val head = String(bytes, 0, minOf(bytes.size, 64), Charsets.US_ASCII)
        val match = Regex("HTTP/1\\.[01] (\\d{3})").find(head) ?: throw IOException("IPP-over-USB 响应非 HTTP: ${head.take(32)}")
        return match.groupValues[1].toInt()
    }

    private fun contentLengthOf(bytes: ByteArray, headerEnd: Int): Int {
        val headers = String(bytes, 0, headerEnd, Charsets.US_ASCII)
        val match = Regex("(?i)content-length:\\s*(\\d+)").find(headers) ?: return -1
        return match.groupValues[1].toInt()
    }

    companion object {
        private const val WRITE_TIMEOUT_MS = 30_000
        private const val READ_CHUNK_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 300_000

        /** interface class 7 / subclass 1 / protocol 4 */
        const val IPP_PROTOCOL = 4

        /** Finds an IPP-over-USB interface on [device], or null when it has none. */
        fun findIppInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_PRINTER &&
                    iface.interfaceSubclass == 1 &&
                    iface.interfaceProtocol == IPP_PROTOCOL
                ) return iface
            }
            return null
        }

        /** Opens a transport on [device] if it exposes an IPP-over-USB interface. */
        fun open(manager: UsbManager, device: UsbDevice): IppUsbTransport? {
            if (!manager.hasPermission(device)) return null
            val iface = findIppInterface(device) ?: return null
            val connection = manager.openDevice(device) ?: return null
            return if (connection.claimInterface(iface, true)) {
                IppUsbTransport(connection, iface)
            } else {
                connection.close()
                null
            }
        }
    }
}
