package com.cprint.app.driver

import com.cprint.app.driver.catalog.DriverCatalog
import java.util.Locale

/**
 * IEEE-1284 identity parsing and catalog-driven driver selection.
 *
 * Every family is matched against its bundled model catalog; vendor IDs only
 * decide which families are consulted and in which order, so a model never
 * depends on a hard-coded name.
 */
object PrinterDriverRouter {
    enum class Family { ESCPR, GUTENPRINT, HPLIP, SPLIX, ESCPOS, ZPL, BRLASER, UNSUPPORTED }

    data class Identity(
        val raw: String?,
        val manufacturer: String?,
        val model: String?,
        val commands: Set<String>
    )

    data class Route(
        val family: Family,
        val pack: DriverPackager.DriverPack?,
        val modelId: String?,
        val ppd: String? = null,
        val colorDevice: Boolean? = null,
        val reason: String,
        val score: Int = 0
    )

    fun parseDeviceId(raw: String?): Identity {
        val fields = raw.orEmpty()
            .split(';')
            .mapNotNull { token ->
                val separator = token.indexOf(':').takeIf { it >= 0 }
                    ?: token.indexOf('=').takeIf { it >= 0 }
                    ?: return@mapNotNull null
                token.substring(0, separator).trim().uppercase(Locale.US) to token.substring(separator + 1).trim()
            }
            .toMap()
        val commandText = fields["CMD"] ?: fields["COMMAND SET"] ?: ""
        return Identity(
            raw = raw?.trim()?.takeIf { it.isNotEmpty() },
            manufacturer = fields["MFG"] ?: fields["MANUFACTURER"],
            model = fields["MDL"] ?: fields["MODEL"],
            commands = commandText.split(',').map { it.trim().uppercase(Locale.US) }.filter { it.isNotEmpty() }.toSet()
        )
    }

    fun route(vendorId: Int, identity: Identity, catalog: DriverCatalog? = null): Route {
        val manufacturer = identity.manufacturer.orEmpty()
        val model = identity.model.orEmpty().takeIf { it.isNotBlank() }
        val vendor = manufacturer.ifBlank { vendorName(vendorId) }
        val vendorKey = DriverCatalog.normalize(vendor)
        val isEpson = vendorId == EPSON_VID || vendorKey == "epson"
        val isHp = vendorId == HP_VID || vendorKey in setOf("hp", "hewlett packard", "apollo")
        val isBrother = vendorId == BROTHER_VID || vendorKey == "brother"
        val isSamsungLike = vendorId == SAMSUNG_VID ||
            vendorKey in setOf("samsung", "xerox", "fuji xerox", "fujixerox", "dell", "dell inc", "toshiba", "lexmark")

        fun match(family: Family) = catalog?.match(family, model, null, vendor)?.let { m ->
            Route(family, packOf(family), m.model.id ?: m.model.name, m.model.ppd, m.model.color,
                "${family.name.lowercase()} catalog match (${m.score}): ${m.model.name}", m.score)
        }
        fun fallback(family: Family, modelId: String?, reason: String) =
            Route(family, packOf(family), modelId, null, null, reason, 0)

        // Receipt/label printers advertise their language in CMD; label vendors by VID.
        val commands = identity.commands
        val wantsEscPos = commands.any { it.replace("-", "").replace(" ", "").replace("/", "") in setOf("ESCPOS", "ESCPOSP", "ESCP") }
        val wantsZpl = commands.any { it.contains("ZPL") } || commands.any { it.contains("EPL") }
        val isThermal = vendorKey in setOf("rongta", "xprinter", "gprinter", "hprt", "zics", "epos", "citizen", "bixolon", "posiflex", "fujitsu isotec", "woosim", "spinet", "winner", "custom")
        val isZebra = vendorId == ZEBRA_VID || vendorKey == "zebra"

        return when {
            wantsEscPos || (isThermal && !wantsZpl && model != null && !model.contains("TM-", true)) -> Route(
                Family.ESCPOS, null, model, null, null,
                "IEEE-1284 advertises ESC/POS or a thermal vendor", 0
            )
            wantsZpl || isZebra -> Route(
                Family.ZPL, null, model, null, null,
                "IEEE-1284 advertises ZPL/EPL or a Zebra vendor", 0
            )
            isEpson -> match(Family.ESCPR)
                ?: match(Family.GUTENPRINT)
                ?: epsonModelId(model)?.let { fallback(Family.ESCPR, it, "Epson printer not in any catalog; trying escpr with the IEEE-1284 model") }
                ?: unsupported("Epson printer did not report a model")
            isHp -> match(Family.HPLIP)
                ?: if (identity.commands.any { it.startsWith("PCL") }) {
                    fallback(
                        Family.HPLIP, null,
                        "HP printer not in the hplip catalog; using the generic PCL 5c/PCL XL PPD"
                    ).copy(ppd = GENERIC_PCL_PPD)
                } else null
                ?: match(Family.GUTENPRINT)
                ?: unsupported("HP printer not in the hplip catalog and no PCL command reported")
            isBrother -> match(Family.BRLASER)
                ?: match(Family.GUTENPRINT) // Brother inkjets and legacy lasers
                ?: unsupported("Brother printer not in any catalog")
            isSamsungLike -> match(Family.SPLIX)
                ?: match(Family.GUTENPRINT)
                ?: unsupported("$vendor printer not in any catalog")
            model != null -> match(Family.GUTENPRINT)
                ?: unsupported("No open driver for $vendor $model")
            else -> unsupported("Printer did not return an IEEE-1284 model")
        }
    }

    fun packOf(family: Family): DriverPackager.DriverPack? = when (family) {
        Family.ESCPR -> DriverPackager.DRV_ESCPR
        Family.GUTENPRINT -> DriverPackager.DRV_GUTENPRINT
        Family.HPLIP -> DriverPackager.DRV_HPLIP
        Family.SPLIX -> DriverPackager.DRV_SPLIX
        Family.ESCPOS, Family.ZPL -> null // internal encoders, no download needed
        Family.BRLASER -> DriverPackager.DRV_BRLASER
        Family.UNSUPPORTED -> null
    }

    /** Strips the marketing suffix Epson puts in IEEE-1284 IDs ("L3110 Series" -> "L3110"). */
    fun epsonModelId(model: String?): String? {
        val text = model ?: return null
        Regex("\\b(?:ET|L|XP|WF|PX|PM|TX|CX|SX|NX|BX|WF|M)-?\\d{3,5}[A-Z]{0,3}\\b", RegexOption.IGNORE_CASE)
            .find(text)?.value?.let { return it.replace("-", "").replace(" ", "").uppercase(Locale.US) }
        return text.replace(Regex("\\s+Series$", RegexOption.IGNORE_CASE), "").trim().takeIf { it.isNotEmpty() }
    }

    private fun unsupported(reason: String) = Route(Family.UNSUPPORTED, null, null, null, null, reason, 0)

    private fun vendorName(vendorId: Int): String = when (vendorId) {
        EPSON_VID -> "Epson"; HP_VID -> "HP"; SAMSUNG_VID -> "Samsung"
        0x04A9 -> "Canon"; 0x04F9 -> "Brother"; 0x0924 -> "Xerox"; 0x043D -> "Lexmark"
        0x0482 -> "Kyocera"; 0x05A0 -> "Ricoh"; 0x0625 -> "OKI"; 0x0488 -> "Pantum"
        else -> "0x%04X".format(vendorId)
    }

    const val GENERIC_PCL_PPD = "Generic-PCL_5c_PCL_XL_Printer.ppd"

    private const val EPSON_VID = 0x04B8
    private const val HP_VID = 0x03F0
    private const val SAMSUNG_VID = 0x04E8
    private const val ZEBRA_VID = 0x0A5F
    private const val BROTHER_VID = 0x04F9
}
