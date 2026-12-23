package com.cprint.app.data.repository

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import android.os.Build
import android.os.SystemClock
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/**
 * One outstanding USB write at a time, with an idle deadline rather than a job deadline.
 *
 * Mirrors the write pattern proven by NokoPrint's stream layer: async `UsbRequest`
 * per chunk, synchronous `bulkTransfer` fallback when the async path is refused,
 * and a zero-length packet at stream end whenever the last write landed on a
 * maxPacketSize boundary — many printer parsers only terminate a burst when they
 * see a short packet, so a full-size tail would otherwise sit in their buffer.
 */
internal class UsbPrintTransfer(
    private val connection: UsbDeviceConnection,
    private val endpoint: UsbEndpoint,
    private val isConnected: () -> Boolean,
    private val disconnect: () -> Unit,
    private val request: UsbRequest = UsbRequest()
) {
    private var pending = false
    private var invalidateConnection = false

    fun send(
        data: ByteArray,
        copies: Int,
        checkActive: () -> Unit,
        onWaiting: (Boolean) -> Unit,
        onBytesSent: (Int) -> Unit
    ) {
        // UsbRequest.queue rejects buffers larger than 16 KiB before Android 9.
        val chunkSize = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) 64 * 1024 else 16 * 1024
        val buffer = ByteBuffer.allocateDirect(minOf(chunkSize, data.size))
        pending = false
        invalidateConnection = false
        var lastWriteWasFullPacket = false
        try {
            if (!onConnection { request.initialize(connection, endpoint) }) {
                invalidateConnection = true
                throw IllegalStateException("无法初始化 USB 打印写入")
            }
            repeat(copies) {
                var offset = 0
                while (offset < data.size) {
                    val length = minOf(buffer.capacity(), data.size - offset)
                    buffer.clear()
                    buffer.put(data, offset, length)
                    buffer.flip()
                    while (buffer.hasRemaining()) {
                        checkActive()
                        val written = writeChunk(buffer, checkActive, onWaiting, onBytesSent)
                        if (written <= 0) {
                            invalidateConnection = true
                            throw IOException("USB bulk transfer 未写入任何数据")
                        }
                        lastWriteWasFullPacket = written % maxPacketSize == 0
                        offset += written
                        onWaiting(false)
                        onBytesSent(written)
                    }
                }
                // Nothing further is queued for this copy: a full-packet tail must be
                // terminated with a short packet or the printer may hold the page.
                if (lastWriteWasFullPacket) {
                    sendZeroLengthPacket(checkActive)
                    lastWriteWasFullPacket = false
                }
            }
        } finally {
            try {
                if (pending) {
                    val drained = synchronized(connection) {
                        if (!isConnected()) true else runCatching {
                            request.cancel()
                            connection.requestWait(POLL_MS) === request
                        }.getOrDefault(false)
                    }
                    // Closing the connection discards any completion that could not be reaped.
                    if (!drained) invalidateConnection = true
                }
            } finally {
                synchronized(connection) { request.close() }
                if (invalidateConnection) disconnect()
                onWaiting(false)
            }
        }
    }

    /** Submits the remaining buffer bytes; returns the bytes the printer accepted. */
    private fun writeChunk(
        buffer: ByteBuffer,
        checkActive: () -> Unit,
        onWaiting: (Boolean) -> Unit,
        onBytesSent: (Int) -> Unit
    ): Int {
        var start = buffer.position()
        if (onConnection { request.queue(buffer) }) {
            pending = true
            val started = SystemClock.elapsedRealtime()
            while (true) {
                checkActive()
                val elapsed = SystemClock.elapsedRealtime() - started
                if (elapsed >= IDLE_TIMEOUT_MS) {
                    throw IOException("USB 写入超时：打印机 3 分钟未接收数据，请检查打印机面板和 USB 连接")
                }
                val completed = try {
                    onConnection { connection.requestWait(minOf(POLL_MS, IDLE_TIMEOUT_MS - elapsed)) }
                } catch (_: TimeoutException) {
                    if (SystemClock.elapsedRealtime() - started >= WAIT_NOTICE_MS) onWaiting(true)
                    // The write is still queued. Wait again without resending any bytes.
                    continue
                }
                if (completed !== request) {
                    invalidateConnection = true
                    throw IOException("USB bulk transfer 未收到写入结果")
                }
                pending = false
                return buffer.position() - start
            }
        }
        // The async path was refused (seen on some OEM USB stacks): fall back to a
        // synchronous transfer with a bounded timeout, as NokoPrint does.
        start = buffer.position()
        var offset = start
        val array = ByteArray(buffer.remaining())
        buffer.get(array)
        while (offset - start < array.size) {
            checkActive()
            val written = onConnection {
                connection.bulkTransfer(endpoint, array, offset - start, array.size - (offset - start), SYNC_TIMEOUT_MS)
            }
            if (written <= 0) {
                // Zero bytes after a full timeout means the printer is gone or wedged.
                invalidateConnection = true
                throw IOException("USB 同步写入失败（已发送 ${offset - start}/${array.size} 字节）")
            }
            offset += written
        }
        return offset - start
    }

    /** Terminates a full-packet burst; async first, then the synchronous zero write. */
    private fun sendZeroLengthPacket(checkActive: () -> Unit) {
        checkActive()
        val zlpRequest = UsbRequest()
        try {
            if (onConnection { zlpRequest.initialize(connection, endpoint) } &&
                onConnection { zlpRequest.queue(ByteBuffer.allocateDirect(0)) }
            ) {
                val started = SystemClock.elapsedRealtime()
                while (SystemClock.elapsedRealtime() - started < ZLP_TIMEOUT_MS) {
                    val completed = try {
                        onConnection { connection.requestWait(ZLP_POLL_MS) }
                    } catch (_: TimeoutException) {
                        continue
                    }
                    if (completed === zlpRequest) return
                }
                // Timed out: fall through to the synchronous attempt.
            }
            onConnection {
                connection.bulkTransfer(endpoint, ByteArray(0), 0, 0, SYNC_TIMEOUT_MS)
            }
        } finally {
            runCatching { zlpRequest.close() }
        }
    }

    private val maxPacketSize: Int =
        if (endpoint.maxPacketSize > 0) endpoint.maxPacketSize else DEFAULT_MAX_PACKET_SIZE

    private inline fun <T> onConnection(block: () -> T): T = synchronized(connection) {
        if (!isConnected()) throw IOException("打印机未连接，USB 打印已中断")
        block()
    }

    private companion object {
        const val POLL_MS = 1_000L
        const val WAIT_NOTICE_MS = 5_000L
        const val IDLE_TIMEOUT_MS = 180_000L
        const val SYNC_TIMEOUT_MS = 5_000
        const val ZLP_TIMEOUT_MS = 10_000L
        const val ZLP_POLL_MS = 2_000L
        const val DEFAULT_MAX_PACKET_SIZE = 512
    }
}
