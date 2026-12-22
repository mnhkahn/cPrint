package com.cprint.app.driver.catalog

import android.content.Context
import com.cprint.app.driver.PrinterDriverRouter.Family
import org.json.JSONObject
import java.io.InputStream

/**
 * Model database for every driver family, bundled as a JSON asset so routing
 * works before any driver pack is downloaded. Entries come from each driver's
 * own upstream metadata (hplip/splix PPDs, gutenprint printers.xml, escpr model
 * table); see tools/build_driver_catalog.py.
 */
class DriverCatalog private constructor(private val families: Map<Family, List<Model>>) {

    class Model(json: JSONObject) {
        val name: String = json.optString("name")
        val id: String? = json.optString("id").takeIf { it.isNotEmpty() }
        val ppd: String? = json.optString("ppd").takeIf { it.isNotEmpty() }
        val manufacturer: String? = json.optString("manufacturer").takeIf { it.isNotEmpty() }
        val mdl1284: String? = json.optString("mdl").takeIf { it.isNotEmpty() }
        val cmd: String? = json.optString("cmd").takeIf { it.isNotEmpty() }
        val products: List<String> = json.optJSONArray("products")?.let { arr ->
            List(arr.length()) { arr.optString(it) }
        }.orEmpty()
        val color: Boolean = json.optBoolean("color")
        val keys: List<String> = buildList {
            add(normalize(name))
            manufacturer?.let { mfg ->
                stripManufacturer(name, mfg)?.let { add(normalize(it)) }
            }
            mdl1284?.let { add(normalize(it)) }
            products.forEach { add(normalize(it)) }
        }.filter { it.isNotEmpty() }.distinct()
    }

    class Match(val model: Model, val score: Int)

    fun models(family: Family): List<Model> = families[family].orEmpty()

    /**
     * Finds the catalog model that best matches an IEEE-1284 identity. [vendor]
     * is the printer's manufacturer (already normalized by the router) and is used
     * only to reject models from a different vendor.
     */
    fun match(family: Family, model: String?, mdl1284: String?, vendor: String?): Match? {
        val queries = listOf(model, mdl1284).mapNotNull { it?.takeIf { t -> t.isNotBlank() }?.let(::normalize) }
            .filter { it.isNotEmpty() }.distinct()
        if (queries.isEmpty()) return null
        var best: Match? = null
        for (candidate in models(family)) {
            if (vendor != null && candidate.manufacturer != null && !sameVendor(vendor, candidate.manufacturer)) continue
            val score = queries.maxOf { q -> candidate.keys.maxOf { key -> score(q, key) } }
            if (score > 0 && (best == null || score > best!!.score)) best = Match(candidate, score)
        }
        return best
    }

    companion object {
        const val ASSET_PATH = "driver/driver_catalog.json"

        fun load(context: Context): DriverCatalog =
            context.assets.open(ASSET_PATH).use(::load)

        fun load(stream: InputStream): DriverCatalog = load(stream.readBytes().toString(Charsets.UTF_8))

        fun load(json: String): DriverCatalog {
            val root = JSONObject(json)
            val familiesObj = root.optJSONObject("families") ?: return DriverCatalog(emptyMap())
            val families = Family.entries.mapNotNull { family ->
                val array = familiesObj.optJSONArray(family.name.lowercase()) ?: return@mapNotNull null
                family to List(array.length()) { Model(array.getJSONObject(it)) }
            }.toMap()
            return DriverCatalog(families)
        }

        private val FILLER = setOf(
            "series", "printer", "mfp", "multifunction", "all", "in", "one", "the", "aio",
            "inc", "corp", "co", "ltd", "gmbh", "kk", "company"
        )

        fun normalize(text: String): String =
            text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() && it !in FILLER }.joinToString(" ")

        private fun stripManufacturer(name: String, manufacturer: String): String? {
            val mfg = normalize(manufacturer)
            val full = normalize(name)
            return when {
                mfg.isNotEmpty() && full.startsWith("$mfg ") -> full.removePrefix("$mfg ")
                else -> null
            }
        }

        private val VENDOR_ALIASES = listOf(
            setOf("hp", "hewlett packard", "apollo"),
            setOf("epson"),
            setOf("samsung", "del", "toshiba"),
            setOf("xerox", "fuji xerox", "fujixerox"),
            setOf("canon"),
            setOf("brother"),
            setOf("lexmark"),
            setOf("konica minolta", "konica", "minolta"),
            setOf("ricoh", "infotec", "nrg", "lanier", "savin", "gestetner"),
            setOf("kyocera", "kyocera mita", "mita"),
            setOf("oki", "okidata"),
            setOf("sony"),
            setOf("panasonic"),
            setOf("apple"),
            setOf("generic")
        )

        fun sameVendor(a: String, b: String): Boolean {
            val x = normalize(a)
            val y = normalize(b)
            if (x.isEmpty() || y.isEmpty()) return true
            if (x == y || x.startsWith(y) || y.startsWith(x)) return true
            return VENDOR_ALIASES.any { x in it && y in it }
        }

        internal fun score(query: String, key: String): Int {
            if (query == key) return 100
            val qs = query.split(' ').filter { it.isNotEmpty() }.toSet()
            val ks = key.split(' ').filter { it.isNotEmpty() }.toSet()
            if (qs.isEmpty() || ks.isEmpty()) return 0
            if (qs == ks) return 100
            if (key.startsWith("$query ") || query.startsWith("$key ")) return 85
            val exactSubset = ks.containsAll(qs)
            val exactSuperset = qs.containsAll(ks)
            if (exactSubset) return (70 - (ks.size - qs.size) * 4).coerceAtLeast(40)
            if (exactSuperset) return (65 - (qs.size - ks.size) * 4).coerceAtLeast(35)
            // Model numbers often gain suffix letters per region ("CLP-310" vs "CLP-310N").
            if (covers(qs, ks)) return (55 - (ks.size - qs.size) * 4).coerceAtLeast(30)
            if (covers(ks, qs)) return (50 - (qs.size - ks.size) * 4).coerceAtLeast(25)
            val shared = qs.intersect(ks)
            val hasModelToken = shared.any { it.any(Char::isDigit) }
            return if (hasModelToken && shared.size >= 2 && shared.size * 3 >= maxOf(qs.size, ks.size) * 2) 30 else 0
        }

        /** True when every token of [small] equals or extends a token of [large]. */
        private fun covers(small: Set<String>, large: Set<String>): Boolean {
            if (small.size > large.size) return false
            return small.all { s -> large.any { l -> l == s || (s.length >= 3 && l.startsWith(s)) || (l.length >= 3 && s.startsWith(l)) } }
        }
    }
}
