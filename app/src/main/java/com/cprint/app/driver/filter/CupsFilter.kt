package com.cprint.app.driver.filter

import android.graphics.Bitmap
import com.cprint.app.domain.model.ColorMode
import com.cprint.app.domain.model.DuplexMode
import com.cprint.app.domain.model.PrintQuality
import com.cprint.app.domain.model.PrintSettings
import com.cprint.app.driver.PrinterDriverRouter.Route
import com.cprint.app.driver.ppd.PpdFile
import com.cprint.app.driver.raster.CupsPageHeader
import com.cprint.app.driver.raster.CupsPixelFormat
import com.cprint.app.driver.raster.CupsRasterWriter
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * CUPS raster filters (hpcups, rastertoqpdl/rastertospl): standard filter argv
 * `job-id user title copies options`, the PPD path in $PPD, and a CUPS Raster v2
 * stream on stdin whose header mirrors the marked PPD choices.
 */
class CupsFilter : DriverFilter {

    class CupsPlan(
        argv: Array<String>, env: Map<String, String>, dpiX: Int, dpiY: Int, widthPx: Int, heightPx: Int,
        val header: CupsPageHeader, val format: CupsPixelFormat
    ) : DriverFilter.Plan(argv, env, dpiX, dpiY, widthPx, heightPx)

    override fun plan(library: File, route: Route, settings: PrintSettings): DriverFilter.Plan {
        val ppdName = route.ppd ?: error("${route.family} needs a PPD for ${route.modelId}")
        val ppdFile = File(library.parentFile, "ppd/$ppdName")
        if (!ppdFile.exists()) error("PPD missing from driver pack: $ppdName")
        val ppd = PpdFile.load(ppdFile)

        val selection = selectOptions(ppd, settings)
        val dict = ppd.settings(selection)

        val resolution = numbers(dict["HWResolution"])
        val dpiX = resolution?.getOrNull(0)?.roundToInt() ?: 600
        val dpiY = resolution?.getOrNull(1)?.roundToInt() ?: dpiX

        val pageSizePoints = numbers(dict["PageSize"])
        val widthPt = pageSizePoints?.getOrNull(0) ?: (settings.paperSize.widthMm / 25.4 * 72.0)
        val heightPt = pageSizePoints?.getOrNull(1) ?: (settings.paperSize.heightMm / 25.4 * 72.0)
        val widthPx = (widthPt / 72.0 * dpiX).roundToInt()
        val heightPx = (heightPt / 72.0 * dpiY).roundToInt()

        val colorSpace = (dict["cupsColorSpace"] as? PpdFile.Value.Num)?.int
        val bitsPerColor = (dict["cupsBitsPerColor"] as? PpdFile.Value.Num)?.int ?: 8
        val format = CupsPixelFormat.of(colorSpace ?: -1, bitsPerColor)
            ?: if (settings.colorMode == ColorMode.COLOR) CupsPixelFormat.RGB8 else CupsPixelFormat.K1

        val header = CupsPageHeader.fromPpd(
            dict, format, widthPx, heightPx,
            pageSizeName = selection["PageSize"] ?: ppd.option("PageSize")?.default.orEmpty()
        )
        val options = selection.entries.joinToString(" ") { (k, v) -> "$k=$v" }
        val argv = arrayOf(library.absolutePath, "1", "cprint", "cPrint", "1", options)
        val env = mapOf(
            "PPD" to ppdFile.absolutePath,
            "CUPS_DATADIR" to library.parentFile!!.absolutePath,
            "CUPS_SERVERBIN" to library.parentFile!!.absolutePath
        )
        return CupsPlan(argv, env, dpiX, dpiY, widthPx, heightPx, header, format)
    }

    /** A CUPS Raster stream starts with one `RaS2` magic before the first page header. */
    override suspend fun start(io: DriverFilter.Io, plan: DriverFilter.Plan) {
        io.stdin.write(CupsRasterWriter.magic())
    }

    override suspend fun writePage(bitmap: Bitmap, io: DriverFilter.Io, plan: DriverFilter.Plan, pageIndex: Int) {
        plan as CupsPlan
        CupsRasterWriter.writePage(bitmap, io.stdin, plan.header, plan.format)
    }

    /** Maps app settings onto PPD choices, dropping anything the PPD does not offer. */
    internal fun selectOptions(ppd: PpdFile, settings: PrintSettings): Map<String, String> {
        val selection = LinkedHashMap<String, String>()
        val sizeOption = ppd.option("PageSize")
        if (sizeOption?.isSupported == true) {
            val wanted = settings.paperSize.value.replaceFirstChar {
                if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString()
            }
            val duplex = settings.duplexMode != DuplexMode.SINGLE
            val chosen = when {
                duplex && sizeOption.supports("$wanted.Duplex") -> "$wanted.Duplex"
                sizeOption.supports(wanted) -> wanted
                else -> closestPageSize(sizeOption, settings)?.name
            }
            chosen?.let { selection["PageSize"] = it }
        }
        val colorOption = ppd.option("ColorModel")
        if (colorOption?.isSupported == true) {
            pickColorModel(colorOption, settings.colorMode)?.let { selection["ColorModel"] = it }
        }
        for (keyword in listOf("OutputMode", "Resolution")) {
            val option = ppd.option(keyword) ?: continue
            if (!option.isSupported) continue
            pickQuality(option, settings.quality)?.let { selection[keyword] = it }
        }
        val duplexOption = ppd.option("Duplex")
        if (duplexOption?.isSupported == true) {
            val wanted = when (settings.duplexMode) {
                DuplexMode.SINGLE -> "None"
                DuplexMode.LONG_EDGE -> "DuplexNoTumble"
                DuplexMode.SHORT_EDGE -> "DuplexTumble"
            }
            if (duplexOption.supports(wanted)) selection["Duplex"] = wanted
        }
        return selection
    }

    private fun pickColorModel(option: PpdFile.Option, mode: ColorMode): String? {
        val names = option.choices.keys
        val preferred: List<String> = if (mode == ColorMode.COLOR) {
            listOf("RGB", "Color", "CMYK")
        } else {
            listOf("Gray", "GrayScale", "Grayscale", "Black", "Mono", "Monochrome")
        }
        preferred.firstOrNull { option.supports(it) }?.let { return it }
        val keyword = if (mode == ColorMode.COLOR) listOf("color", "rgb", "cmyk") else listOf("gray", "grey", "black", "mono")
        return names.firstOrNull { name -> keyword.any { name.contains(it, ignoreCase = true) } }
            ?: option.default?.takeIf { option.supports(it) }
    }

    private fun pickQuality(option: PpdFile.Option, quality: PrintQuality): String? {
        val names = option.choices.keys
        val byName = when (quality) {
            PrintQuality.DRAFT -> names.firstOrNull { it.equals("Draft", true) }
            PrintQuality.HIGH, PrintQuality.BEST ->
                names.firstOrNull { it.equals("Best", true) } ?: names.firstOrNull { it.equals("HiResPhoto", true) }
            PrintQuality.NORMAL -> null
        }
        byName?.let { return it }
        val byDpi = names.mapNotNull { name -> Regex("(\\d+)").find(name)?.value?.toIntOrNull()?.let { it to name } }
        if (byDpi.size > 1) {
            return when (quality) {
                PrintQuality.DRAFT -> byDpi.minByOrNull { it.first }?.second
                PrintQuality.HIGH, PrintQuality.BEST -> byDpi.maxByOrNull { it.first }?.second
                PrintQuality.NORMAL -> option.default?.takeIf { option.supports(it) }
            }
        }
        return when (quality) {
            PrintQuality.NORMAL -> option.default?.takeIf { option.supports(it) }
            else -> null
        }
    }

    private fun closestPageSize(option: PpdFile.Option, settings: PrintSettings): PpdFile.Choice? {
        val widthPt = settings.paperSize.widthMm / 25.4 * 72.0
        val heightPt = settings.paperSize.heightMm / 25.4 * 72.0
        return option.choices.values
            .mapNotNull { choice ->
                val size = numbers(choice.code["PageSize"]) ?: return@mapNotNull null
                if (size.size < 2) return@mapNotNull null
                val err = maxOf(abs(size[0] - widthPt), abs(size[1] - heightPt))
                if (err > 12.0) null else choice to err
            }
            .minByOrNull { it.second }?.first
    }

    private fun numbers(value: PpdFile.Value?): List<Double>? = (value as? PpdFile.Value.List)?.items?.mapNotNull {
        (it as? PpdFile.Value.Num)?.number
    }
}
