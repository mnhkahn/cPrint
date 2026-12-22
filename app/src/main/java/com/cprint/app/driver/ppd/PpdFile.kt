package com.cprint.app.driver.ppd

import java.io.File

/**
 * Minimal read-only PPD reader. Only the parts a CUPS raster producer needs:
 * identity attributes and the `<<...>>setpagedevice` code of option choices,
 * which is where CUPS stores the raster header fields for each choice.
 */
class PpdFile private constructor(
    val file: File,
    private val attributes: Map<String, List<String>>,
    private val options: Map<String, Option>
) {

    sealed class Value {
        data class Num(val number: Double) : Value() {
            val int: Int get() = number.toInt()
        }
        data class Str(val text: String) : Value()
        data class List(val items: kotlin.collections.List<Value>) : Value()
        data class Name(val text: String) : Value()
    }

    class Choice(val name: String, val code: Map<String, Value>)

    class Option internal constructor(val keyword: String, val default: String?, choices: Collection<Choice>) {
        val choices: Map<String, Choice> = choices.associateBy { it.name }
        fun choice(name: String): Choice? = choices[name]
        fun code(name: String?): Map<String, Value> = name?.let { choices[it]?.code } ?: emptyMap()
        fun supports(name: String): Boolean = choices.containsKey(name)
        val isSupported: Boolean get() = choices.isNotEmpty()
    }

    val manufacturer: String? get() = attr("Manufacturer")
    val modelName: String? get() = attr("ModelName")
    val nickName: String? get() = attr("NickName")
    val pcFileName: String? get() = attr("PCFileName")
    val device1284: String? get() = attr("1284DeviceID")
    val products: List<String> get() = attrs("Product").map { it.removeSurrounding("(", ")").trim() }
    val colorDevice: Boolean get() = attr("ColorDevice")?.equals("true", ignoreCase = true) == true

    fun option(keyword: String): Option? = options[keyword]

    /**
     * Merged `setpagedevice` dictionary for the selected choices, falling back to PPD
     * defaults. `PageRegion` mirrors `PageSize` geometry but its default is usually
     * Letter, so it is skipped whenever PageSize is chosen explicitly.
     */
    fun settings(selection: Map<String, String?>): Map<String, Value> {
        val merged = LinkedHashMap<String, Value>()
        options.values
            .filter { option -> !(option.keyword == "PageRegion" && selection.containsKey("PageSize")) }
            .forEach { option ->
                val chosen = selection[option.keyword]?.takeIf { option.supports(it) } ?: option.default
                option.code(chosen).forEach { (key, value) -> merged[key] = value }
            }
        return merged
    }

    private fun attr(name: String): String? = attributes[name]?.lastOrNull()?.unquoted()
    private fun attrs(name: String): List<String> = attributes[name].orEmpty().map { it.unquoted() }

    companion object {
        private val IGNORED_KEYWORDS = setOf(
            "OpenUI", "CloseUI", "OpenGroup", "CloseGroup", "UIConstraints", "NonUIConstraints"
        )

        fun load(file: File): PpdFile = parse(file, file.readText(Charsets.ISO_8859_1))

        internal fun parse(file: File, text: String): PpdFile {
            val builders = LinkedHashMap<String, ChoicesBuilder>()
            val attributes = LinkedHashMap<String, MutableList<String>>()
            text.lineSequence().forEach { line ->
                if (!line.startsWith("*") || line.startsWith("*%")) return@forEach
                val colon = line.indexOf(':')
                if (colon <= 0) return@forEach
                val head = line.substring(1, colon).trim()
                val body = line.substring(colon + 1).trim()
                val keywordPart = head.substringBefore('/').trim()
                val space = keywordPart.indexOf(' ')
                if (space < 0) {
                    if (keywordPart.startsWith("Default") && keywordPart.length > "Default".length) {
                        val option = keywordPart.substring("Default".length)
                        builders.getOrPut(option) { ChoicesBuilder(option) }.default = body.unquoted()
                    } else if (keywordPart !in IGNORED_KEYWORDS) {
                        attributes.getOrPut(keywordPart) { mutableListOf() }.add(body)
                    }
                    return@forEach
                }
                val keyword = keywordPart.substring(0, space)
                val choiceName = keywordPart.substring(space + 1).trim()
                builders.getOrPut(keyword) { ChoicesBuilder(keyword) }
                    .choices.add(Choice(choiceName, parseSnippet(body)))
            }
            val options = builders.mapValues { (_, b) -> Option(b.keyword, b.default, b.choices) }
            return PpdFile(file, attributes, options)
        }

        private fun String.unquoted(): String {
            val trimmed = trim()
            if (trimmed.length >= 2 && trimmed.first() == '"' && trimmed.last() == '"') {
                return trimmed.substring(1, trimmed.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            }
            return trimmed
        }

        /** Parses the `<<...>>` dictionary of a PPD code string. */
        internal fun parseSnippet(code: String): Map<String, Value> {
            val start = code.indexOf("<<")
            val end = code.lastIndexOf(">>")
            if (start < 0 || end <= start) return emptyMap()
            return parseDictionary(code.substring(start + 2, end))
        }

        internal fun parseDictionary(body: String): Map<String, Value> {
            val result = LinkedHashMap<String, Value>()
            var i = 0
            while (i < body.length) {
                if (body[i] != '/') { i++; continue }
                val keyStart = i + 1
                var j = keyStart
                while (j < body.length && body[j] != '/' && body[j] != '[' && body[j] != '(' && !body[j].isWhitespace()) j++
                val key = body.substring(keyStart, j)
                while (j < body.length && body[j].isWhitespace()) j++
                if (key.isNotEmpty() && j < body.length) {
                    val (value, next) = readValue(body, j)
                    result[key] = value
                    i = maxOf(next, j)
                } else {
                    i = j
                }
            }
            return result
        }

        private fun readValue(s: String, start: Int): Pair<Value, Int> {
            var i = start
            while (i < s.length && s[i].isWhitespace()) i++
            if (i >= s.length) return Value.Name("") to i
            return when (s[i]) {
                '(' -> {
                    val sb = StringBuilder()
                    i++
                    while (i < s.length && s[i] != ')') {
                        if (s[i] == '\\' && i + 1 < s.length) i++
                        sb.append(s[i])
                        i++
                    }
                    Value.Str(sb.toString()) to (i + 1)
                }
                '[' -> {
                    val items = ArrayList<Value>()
                    i++
                    while (i < s.length && s[i] != ']') {
                        if (s[i].isWhitespace()) { i++; continue }
                        val (item, next) = readValue(s, i)
                        items.add(item)
                        if (next == i) break
                        i = next
                    }
                    Value.List(items) to (i + 1)
                }
                else -> {
                    var j = i
                    while (j < s.length && !s[j].isWhitespace() && s[j] != '/' && s[j] != ']' && s[j] != '[') j++
                    val token = s.substring(i, j)
                    val value = token.toDoubleOrNull()?.let { Value.Num(it) } ?: Value.Name(token)
                    value to j
                }
            }
        }

        private class ChoicesBuilder(val keyword: String) {
            var default: String? = null
            val choices = ArrayList<Choice>()
        }
    }
}
