package com.cprint.app.driver.filter

import android.graphics.Bitmap
import com.cprint.app.domain.model.ColorMode
import com.cprint.app.domain.model.DuplexMode
import com.cprint.app.domain.model.PrintQuality
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.driver.EscprRasterFormat
import com.cprint.app.driver.EscprRasterWriter
import com.cprint.app.driver.PrinterDriverRouter.Route
import java.io.File

/**
 * libescpr wrapper protocol: a positional argv, then on stdin one page-count byte
 * followed by, per page, an index byte and width*3 (RGB) or width (MONO) bytes per row.
 */
class EscprFilter : DriverFilter {
    internal class EscprPlan(
        argv: Array<String>, dpi: Int, widthPx: Int, heightPx: Int,
        val format: EscprRasterFormat
    ) : DriverFilter.Plan(argv, emptyMap(), dpi, dpi, widthPx, heightPx, pageCountPrefix = true)

    override fun plan(library: File, route: Route, settings: PrintSettings): DriverFilter.Plan {
        val dpi = 300
        val widthPx = (settings.paperSize.widthMm / 25.4f * dpi).toInt()
        val heightPx = (settings.paperSize.heightMm / 25.4f * dpi).toInt()
        val format = if (settings.colorMode == ColorMode.COLOR) EscprRasterFormat.RGB else EscprRasterFormat.GRAY
        val argv = arrayOf(
            library.absolutePath,
            route.modelId ?: error("escpr needs a model id"),
            widthPx.toString(), heightPx.toString(), dpi.toString(),
            format.ink,
            settings.paperSize.value,
            mediaQuality(settings.quality),
            duplexValue(settings.duplexMode),
            "Auto", "0", "0", "0"
        )
        return EscprPlan(argv, dpi, widthPx, heightPx, format)
    }

    override suspend fun writePage(bitmap: Bitmap, io: DriverFilter.Io, plan: DriverFilter.Plan, pageIndex: Int) {
        io.stdin.write(byteArrayOf(pageIndex.toByte()))
        EscprRasterWriter.write(bitmap, io.stdin, (plan as EscprPlan).format)
    }

    private fun mediaQuality(quality: PrintQuality): String = when (quality) {
        PrintQuality.DRAFT -> "PLAIN_DRAFT"
        PrintQuality.NORMAL -> "PLAIN_NORMAL"
        PrintQuality.HIGH, PrintQuality.BEST -> "PLAIN_HIGH"
    }

    private fun duplexValue(mode: DuplexMode): String = when (mode) {
        DuplexMode.SINGLE -> "None"
        DuplexMode.LONG_EDGE -> "DuplexNoTumble"
        DuplexMode.SHORT_EDGE -> "DuplexTumble"
    }
}
