package com.cprint.app.data.repository

import android.app.Application
import android.content.Context
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbRequest
import android.os.Build
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.TimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class UsbTransferTest {
    private val connection: UsbDeviceConnection = mock()
    private val endpoint: UsbEndpoint = mock()
    private val repository = UsbPrintRepositoryImpl(mock<Context>()).apply {
        for ((name, value) in listOf("currentConnection" to connection, "bulkOutEndpoint" to endpoint)) {
            UsbPrintRepositoryImpl::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
        }
    }

    @Test fun `partial transfers send every remaining byte in order`() = runBlocking {
        val data = byteArrayOf(1, 2, 3, 4, 5, 6)
        whenever(connection.bulkTransfer(endpoint, data, 0, 6, 5000)).thenReturn(2)
        whenever(connection.bulkTransfer(endpoint, data, 2, 4, 5000)).thenReturn(1)
        whenever(connection.bulkTransfer(endpoint, data, 3, 3, 5000)).thenReturn(3)

        assertTrue(repository.sendRawData(data).isSuccess)
        inOrder(connection) {
            verify(connection).bulkTransfer(endpoint, data, 0, 6, 5000)
            verify(connection).bulkTransfer(endpoint, data, 2, 4, 5000)
            verify(connection).bulkTransfer(endpoint, data, 3, 3, 5000)
        }
        verifyNoMoreInteractions(connection)
    }

    @Test fun `failed transfer stops without replaying consumed bytes`() = runBlocking {
        val data = ByteArray(6)
        whenever(connection.bulkTransfer(endpoint, data, 0, 6, 5000)).thenReturn(2)
        whenever(connection.bulkTransfer(endpoint, data, 2, 4, 5000)).thenReturn(-1)

        assertTrue(repository.sendRawData(data).isFailure)
        verify(connection).bulkTransfer(endpoint, data, 0, 6, 5000)
        verify(connection).bulkTransfer(endpoint, data, 2, 4, 5000)
        verifyNoMoreInteractions(connection)
    }

    @Test fun `zero byte transfer fails rather than looping`() = runBlocking {
        val data = ByteArray(6)
        whenever(connection.bulkTransfer(endpoint, data, 0, 6, 5000)).thenReturn(0)
        assertTrue(repository.sendRawData(data).isFailure)
        verify(connection, times(1)).bulkTransfer(endpoint, data, 0, 6, 5000)
        verifyNoMoreInteractions(connection)
    }

    @Test
    @Config(sdk = [27, 28])
    fun `chunk size respects the Android limit and preserves the byte stream`() {
        val request = mock<UsbRequest>()
        whenever(request.initialize(connection, endpoint)).thenReturn(true)
        val data = ByteArray(64 * 1024 + 5) { (it % 251).toByte() }
        val queuedLengths = mutableListOf<Int>()
        val confirmedLengths = mutableListOf<Int>()
        var offset = 0
        lateinit var buffer: ByteBuffer
        whenever(request.queue(any<ByteBuffer>())).thenAnswer {
            buffer = it.getArgument(0)
            queuedLengths.add(buffer.remaining())
            true
        }
        whenever(connection.requestWait(1000L)).thenAnswer {
            val length = buffer.remaining()
            val actual = ByteArray(length)
            buffer.get(actual)
            assertArrayEquals(data.copyOfRange(offset, offset + length), actual)
            offset += length
            request
        }

        UsbPrintTransfer(connection, endpoint, { true }, { fail("unexpected disconnect") }, request)
            .send(data, 1, {}, {}, confirmedLengths::add)

        val expectedLengths = if (Build.VERSION.SDK_INT == 27) {
            List(4) { 16 * 1024 } + 5
        } else {
            listOf(64 * 1024, 5)
        }
        assertEquals(expectedLengths, queuedLengths)
        assertEquals(expectedLengths, confirmedLengths)
        assertEquals(data.size, offset)
    }

    @Test fun `printer resumes the pending write after a pause without replaying bytes`() {
        val request = mock<UsbRequest>()
        whenever(request.initialize(connection, endpoint)).thenReturn(true)
        val queued = mutableListOf<List<Byte>>()
        lateinit var buffer: ByteBuffer
        whenever(request.queue(any<ByteBuffer>())).thenAnswer {
            buffer = it.getArgument(0)
            val view = buffer.duplicate()
            queued.add(List(view.remaining()) { view.get() })
            true
        }
        var polls = 0
        whenever(connection.requestWait(1000L)).thenAnswer {
            when (++polls) {
                1 -> buffer.position(2)
                in 2..10 -> {
                    ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
                    throw TimeoutException()
                }
                else -> buffer.position(buffer.limit())
            }
            request
        }

        val waiting = mutableListOf<Boolean>()
        val confirmed = mutableListOf<Int>()
        UsbPrintTransfer(connection, endpoint, { true }, { fail("unexpected disconnect") }, request)
            .send(byteArrayOf(1, 2, 3, 4), 1, {}, waiting::add, confirmed::add)

        assertEquals(listOf(listOf<Byte>(1, 2, 3, 4), listOf<Byte>(3, 4)), queued)
        assertEquals(listOf(2, 2), confirmed)
        assertTrue(waiting.contains(true))
        assertFalse(waiting.last())
        verify(request, never()).cancel()
        verify(request).close()
    }

    @Test fun `idle deadline cancels and drains the outstanding write without requeueing it`() {
        val request = mock<UsbRequest>()
        whenever(request.initialize(connection, endpoint)).thenReturn(true)
        whenever(request.queue(any<ByteBuffer>())).thenReturn(true)
        whenever(connection.requestWait(1000L)).thenAnswer {
            ShadowSystemClock.advanceBy(Duration.ofMinutes(3))
            throw TimeoutException()
        }.thenReturn(request)

        val error = assertThrows(IOException::class.java) {
            UsbPrintTransfer(connection, endpoint, { true }, { fail("unexpected disconnect") }, request)
                .send(byteArrayOf(1), 1, {}, {}, { fail("unexpected progress") })
        }
        assertTrue(error.message.orEmpty().contains("3 分钟"))
        verify(request, times(1)).queue(any<ByteBuffer>())
        inOrder(request, connection) {
            verify(request).cancel()
            verify(connection).requestWait(1000L)
            verify(request).close()
        }
    }

    @Test fun `queue failure falls back to the synchronous transfer`() {
        val request = mock<UsbRequest>()
        whenever(request.initialize(connection, endpoint)).thenReturn(true)
        whenever(request.queue(any<ByteBuffer>())).thenReturn(false)
        val data = byteArrayOf(1, 2, 3)
        whenever(connection.bulkTransfer(eq(endpoint), any(), any(), any(), any())).thenReturn(3)

        val confirmed = mutableListOf<Int>()
        UsbPrintTransfer(connection, endpoint, { true }, { fail("unexpected disconnect") }, request)
            .send(data, 1, {}, {}, confirmed::add)

        assertEquals(listOf(3), confirmed)
        verify(request, times(1)).queue(any<ByteBuffer>())
        verify(connection, times(1)).bulkTransfer(eq(endpoint), any(), any(), any(), any())
        verifyNoMoreInteractions(connection)
    }

    @Test fun `synchronous fallback failure disconnects the stale connection`() {
        val request = mock<UsbRequest>()
        whenever(request.initialize(connection, endpoint)).thenReturn(true)
        whenever(request.queue(any<ByteBuffer>())).thenReturn(false)
        whenever(connection.bulkTransfer(eq(endpoint), any(), any(), any(), any())).thenReturn(0)
        var disconnected = false

        val error = assertThrows(IOException::class.java) {
            UsbPrintTransfer(connection, endpoint, { true }, { disconnected = true }, request)
                .send(byteArrayOf(1, 2, 3), 1, {}, {}, { fail("unexpected progress") })
        }

        assertTrue(error.message.orEmpty().contains("同步写入失败"))
        assertTrue(disconnected)
        verify(request).close()
    }

    @Test fun `zero byte transfer failure reopens connection and retries once`() {
        val staleRequest = mock<UsbRequest>()
        whenever(staleRequest.initialize(connection, endpoint)).thenReturn(true)
        whenever(staleRequest.queue(any<ByteBuffer>())).thenReturn(false)

        val freshConnection = mock<UsbDeviceConnection>()
        val freshEndpoint = mock<UsbEndpoint>()
        val freshRequest = mock<UsbRequest>()
        whenever(freshRequest.initialize(freshConnection, freshEndpoint)).thenReturn(true)
        lateinit var buffer: ByteBuffer
        whenever(freshRequest.queue(any<ByteBuffer>())).thenAnswer {
            buffer = it.getArgument(0)
            true
        }
        whenever(freshConnection.requestWait(1000L)).thenAnswer {
            buffer.position(buffer.limit())
            freshRequest
        }

        var reconnectCalls = 0
        repository.reconnectProvider = {
            reconnectCalls++
            for ((name, value) in listOf("currentConnection" to freshConnection, "bulkOutEndpoint" to freshEndpoint)) {
                UsbPrintRepositoryImpl::class.java.getDeclaredField(name).apply { isAccessible = true }
                    .set(repository, value)
            }
            true
        }
        repository.transferFactory = { conn, ep, isConn, disc ->
            val req = if (conn === connection) staleRequest else freshRequest
            UsbPrintTransfer(conn, ep, isConn, disc, req)
        }

        val sent = mutableListOf<Int>()
        repository.transferWithZeroByteRecovery(
            data = byteArrayOf(1, 2, 3, 4),
            copies = 1,
            checkActive = {},
            onWaiting = {},
            onBytesSent = sent::add
        )

        assertEquals(1, reconnectCalls)
        assertEquals(listOf(4), sent)
        verify(connection).close()
        verify(staleRequest).close()
        verify(freshRequest).close()
    }

    @Test fun `transfer failure after confirmed bytes does not reconnect or replay`() {
        val request = mock<UsbRequest>()
        whenever(request.initialize(connection, endpoint)).thenReturn(true)
        lateinit var buffer: ByteBuffer
        var queueCalls = 0
        whenever(request.queue(any<ByteBuffer>())).thenAnswer {
            buffer = it.getArgument(0)
            ++queueCalls == 1
        }
        whenever(connection.requestWait(1000L)).thenAnswer {
            buffer.position(2)
            request
        }

        var reconnectCalls = 0
        repository.reconnectProvider = {
            reconnectCalls++
            true
        }
        repository.transferFactory = { conn, ep, isConn, disc ->
            UsbPrintTransfer(conn, ep, isConn, disc, request)
        }

        val sent = mutableListOf<Int>()
        assertThrows(IOException::class.java) {
            repository.transferWithZeroByteRecovery(
                data = byteArrayOf(1, 2, 3, 4),
                copies = 1,
                checkActive = {},
                onWaiting = {},
                onBytesSent = sent::add
            )
        }

        assertEquals(0, reconnectCalls)
        assertEquals(listOf(2), sent)
        verify(connection).close()
    }
}
