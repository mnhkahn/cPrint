package com.cprint.app.driver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.cprint.app.domain.model.Orientation
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.driver.filter.CupsFilter
import com.cprint.app.driver.filter.DriverFilter
import com.cprint.app.driver.filter.EscPosFilter
import com.cprint.app.driver.filter.EscprFilter
import com.cprint.app.driver.filter.ZplFilter
import com.cprint.app.driver.filter.GutenprintFilter
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * End-to-end pipeline: PDF page -> bitmap -> native driver (family-specific raster
 * protocol) -> printer-language bytes captured in memory.
 */
object PrintDriverEngine {

    /** Output from a real driver filter, ready to be written to the USB bulk endpoint. */
    class DriverOutput(
        val bytes: ByteArray,
        val diagnostics: String,
        val exitCode: Int,
        val family: PrinterDriverRouter.Family
    )

    class TestResult(
        val success: Boolean,
        val message: String,
        val outFile: File? = null,
        val outBytes: Long = 0,
        val headHex: String = "",
        val stderrLog: String = "",
        val exitCode: Int = -1
    )

    private const val MAX_DRIVER_OUTPUT_BYTES = 64 * 1024 * 1024
    private const val A4_WIDTH_PT = 595
    private const val A4_HEIGHT_PT = 842

    fun filterFor(family: PrinterDriverRouter.Family): DriverFilter = when (family) {
        PrinterDriverRouter.Family.ESCPR -> EscprFilter()
        PrinterDriverRouter.Family.HPLIP, PrinterDriverRouter.Family.SPLIX,
        PrinterDriverRouter.Family.BRLASER -> CupsFilter()
        PrinterDriverRouter.Family.GUTENPRINT -> GutenprintFilter()
        PrinterDriverRouter.Family.ESCPOS -> EscPosFilter()
        PrinterDriverRouter.Family.ZPL -> ZplFilter()
        PrinterDriverRouter.Family.UNSUPPORTED -> throw IllegalStateException("没有可用于这台打印机的驱动")
    }

    suspend fun renderPdfForUsb(
        context: Context,
        documentUri: String,
        pageIndexes: List<Int>,
        settings: PrintSettings,
        route: PrinterDriverRouter.Route
    ): DriverOutput {
        require(pageIndexes.isNotEmpty()) { "没有可打印的页面" }
        require(pageIndexes.size <= 255) { "单次最多打印 255 页，请拆分打印" }
        context.contentResolver.openFileDescriptor(Uri.parse(documentUri), "r")?.use { pfd ->
            PdfRenderer(pfd).use { renderer ->
                require(pageIndexes.all { it in 0 until renderer.pageCount }) { "PDF 页码无效" }
                return renderPages(context, pageIndexes.size, settings, route) { index, widthPx, heightPx ->
                    renderer.openPage(pageIndexes[index]).use { page ->
                        val bitmap = blankRaster(widthPx, heightPx)
                        page.render(bitmap, null, pageToRasterMatrix(page.width, page.height, widthPx, heightPx, settings.orientation), PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                        bitmap
                    }
                }
            }
        } ?: throw IllegalStateException("无法打开待打印 PDF")
    }

    suspend fun renderBitmapForUsb(
        context: Context,
        source: Bitmap,
        settings: PrintSettings,
        route: PrinterDriverRouter.Route
    ): DriverOutput = renderPages(context, 1, settings, route) { _, widthPx, heightPx ->
        val bitmap = blankRaster(widthPx, heightPx)
        val matrix = pageToRasterMatrix(source.width, source.height, widthPx, heightPx, settings.orientation)
        Canvas(bitmap).drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        bitmap
    }

    suspend fun runPipelineTest(
        context: Context,
        route: PrinterDriverRouter.Route,
        settings: PrintSettings = PrintSettings()
    ): TestResult = try {
        val output = renderPages(context, 1, settings, route) { _, widthPx, heightPx ->
            makeTestPage(widthPx, heightPx)
        }
        val outFile = File(context.getExternalFilesDir(null), "cprint_driver_test_${route.family.name.lowercase()}.bin")
        FileOutputStream(outFile).use { it.write(output.bytes) }
        val headHex = output.bytes.take(16).joinToString(" ") { "%02X".format(it) }
        Timber.d("Engine: ${route.family} produced ${output.bytes.size} bytes; exit=${output.exitCode}; head=$headHex; route=${route.reason}")
        TestResult(
            success = output.exitCode == 0 && output.bytes.isNotEmpty(),
            message = "${route.family} 管线跑通: ${route.reason}",
            outFile = outFile, outBytes = output.bytes.size.toLong(), headHex = headHex,
            stderrLog = output.diagnostics, exitCode = output.exitCode
        )
    } catch (e: Throwable) {
        Timber.e(e, "Engine: ${route.family} pipeline test failed")
        TestResult(success = false, message = "失败: ${e.message}", stderrLog = e.stackTraceToString().take(2000))
    }

    /**
     * Starts the native filter and watches it without sending anything, to tell
     * "crashes on startup" apart from "rejects our protocol". Debug/diagnostics only.
     */
    suspend fun probeDriver(context: Context, route: PrinterDriverRouter.Route, settleMillis: Long = 3_000): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val so = DriverPackager.ensureInstalled(context, route.pack ?: error("no pack for ${route.family}"))
            val plan = filterFor(route.family).plan(so, route, PrintSettings())
            val session = NativeDriver.start(so, plan.argv, plan.env)
            val report = StringBuilder("loaded ${so.name}; waiting ${settleMillis}ms\n")
            try {
                kotlinx.coroutines.delay(settleMillis)
                fun peek(stream: InputStream): String {
                    val available = runCatching { stream.available() }.getOrDefault(0)
                    if (available <= 0) return "<nothing>"
                    val buffer = ByteArray(available)
                    val n = stream.read(buffer)
                    return "${n} bytes: " + buffer.take(minOf(n, 64)).joinToString(" ") { "%02X".format(it) } +
                        (if (n > 64) " …" else "") + " | " + String(buffer, 0, minOf(n, 400)).replace('\n', '⏎')
                }
                report.append("stdout: ").append(peek(session.stdout)).append('\n')
                report.append("stderr: ").append(peek(session.stderr)).append('\n')
                session.closeStdin()
                val waiter = Thread { report.append("exit=").append(runCatching { session.waitFor() }.getOrElse { "wait failed: ${it.message}" }) }
                waiter.start()
                waiter.join(5_000)
                if (waiter.isAlive) report.append("still running after stdin close")
            } finally {
                session.destroy()
            }
            report.toString()
        }

    /**
     * Runs [renderPage] for each page and feeds the bitmaps through the routed
     * native driver. The filter's exit status and a non-empty output are both
     * required: USB accepting bytes is never treated as proof of a rendered page.
     */
    suspend fun renderPages(
        context: Context,
        pageCount: Int,
        settings: PrintSettings,
        route: PrinterDriverRouter.Route,
        renderPage: suspend (index: Int, widthPx: Int, heightPx: Int) -> Bitmap
    ): DriverOutput = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val filter = filterFor(route.family)
        val plan = if (filter.internal) {
            // Thermal/label encoders produce the byte stream in-process; no pack or process.
            filter.plan(File("/dev/null"), route, settings)
        } else {
            val pack = route.pack ?: throw IllegalStateException("没有可用于这台打印机的驱动: ${route.reason}")
            val so = DriverPackager.ensureInstalled(context, pack)
            filter.plan(so, route, settings)
        }
        Timber.d("Engine: ${route.family} dpi=${plan.dpiX}x${plan.dpiY} page=${plan.widthPx}x${plan.heightPx}")
        if (filter.internal) {
            return@withContext renderInternal(filter, plan, pageCount, route, renderPage)
        }

        val so = route.pack?.let { DriverPackager.ensureInstalled(context, it) }
            ?: throw IllegalStateException("没有可用于这台打印机的驱动: ${route.reason}")
        val session = NativeDriver.start(so, plan.argv, plan.env)
        val output = ByteArrayOutputStream()
        val diagnostics = StringBuilder()
        var readerFailure: Throwable? = null
        val printerIn: InputStream = if (plan.printerOutputOnStderr) session.stderr else session.stdout
        val diagnosticIn: InputStream? = if (plan.printerOutputOnStderr) null else session.stderr

        val stdoutThread = Thread {
            try {
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = printerIn.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_DRIVER_OUTPUT_BYTES) {
                        readerFailure = IllegalStateException("驱动输出超过 ${MAX_DRIVER_OUTPUT_BYTES / 1024 / 1024}MB")
                    }
                    // Keep draining even on overflow, or the native filter can
                    // block before it reaches its exit status.
                    if (readerFailure == null) output.write(buffer, 0, count)
                }
            } catch (e: Throwable) {
                readerFailure = e
            }
        }.apply { name = "${route.family.name.lowercase()}-output"; start() }
        val stderrThread = diagnosticIn?.let { stream ->
            Thread {
                try {
                    DriverDiagnostics.drain(stream, diagnostics, 32 * 1024)
                } catch (_: Exception) {
                    // The driver exit status remains authoritative if stderr closes early.
                }
            }.apply { name = "${route.family.name.lowercase()}-stderr"; start() }
        }

        try {
            val stdin = BufferedOutputStream(session.stdin, 256 * 1024)
            val io = DriverFilter.Io(stdin, session.stdout, session.stderr)
            try {
                filter.start(io, plan)
                if (plan.pageCountPrefix) stdin.write(byteArrayOf(pageCount.toByte()))
                for (index in 0 until pageCount) {
                    val bitmap = renderPage(index, plan.widthPx, plan.heightPx)
                    try {
                        filter.writePage(bitmap, io, plan, index)
                    } finally {
                        bitmap.recycle()
                    }
                }
                filter.finish(io, plan)
                stdin.flush()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The filter exited before consuming its input: report why, not just EPIPE.
                try { session.closeStdin() } catch (_: Exception) {}
                val earlyExit = runCatching { session.waitFor() }.getOrDefault(-1)
                stdoutThread.join(2_000)
                stderrThread?.join(2_000)
                throw IllegalStateException(
                    "${route.family} 驱动提前退出 (exit=$earlyExit): ${diagnostics.toString().trim().take(2000).ifEmpty { e.message ?: "no driver diagnostics" }}",
                    e
                )
            }
            session.closeStdin()

            val exitCode = session.waitFor()
            stdoutThread.join(10_000)
            stderrThread?.join(5_000)
            readerFailure?.let { throw IllegalStateException("读取驱动输出失败: ${it.message}", it) }
            if (exitCode != 0) {
                throw IllegalStateException("${route.family} 驱动退出码 $exitCode: ${diagnostics.toString().trim()}")
            }
            if (output.size() == 0) {
                throw IllegalStateException("${route.family} 驱动没有生成打印数据: ${diagnostics.toString().trim()}")
            }
            Timber.d("Engine: ${route.family} produced ${output.size()} bytes for $pageCount page(s)")
            DriverOutput(output.toByteArray(), diagnostics.toString().trim(), exitCode, route.family)
        } finally {
            try { session.closeStdin() } catch (_: Exception) {}
            session.destroy()
        }
    }

    /** In-process encoding path for thermal/label languages: no native process, no pipes. */
    private suspend fun renderInternal(
        filter: DriverFilter,
        plan: DriverFilter.Plan,
        pageCount: Int,
        route: PrinterDriverRouter.Route,
        renderPage: suspend (index: Int, widthPx: Int, heightPx: Int) -> Bitmap
    ): DriverOutput {
        val output = ByteArrayOutputStream(1 * 1024 * 1024)
        val stdin = BufferedOutputStream(output, 256 * 1024)
        val io = DriverFilter.Io(stdin, java.io.ByteArrayInputStream(ByteArray(0)), java.io.ByteArrayInputStream(ByteArray(0)))
        filter.start(io, plan)
        for (index in 0 until pageCount) {
            val bitmap = renderPage(index, plan.widthPx, plan.heightPx)
            try {
                filter.writePage(bitmap, io, plan, index)
            } finally {
                bitmap.recycle()
            }
        }
        filter.finish(io, plan)
        stdin.flush()
        val bytes = output.toByteArray()
        if (bytes.isEmpty()) throw IllegalStateException("${route.family} 没有生成打印数据")
        Timber.d("Engine: ${route.family} produced ${bytes.size} bytes for $pageCount page(s) (internal)")
        return DriverOutput(bytes, "", 0, route.family)
    }

    private fun blankRaster(widthPx: Int, heightPx: Int): Bitmap =
        Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.WHITE) }

    // Drivers consume rows in paper feed order. Fit the page to the same logical
    // sheet as the preview, then turn landscape onto that raster.
    internal fun pageToRasterMatrix(
        sourceWidth: Int,
        sourceHeight: Int,
        rasterWidth: Int,
        rasterHeight: Int,
        orientation: Orientation
    ): Matrix {
        val landscape = orientation == Orientation.LANDSCAPE
        val sheetWidth = if (landscape) rasterHeight else rasterWidth
        val sheetHeight = if (landscape) rasterWidth else rasterHeight
        return Matrix().apply {
            setRectToRect(
                RectF(0f, 0f, sourceWidth.toFloat(), sourceHeight.toFloat()),
                RectF(0f, 0f, sheetWidth.toFloat(), sheetHeight.toFloat()),
                Matrix.ScaleToFit.CENTER
            )
            if (landscape) {
                postRotate(-90f)
                postTranslate(0f, rasterHeight.toFloat())
            }
        }
    }

    private fun makeTestPage(widthPx: Int, heightPx: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val textPaint = Paint().apply {
            color = Color.BLACK
            textSize = heightPx / 42f
            isAntiAlias = true
        }
        val unit = widthPx / 595f
        canvas.drawText("cPrint driver pipeline test", 60f * unit, 100f * unit, textPaint)
        canvas.drawText("Color bars: red green blue black", 60f * unit, 145f * unit, textPaint)
        val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.BLACK)
        colors.forEachIndexed { i, c ->
            val paint = Paint().apply { color = c }
            val left = 60f * unit + i * 120f * unit
            canvas.drawRect(RectF(left, 200f * unit, left + 100f * unit, 300f * unit), paint)
        }
        canvas.drawText("The quick brown fox jumps over the lazy dog 0123456789", 60f * unit, 380f * unit, textPaint)
        return bitmap
    }
}
