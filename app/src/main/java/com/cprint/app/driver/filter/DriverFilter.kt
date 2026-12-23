package com.cprint.app.driver.filter

import android.graphics.Bitmap
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.driver.PrinterDriverRouter.Route
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * One driver family's way of turning a print job into native argv/env plus a
 * page raster stream. Implementations only describe the protocol; [com.cprint.app.driver.PrintDriverEngine]
 * owns process lifecycle and the stream plumbing for printer output and diagnostics.
 */
interface DriverFilter {
    /** argv[0] must be the driver library path; env is passed as KEY=VALUE pairs. */
    open class Plan(
        val argv: Array<String>,
        val env: Map<String, String>,
        val dpiX: Int,
        val dpiY: Int,
        val widthPx: Int,
        val heightPx: Int,
        /** When true the printer bytes arrive on stderr and stdout is the filter's control channel. */
        val printerOutputOnStderr: Boolean = false,
        /** When true the engine writes a one-byte page count before the first page. */
        val pageCountPrefix: Boolean = false
    )

    /** The native filter's pipes. Only the stream named by the plan carries printer output. */
    class Io(val stdin: OutputStream, val stdout: InputStream, val stderr: InputStream)

    /**
     * True when the filter encodes bytes itself (thermal/label languages) and the
     * engine must not spawn a native driver process; [Plan.argv][Plan] is ignored.
     */
    val internal: Boolean get() = false

    fun plan(library: File, route: Route, settings: PrintSettings): Plan

    /** Runs once the native filter is running, before the engine touches stdin for pages. */
    suspend fun start(io: Io, plan: Plan) {}

    /** Serializes one rendered page in the driver's expected input format. */
    suspend fun writePage(bitmap: Bitmap, io: Io, plan: Plan, pageIndex: Int)

    /** Runs after the last page, while stdin is still open. */
    suspend fun finish(io: Io, plan: Plan) {}
}
