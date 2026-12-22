package com.cprint.app.driver.filter

import android.graphics.Bitmap
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.driver.PrinterDriverRouter.Route
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

/**
 * Gutenprint speaks IJS (the Ghostscript InkJet Server protocol) on stdin/stdout:
 * handshake, OPEN, BEGIN_JOB, SET_PARAM per option, then per page BEGIN_PAGE,
 * SEND_DATA_BLOCK with raw RGB scanlines, END_PAGE; finally END_JOB and EXIT.
 * Printer bytes are written by the server to fd 2 (OutputFD=2), i.e. our stderr pipe.
 */
class GutenprintFilter : DriverFilter {

    class GutenPlan(
        argv: Array<String>, env: Map<String, String>, dpi: Int, widthPx: Int, heightPx: Int,
        val params: List<Pair<String, String>>
    ) : DriverFilter.Plan(argv, env, dpi, dpi, widthPx, heightPx, printerOutputOnStderr = true)

    private var client: IjsClient? = null

    override fun plan(library: File, route: Route, settings: PrintSettings): DriverFilter.Plan {
        val dpi = 300
        val widthPx = (settings.paperSize.widthMm / 25.4f * dpi).roundToInt()
        val heightPx = (settings.paperSize.heightMm / 25.4f * dpi).roundToInt()
        // libgutenprint loads its printer XML database from STP_DATA_PATH and
        // refuses to start (silent exit 1) without it; STP_VERSION must match
        // the compiled module version.
        val dataPath = java.io.File(library.parentFile, "printers.xml").takeIf { it.exists() }
            ?.parentFile?.absolutePath
            ?: error("gutenprint data (printers.xml) missing from ${library.parentFile}")
        // ijsgutenprint rejects the job unless STP_VERSION equals the compiled module
        // version exactly, trailing letters stripped ("5.2.8-pre1s" -> "5.2.8-pre1").
        val version = route.pack?.version?.trimEnd { !it.isDigit() } ?: "5.2"
        val params = buildList {
            add("OutputFD" to "2")
            // The shim validates this against its compiled module version when it
            // processes the first raster row, not at SET_PARAM time.
            add("STP_VERSION" to version)
            add("NumChan" to "3")
            add("BitsPerSample" to "8")
            add("ColorSpace" to "DeviceRGB")
            add("Width" to widthPx.toString())
            add("Height" to heightPx.toString())
            add("Dpi" to "${dpi}x$dpi")
            add("DeviceModel" to (route.modelId ?: error("gutenprint needs a DeviceModel")))
            add("PageSize" to settings.paperSize.value)
        }
        return GutenPlan(
            arrayOf(library.absolutePath),
            mapOf("STP_DATA_PATH" to dataPath, "STP_VERSION" to version),
            dpi, widthPx, heightPx, params
        )
    }

    override suspend fun start(io: DriverFilter.Io, plan: DriverFilter.Plan) {
        val ijs = IjsClient(io.stdin, io.stdout)
        if (!ijs.handshake()) error("gutenprint IJS handshake failed")
        ijs.expectOk("open") { ijs.request(IjsClient.OPEN, null) }
        ijs.expectOk("begin_job") { ijs.request(IjsClient.BEGIN_JOB, ijs.jobId(0)) }
        plan as GutenPlan
        for ((name, value) in plan.params) {
            val status = ijs.setParam(name, value)
            if (status != IjsClient.OK) {
                val message = "gutenprint rejected $name=$value (status $status)"
                if (name in REQUIRED_PARAMS) error(message) else Timber.w(message)
            }
        }
        client = ijs
    }

    override suspend fun writePage(bitmap: Bitmap, io: DriverFilter.Io, plan: DriverFilter.Plan, pageIndex: Int) {
        val ijs = checkNotNull(client) { "gutenprint session not started" }
        ijs.expectOk("begin_page") { ijs.request(IjsClient.BEGIN_PAGE, ijs.jobId(0)) }
        val width = bitmap.width
        val rowBytes = width * 3
        // One row per block: the reference client streams whole rows and the
        // server's receive buffer is only 4096 bytes per frame header read.
        val rowsPerBlock = 1
        val pixels = IntArray(width * rowsPerBlock)
        val bytes = ByteArray(pixels.size * 3)
        var y = 0
        while (y < bitmap.height) {
            currentCoroutineContext().ensureActive()
            val rows = minOf(rowsPerBlock, bitmap.height - y)
            bitmap.getPixels(pixels, 0, width, 0, y, width, rows)
            var offset = 0
            for (index in 0 until width * rows) {
                val pixel = pixels[index]
                bytes[offset++] = (pixel ushr 16 and 0xff).toByte()
                bytes[offset++] = (pixel ushr 8 and 0xff).toByte()
                bytes[offset++] = (pixel and 0xff).toByte()
            }
            ijs.expectOk("send_data_block") { ijs.sendData(bytes, offset) }
            y += rows
        }
        ijs.expectOk("end_page") { ijs.request(IjsClient.END_PAGE, ijs.jobId(0)) }
    }

    override suspend fun finish(io: DriverFilter.Io, plan: DriverFilter.Plan) {
        val ijs = client ?: return
        ijs.expectOk("end_job") { ijs.request(IjsClient.END_JOB, ijs.jobId(0)) }
        ijs.request(IjsClient.EXIT, null)
        client = null
    }

    private fun IjsClient.expectOk(step: String, request: () -> Int) {
        val status = request()
        if (status != IjsClient.OK) error("gutenprint IJS $step failed (status $status)")
    }

    companion object {
        private const val BLOCK_BYTES = 16 * 1024
        private val REQUIRED_PARAMS = setOf("OutputFD", "NumChan", "BitsPerSample", "ColorSpace", "Width", "Height", "Dpi", "DeviceModel")
    }
}

/** Wire-level IJS client for the request/response channel of one driver process. */
class IjsClient(private val out: OutputStream, private val input: InputStream) {
    private val dataOut = DataOutputStream(out)
    private val dataIn = DataInputStream(input)

    /** Mirrors NokoPrint's verified handshake against the same shim: 0xFC, expect 0xAB. */
    fun handshake(): Boolean {
        dataOut.write(IJS_HELO)
        dataOut.flush()
        if (readLine() != "IJS") return false
        if (dataIn.readUnsignedByte() != 0xAB) return false
        if (readLine() != "v1") return false
        E(PING, 30)
        val status = dataIn.readInt()
        val length = dataIn.readInt() - 12
        val version = dataIn.readInt()
        if (length > 0) dataIn.readFully(ByteArray(length))
        return status == 3 && version >= 30
    }

    private fun E(command: Int, arg: Int) {
        dataOut.writeInt(command)
        dataOut.writeInt(12)
        dataOut.writeInt(arg)
        dataOut.flush()
    }

    fun jobId(id: Int): ByteArray = ByteArray(4).also {
        it[0] = (id ushr 24).toByte(); it[1] = (id ushr 16).toByte(); it[2] = (id ushr 8).toByte(); it[3] = id.toByte()
    }

    /** Sends a command with [payload] (after the 8-byte header) and returns the status word. */
    fun request(command: Int, payload: ByteArray?): Int {
        dataOut.writeInt(command)
        dataOut.writeInt(8 + (payload?.size ?: 0))
        payload?.let { dataOut.write(it) }
        dataOut.flush()
        return readStatus()
    }

    fun setParam(name: String, value: String): Int {
        val n = name.toByteArray(Charsets.US_ASCII)
        val v = value.toByteArray(Charsets.US_ASCII)
        dataOut.writeInt(SET_PARAM)
        dataOut.writeInt(v.size + n.size + 16 + 1)
        dataOut.writeInt(0)
        dataOut.writeInt(v.size + n.size + 1)
        dataOut.write(n); dataOut.write(0); dataOut.write(v)
        dataOut.flush()
        return readStatus()
    }

    fun getParam(name: String): String? {
        val n = name.toByteArray(Charsets.US_ASCII)
        dataOut.writeInt(GET_PARAM)
        dataOut.writeInt(n.size + 13)
        dataOut.writeInt(0)
        dataOut.write(n); dataOut.write(0)
        dataOut.flush()
        val status = dataIn.readInt()
        val length = dataIn.readInt() - 8
        val body = ByteArray(length.coerceAtLeast(0))
        if (length > 0) dataIn.readFully(body)
        return if (status == OK) String(body, Charsets.US_ASCII).trimEnd('\u0000') else null
    }

    fun sendData(data: ByteArray, length: Int): Int {
        dataOut.writeInt(SEND_DATA_BLOCK)
        dataOut.writeInt(16)
        dataOut.writeInt(0)
        dataOut.writeInt(length)
        dataOut.flush()
        dataOut.write(data, 0, length)
        dataOut.flush()
        return readStatus()
    }

    private fun readStatus(): Int {
        val status = dataIn.readInt()
        val length = dataIn.readInt() - 8
        if (length > 0) {
            var remaining = length
            val skip = ByteArray(minOf(remaining, 8192))
            while (remaining > 0) {
                val n = dataIn.read(skip, 0, minOf(remaining, skip.size))
                if (n < 0) break
                remaining -= n
            }
        }
        return status
    }

    private fun readLine(): String {
        val sb = StringBuilder()
        while (true) {
            val b = dataIn.read()
            if (b < 0 || b == '\n'.code) break
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    companion object {
        const val OK = 0
        const val PING = 2
        const val PONG = 3
        const val OPEN = 4
        const val BEGIN_JOB = 6
        const val END_JOB = 7
        const val SET_PARAM = 12
        const val GET_PARAM = 13
        const val BEGIN_PAGE = 14
        const val SEND_DATA_BLOCK = 15
        const val END_PAGE = 16
        const val EXIT = 17

        private val IJS_HELO = byteArrayOf('I'.code.toByte(), 'J'.code.toByte(), 'S'.code.toByte(), '\n'.code.toByte(), 0xFC.toByte(), 'v'.code.toByte(), '1'.code.toByte(), '\n'.code.toByte())
    }
}
