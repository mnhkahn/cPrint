package com.cprint.app.docrender

import android.graphics.Color
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream

/**
 * Pure-Kotlin OpenDocument Text (.odt) parser.
 * Parses content.xml (and embedded Pictures) into [WordDocument].
 */
internal object OdtParser {

    private data class OdtStyle(
        var bold: Boolean? = null,
        var italic: Boolean? = null,
        var underline: Boolean? = null,
        var sizePt: Float? = null,
        var color: Int? = null,
        var alignment: WordAlignment? = null,
        var pageBreakBefore: Boolean = false
    )

    fun parse(parts: Map<String, ByteArray>): WordDocument {
        val contentXml = parts["content.xml"]
            ?: throw DocxToPdf.ConversionException("不是有效的 ODT 文档（缺少 content.xml）")
        val styles = HashMap<String, OdtStyle>()
        parts["styles.xml"]?.let { parseStylesInto(it, styles) }
        parseStylesInto(contentXml, styles)

        val document = WordDocument()
        val parser = newParser(contentXml)

        val paragraphStack = ArrayList<WordParagraph>()
        val styleStack = ArrayList<OdtStyle>()
        val tableStack = ArrayList<WordTable>()
        val rowStack = ArrayList<MutableList<WordTableCell>>()
        val cellStack = ArrayList<WordTableCell>()
        var inTextBody = false
        var listDepth = 0
        var pendingListBullet = false

        fun activeStyle(): OdtStyle {
            var bold = false
            var italic = false
            var underline = false
            var sizePt = WordDocument.DEFAULT_FONT_SIZE_PT
            var color = Color.BLACK
            for (s in styleStack) {
                s.bold?.let { bold = it }
                s.italic?.let { italic = it }
                s.underline?.let { underline = it }
                s.sizePt?.let { sizePt = it }
                s.color?.let { color = it }
            }
            return OdtStyle(bold, italic, underline, sizePt, color)
        }

        fun appendText(text: String) {
            val p = paragraphStack.lastOrNull() ?: return
            if (text.isEmpty()) return
            val s = activeStyle()
            p.runs.add(
                WordRun(
                    text = text,
                    bold = s.bold == true,
                    italic = s.italic == true,
                    underline = s.underline == true,
                    sizePt = s.sizePt ?: WordDocument.DEFAULT_FONT_SIZE_PT,
                    color = s.color ?: Color.BLACK
                )
            )
            val sz = s.sizePt ?: WordDocument.DEFAULT_FONT_SIZE_PT
            if (sz > p.defaultSizePt) p.defaultSizePt = sz
        }

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = local(parser.name)
                    when (tag) {
                        "text" -> inTextBody = true
                        "list" -> if (inTextBody) listDepth++
                        "list-item" -> if (inTextBody) pendingListBullet = true
                        "h", "p" -> if (inTextBody) {
                            val styleName = attrAnyNs(parser, "style-name")
                            val named = styleName?.let { styles[it] } ?: OdtStyle()
                            val headingLevel = if (tag == "h") attrAnyNs(parser, "outline-level")?.toIntOrNull() ?: 1 else null
                            val effective = if (headingLevel != null) {
                                val hSize = when (headingLevel) {
                                    1 -> 18f
                                    2 -> 15f
                                    3 -> 13f
                                    else -> 12f
                                }
                                named.copy(
                                    bold = named.bold ?: true,
                                    sizePt = named.sizePt ?: hSize
                                )
                            } else {
                                named
                            }
                            styleStack.add(effective)
                            val p = WordParagraph(
                                alignment = effective.alignment ?: WordAlignment.LEFT,
                                spacingBeforePt = if (headingLevel != null) 10f else 0f,
                                spacingAfterPt = if (headingLevel != null) 6f else 4f,
                                pageBreakBefore = effective.pageBreakBefore,
                                defaultSizePt = effective.sizePt ?: WordDocument.DEFAULT_FONT_SIZE_PT
                            )
                            if (pendingListBullet && listDepth > 0) {
                                p.listPrefix = when ((listDepth - 1) % 3) {
                                    0 -> "• "
                                    1 -> "◦ "
                                    else -> "▪ "
                                }
                                p.leftIndentPt = listDepth * 16f
                                pendingListBullet = false
                            }
                            paragraphStack.add(p)
                            when {
                                cellStack.isNotEmpty() -> cellStack.last().paragraphs.add(p)
                                else -> document.blocks.add(p)
                            }
                        }
                        "span" -> if (paragraphStack.isNotEmpty()) {
                            val styleName = attrAnyNs(parser, "style-name")
                            styleStack.add(styleName?.let { styles[it] } ?: OdtStyle())
                        }
                        "s" -> if (paragraphStack.isNotEmpty()) {
                            val count = attrAnyNs(parser, "c")?.toIntOrNull()?.coerceIn(1, 32) ?: 1
                            appendText(" ".repeat(count))
                        }
                        "tab" -> if (paragraphStack.isNotEmpty()) appendText("    ")
                        "line-break" -> if (paragraphStack.isNotEmpty()) appendText("\n")
                        "image" -> if (paragraphStack.isNotEmpty()) {
                            val href = attrAnyNs(parser, "href")?.trimStart('/')
                            val bytes = href?.let { parts[it] }
                            if (bytes != null) {
                                paragraphStack.last().runs.add(WordRun(imageBytes = bytes))
                            }
                        }
                        "table" -> if (inTextBody) {
                            val table = WordTable()
                            tableStack.add(table)
                            if (cellStack.isEmpty()) document.blocks.add(table)
                        }
                        "table-row" -> if (tableStack.isNotEmpty()) {
                            val row = ArrayList<WordTableCell>()
                            rowStack.add(row)
                            tableStack.last().rows.add(row)
                        }
                        "table-cell" -> if (rowStack.isNotEmpty()) {
                            val colSpan = attrAnyNs(parser, "number-columns-spanned")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                            val rowSpan = attrAnyNs(parser, "number-rows-spanned")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                            val cell = WordTableCell(colSpan = colSpan, rowSpan = rowSpan)
                            cellStack.add(cell)
                            rowStack.last().add(cell)
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (paragraphStack.isNotEmpty()) {
                        val text = parser.text
                        if (!text.isNullOrEmpty()) appendText(text)
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (local(parser.name)) {
                        "text" -> inTextBody = false
                        "list" -> if (listDepth > 0) listDepth--
                        "list-item" -> pendingListBullet = false
                        "h", "p" -> {
                            paragraphStack.removeLastOrNull()
                            styleStack.removeLastOrNull()
                        }
                        "span" -> if (styleStack.isNotEmpty()) styleStack.removeLast()
                        "table" -> {
                            val finished = tableStack.removeLastOrNull()
                            if (finished != null && cellStack.isNotEmpty()) {
                                for (row in finished.rows) {
                                    for (cell in row) cellStack.last().paragraphs.addAll(cell.paragraphs)
                                }
                            }
                        }
                        "table-row" -> rowStack.removeLastOrNull()
                        "table-cell" -> cellStack.removeLastOrNull()
                    }
                }
            }
            parser.next()
        }

        if (document.blocks.isEmpty()) {
            throw DocxToPdf.ConversionException("ODT 文档内容为空")
        }
        return document
    }

    private fun parseStylesInto(xml: ByteArray, out: MutableMap<String, OdtStyle>) {
        val parser = newParser(xml)
        var currentName: String? = null
        var currentStyle: OdtStyle? = null
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (local(parser.name)) {
                        "style" -> {
                            currentName = attrAnyNs(parser, "name")
                            currentStyle = OdtStyle()
                        }
                        "text-properties" -> currentStyle?.let { st ->
                            attrAnyNs(parser, "font-weight")?.let {
                                st.bold = it == "bold" || (it.toIntOrNull() ?: 400) >= 600
                            }
                            attrAnyNs(parser, "font-style")?.let {
                                st.italic = it == "italic" || it == "oblique"
                            }
                            attrAnyNs(parser, "text-underline-style")?.let {
                                st.underline = it != "none"
                            }
                            attrAnyNs(parser, "font-size")?.let { parsePt(it)?.let { pt -> st.sizePt = pt } }
                            attrAnyNs(parser, "color")?.let { parseColor(it)?.let { c -> st.color = c } }
                        }
                        "paragraph-properties" -> currentStyle?.let { st ->
                            when (attrAnyNs(parser, "text-align")) {
                                "center" -> st.alignment = WordAlignment.CENTER
                                "end", "right" -> st.alignment = WordAlignment.RIGHT
                                "justify" -> st.alignment = WordAlignment.JUSTIFY
                                "start", "left" -> st.alignment = WordAlignment.LEFT
                            }
                            if (attrAnyNs(parser, "break-before") == "page") {
                                st.pageBreakBefore = true
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (local(parser.name) == "style") {
                        val name = currentName
                        val style = currentStyle
                        if (name != null && style != null) out[name] = style
                        currentName = null
                        currentStyle = null
                    }
                }
            }
            parser.next()
        }
    }

    private fun parsePt(value: String): Float? {
        val trimmed = value.trim().lowercase()
        return when {
            trimmed.endsWith("pt") -> trimmed.removeSuffix("pt").toFloatOrNull()
            trimmed.endsWith("px") -> trimmed.removeSuffix("px").toFloatOrNull()?.times(0.75f)
            trimmed.endsWith("cm") -> trimmed.removeSuffix("cm").toFloatOrNull()?.times(28.35f)
            else -> null
        }?.coerceIn(6f, 72f)
    }

    private fun parseColor(value: String): Int? {
        val hex = value.trim().removePrefix("#")
        if (hex.length != 6) return null
        return runCatching {
            Color.rgb(
                hex.substring(0, 2).toInt(16),
                hex.substring(2, 4).toInt(16),
                hex.substring(4, 6).toInt(16)
            )
        }.getOrNull()
    }

    private fun newParser(xml: ByteArray): XmlPullParser =
        XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser().apply {
            setInput(ByteArrayInputStream(xml), null)
        }

    private fun local(name: String?): String = name.orEmpty().substringAfter(':')

    private fun attrAnyNs(parser: XmlPullParser, localName: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (local(parser.getAttributeName(i)) == localName) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }
}
