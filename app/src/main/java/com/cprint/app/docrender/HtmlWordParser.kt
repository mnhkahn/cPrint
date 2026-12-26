package com.cprint.app.docrender

import java.nio.charset.Charset

/**
 * Fallback parser for HTML or Word 2003 XML files saved with a `.doc` extension
 * (very common for exports from Chinese OA, school, and government portals).
 */
internal object HtmlWordParser {

    private val CHARSET_REGEX = Regex("""charset\s*=\s*["']?([a-zA-Z0-9_-]+)""", RegexOption.IGNORE_CASE)
    private val STRIP_HEAD_STYLE_SCRIPT = Regex("""<(head|style|script|xml)\b[^>]*>[\s\S]*?</\1>""", RegexOption.IGNORE_CASE)
    private val HTML_COMMENT = Regex("""<!--[\s\S]*?-->""")
    private val TAG_TOKEN = Regex("""<(/?)([a-zA-Z0-9:_-]+)([^>]*)>""")
    private val COLSPAN_REGEX = Regex("""colspan\s*=\s*["']?(\d+)""", RegexOption.IGNORE_CASE)
    private val ALIGN_REGEX = Regex("""(?:align\s*=\s*["']?|text-align\s*:\s*)(center|right|left|justify)""", RegexOption.IGNORE_CASE)
    private val NUMERIC_ENTITY = Regex("""&#(\d+);""")
    private val HEX_ENTITY = Regex("""&#x([0-9a-fA-F]+);""")

    fun isHtmlOrWordXml(bytes: ByteArray): Boolean {
        val probeLen = minOf(bytes.size, 512)
        val probe = String(bytes, 0, probeLen, Charsets.ISO_8859_1).trimStart('\uFEFF', ' ', '\r', '\n', '\t').lowercase()
        return probe.startsWith("<html") ||
            probe.startsWith("<!doctype html") ||
            probe.startsWith("<body") ||
            probe.startsWith("mime-version:") ||
            probe.contains("<w:worddocument") ||
            (probe.startsWith("<?xml") && probe.contains("word"))
    }

    fun parse(bytes: ByteArray): WordDocument {
        val charset = detectCharset(bytes)
        var text = String(bytes, charset)

        // If Word 2003 XML (<w:wordDocument>), reuse DocxParser-style <w:t> extraction cleanly via XML
        if (text.contains("<w:wordDocument", ignoreCase = true)) {
            return parseWord2003Xml(bytes)
        }

        // Unwrap simple MHTML multipart if present (common Word "Single File Web Page" .doc)
        val htmlStart = text.indexOf("<html", ignoreCase = true).takeIf { it >= 0 }
            ?: text.indexOf("<body", ignoreCase = true).takeIf { it >= 0 }
            ?: 0
        if (htmlStart > 0) text = text.substring(htmlStart)

        text = HTML_COMMENT.replace(text, "")
        text = STRIP_HEAD_STYLE_SCRIPT.replace(text, "")

        val document = WordDocument()
        var bold = 0
        var italic = 0
        var underline = 0
        var headingSize: Float? = null
        var alignment = WordAlignment.LEFT

        var currentPara = WordParagraph()
        var activeTable: WordTable? = null
        var currentRow: MutableList<WordTableCell>? = null
        var currentCell: WordTableCell? = null

        fun flushPara() {
            if (currentPara.runs.isNotEmpty() || !currentPara.listPrefix.isNullOrEmpty()) {
                currentPara.alignment = alignment
                val cell = currentCell
                if (cell != null) {
                    cell.paragraphs.add(currentPara)
                } else {
                    document.blocks.add(currentPara)
                }
            }
            currentPara = WordParagraph(alignment = alignment)
        }

        fun appendPlain(raw: String) {
            val decoded = decodeEntities(raw).replace(Regex("[\\r\\n\\t ]+"), " ")
            if (decoded.isBlank() && currentPara.runs.isEmpty()) return
            val sz = headingSize ?: WordDocument.DEFAULT_FONT_SIZE_PT
            currentPara.runs.add(
                WordRun(
                    text = decoded,
                    bold = bold > 0 || headingSize != null,
                    italic = italic > 0,
                    underline = underline > 0,
                    sizePt = sz
                )
            )
            if (sz > currentPara.defaultSizePt) currentPara.defaultSizePt = sz
        }

        var cursor = 0
        for (match in TAG_TOKEN.findAll(text)) {
            if (match.range.first > cursor) {
                appendPlain(text.substring(cursor, match.range.first))
            }
            val isClosing = match.groupValues[1] == "/"
            val tag = match.groupValues[2].lowercase().substringAfter(':')
            val attrs = match.groupValues[3]

            when (tag) {
                "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    flushPara()
                    if (!isClosing) {
                        headingSize = when (tag) {
                            "h1" -> 18f
                            "h2" -> 15f
                            "h3" -> 13f
                            else -> 12f
                        }
                        alignment = extractAlignment(attrs) ?: WordAlignment.LEFT
                        currentPara.spacingBeforePt = 10f
                        currentPara.spacingAfterPt = 6f
                    } else {
                        headingSize = null
                        alignment = WordAlignment.LEFT
                    }
                }
                "p", "div" -> {
                    flushPara()
                    alignment = if (!isClosing) extractAlignment(attrs) ?: WordAlignment.LEFT else WordAlignment.LEFT
                }
                "li" -> {
                    flushPara()
                    if (!isClosing) {
                        currentPara.listPrefix = "• "
                        currentPara.leftIndentPt = 16f
                    }
                }
                "br" -> currentPara.runs.add(WordRun(text = "\n", sizePt = headingSize ?: WordDocument.DEFAULT_FONT_SIZE_PT))
                "b", "strong" -> bold = (bold + if (isClosing) -1 else 1).coerceAtLeast(0)
                "i", "em" -> italic = (italic + if (isClosing) -1 else 1).coerceAtLeast(0)
                "u" -> underline = (underline + if (isClosing) -1 else 1).coerceAtLeast(0)
                "table" -> {
                    flushPara()
                    if (!isClosing) {
                        val tbl = WordTable()
                        activeTable = tbl
                        document.blocks.add(tbl)
                    } else {
                        activeTable = null
                        currentRow = null
                        currentCell = null
                    }
                }
                "tr" -> {
                    flushPara()
                    if (!isClosing) {
                        val row = ArrayList<WordTableCell>()
                        currentRow = row
                        activeTable?.rows?.add(row)
                    } else {
                        currentRow = null
                        currentCell = null
                    }
                }
                "td", "th" -> {
                    flushPara()
                    if (!isClosing) {
                        val colSpan = COLSPAN_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                        val cell = WordTableCell(colSpan = colSpan)
                        currentCell = cell
                        currentRow?.add(cell)
                        if (tag == "th") bold++
                    } else {
                        if (tag == "th") bold = (bold - 1).coerceAtLeast(0)
                        currentCell = null
                    }
                }
            }
            cursor = match.range.last + 1
        }
        if (cursor < text.length) appendPlain(text.substring(cursor))
        flushPara()

        if (document.blocks.isEmpty()) {
            throw DocxToPdf.ConversionException("文档内容为空")
        }
        return document
    }

    private fun parseWord2003Xml(bytes: ByteArray): WordDocument =
        DocxParser.parse(mapOf("word/document.xml" to bytes))

    private fun detectCharset(bytes: ByteArray): Charset {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return Charsets.UTF_8
        }
        val header = String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1)
        val declared = CHARSET_REGEX.find(header)?.groupValues?.get(1)?.lowercase()
        if (declared != null) {
            val mapped = when {
                declared.contains("gb") -> "GB18030"
                declared.contains("utf-8") || declared == "utf8" -> "UTF-8"
                declared.contains("big5") -> "Big5"
                else -> declared
            }
            runCatching { return Charset.forName(mapped) }
        }
        return Charsets.UTF_8
    }

    private fun extractAlignment(attrs: String): WordAlignment? =
        when (ALIGN_REGEX.find(attrs)?.groupValues?.get(1)?.lowercase()) {
            "center" -> WordAlignment.CENTER
            "right" -> WordAlignment.RIGHT
            "justify" -> WordAlignment.JUSTIFY
            "left" -> WordAlignment.LEFT
            else -> null
        }

    private fun decodeEntities(s: String): String {
        var out = s
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
        out = NUMERIC_ENTITY.replace(out) { m ->
            m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
        }
        out = HEX_ENTITY.replace(out) { m ->
            m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
        }
        return out
    }
}
