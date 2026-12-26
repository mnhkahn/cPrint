package com.cprint.app.docrender

import android.graphics.Color
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream

/**
 * Full-featured zero-dependency OOXML (.docx / .docm / .dotx) parser.
 *
 * Parses:
 * - word/_rels/document.xml.rels (embedded images)
 * - word/styles.xml (docDefaults, style inheritance, headings, default typography)
 * - word/numbering.xml (bullets and numbered lists with nesting)
 * - word/document.xml (paragraphs, runs, colors, highlight, alignment, indents,
 *   spacing, page breaks, inline/anchored images with wp:extent dimensions,
 *   tables with gridSpan/vMerge/shading/borders, and page size/margins)
 */
internal object DocxParser {

    private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val TWIPS = 20f
    private const val EMU_PER_PT = 12700f

    private data class StyleDef(
        val id: String,
        val basedOn: String? = null,
        val bold: Boolean? = null,
        val italic: Boolean? = null,
        val underline: Boolean? = null,
        val sizePt: Float? = null,
        val color: Int? = null,
        val alignment: WordAlignment? = null,
        val spacingBeforePt: Float? = null,
        val spacingAfterPt: Float? = null,
        val lineSpacingMultiplier: Float? = null,
        val leftIndentPt: Float? = null,
        val firstLineIndentPt: Float? = null
    )

    private data class LevelDef(
        val numFmt: String,
        val lvlText: String,
        val leftIndentPt: Float
    )

    fun parse(parts: Map<String, ByteArray>): WordDocument {
        val documentXml = parts["word/document.xml"]
            ?: throw DocxToPdf.ConversionException("不是有效的 Word 文档（缺少 document.xml）")
        val rels = parts["word/_rels/document.xml.rels"]?.let(::parseRels).orEmpty()
        val (docDefault, rawStyles) = parts["word/styles.xml"]?.let(::parseStyles)
            ?: (StyleDef("default") to emptyMap())
        val resolvedStyles = resolveStyles(docDefault, rawStyles)
        val numbering = parts["word/numbering.xml"]?.let(::parseNumbering) ?: NumberingInfo(emptyMap(), emptyMap())

        return parseDocumentXml(documentXml, parts, rels, docDefault, resolvedStyles, numbering)
    }

    // ---------- relationships ----------

    private fun parseRels(xml: ByteArray): Map<String, String> {
        val rels = HashMap<String, String>()
        val parser = newParser(xml)
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && local(parser.name) == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                val target = parser.getAttributeValue(null, "Target")
                val targetMode = parser.getAttributeValue(null, "TargetMode")
                if (!id.isNullOrEmpty() && !target.isNullOrEmpty() && !targetMode.equals("External", true)) {
                    rels[id] = normalizeWordPath(target)
                }
            }
            parser.next()
        }
        return rels
    }

    private fun normalizeWordPath(target: String): String {
        val cleaned = target.replace('\\', '/')
        return when {
            cleaned.startsWith("/") -> cleaned.trimStart('/')
            cleaned.startsWith("../") -> cleaned.removePrefix("../")
            cleaned.startsWith("word/") -> cleaned
            else -> "word/$cleaned"
        }
    }

    // ---------- styles ----------

    private fun parseStyles(xml: ByteArray): Pair<StyleDef, Map<String, StyleDef>> {
        var docDefault = StyleDef("default")
        val styles = HashMap<String, StyleDef>()
        val parser = newParser(xml)

        var inDocDefaults = false
        var currentId: String? = null
        var basedOn: String? = null
        var bold: Boolean? = null
        var italic: Boolean? = null
        var underline: Boolean? = null
        var sizePt: Float? = null
        var color: Int? = null
        var alignment: WordAlignment? = null
        var spacingBeforePt: Float? = null
        var spacingAfterPt: Float? = null
        var lineSpacing: Float? = null
        var leftIndentPt: Float? = null
        var firstLineIndentPt: Float? = null
        var inRPr = false
        var inPPr = false

        fun resetCurrent() {
            currentId = null
            basedOn = null
            bold = null
            italic = null
            underline = null
            sizePt = null
            color = null
            alignment = null
            spacingBeforePt = null
            spacingAfterPt = null
            lineSpacing = null
            leftIndentPt = null
            firstLineIndentPt = null
        }

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (local(parser.name)) {
                        "docDefaults" -> {
                            inDocDefaults = true
                            resetCurrent()
                        }
                        "style" -> {
                            resetCurrent()
                            currentId = attr(parser, "styleId")
                        }
                        "basedOn" -> basedOn = attr(parser, "val")
                        "rPr" -> inRPr = true
                        "pPr" -> inPPr = true
                        "b" -> if (inRPr) bold = parseToggle(attr(parser, "val"))
                        "i" -> if (inRPr) italic = parseToggle(attr(parser, "val"))
                        "u" -> if (inRPr) underline = attr(parser, "val") != "none"
                        "sz" -> if (inRPr) {
                            attr(parser, "val")?.toFloatOrNull()?.let { if (it > 0f) sizePt = it / 2f }
                        }
                        "color" -> if (inRPr) parseHexColor(attr(parser, "val"))?.let { color = it }
                        "jc" -> if (inPPr) alignment = parseAlignment(attr(parser, "val"))
                        "spacing" -> if (inPPr) {
                            attr(parser, "before")?.toFloatOrNull()?.let { spacingBeforePt = it / TWIPS }
                            attr(parser, "after")?.toFloatOrNull()?.let { spacingAfterPt = it / TWIPS }
                            val lineVal = attr(parser, "line")?.toFloatOrNull()
                            val lineRule = attr(parser, "lineRule")
                            if (lineVal != null && (lineRule == null || lineRule == "auto")) {
                                lineSpacing = (lineVal / 240f).coerceIn(1.0f, 2.5f)
                            }
                        }
                        "ind" -> if (inPPr) {
                            attr(parser, "left")?.toFloatOrNull()?.let { leftIndentPt = it / TWIPS }
                            attr(parser, "firstLine")?.toFloatOrNull()?.let { firstLineIndentPt = it / TWIPS }
                            attr(parser, "hanging")?.toFloatOrNull()?.let { firstLineIndentPt = -(it / TWIPS) }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (local(parser.name)) {
                        "rPr" -> inRPr = false
                        "pPr" -> inPPr = false
                        "docDefaults" -> {
                            docDefault = StyleDef(
                                id = "default",
                                bold = bold,
                                italic = italic,
                                underline = underline,
                                sizePt = sizePt,
                                color = color,
                                alignment = alignment,
                                spacingBeforePt = spacingBeforePt,
                                spacingAfterPt = spacingAfterPt,
                                lineSpacingMultiplier = lineSpacing,
                                leftIndentPt = leftIndentPt,
                                firstLineIndentPt = firstLineIndentPt
                            )
                            inDocDefaults = false
                        }
                        "style" -> {
                            val id = currentId
                            if (!inDocDefaults && !id.isNullOrEmpty()) {
                                styles[id] = StyleDef(
                                    id = id,
                                    basedOn = basedOn,
                                    bold = bold,
                                    italic = italic,
                                    underline = underline,
                                    sizePt = sizePt,
                                    color = color,
                                    alignment = alignment,
                                    spacingBeforePt = spacingBeforePt,
                                    spacingAfterPt = spacingAfterPt,
                                    lineSpacingMultiplier = lineSpacing,
                                    leftIndentPt = leftIndentPt,
                                    firstLineIndentPt = firstLineIndentPt
                                )
                            }
                            resetCurrent()
                        }
                    }
                }
            }
            parser.next()
        }
        return docDefault to styles
    }

    private fun resolveStyles(docDefault: StyleDef, raw: Map<String, StyleDef>): Map<String, StyleDef> {
        val cache = HashMap<String, StyleDef>()
        fun resolve(id: String, visited: MutableSet<String>): StyleDef {
            cache[id]?.let { return it }
            val self = raw[id] ?: return docDefault
            if (!visited.add(id)) return self
            val parent = self.basedOn?.let { resolve(it, visited) } ?: docDefault
            val merged = StyleDef(
                id = id,
                bold = self.bold ?: parent.bold,
                italic = self.italic ?: parent.italic,
                underline = self.underline ?: parent.underline,
                sizePt = self.sizePt ?: parent.sizePt,
                color = self.color ?: parent.color,
                alignment = self.alignment ?: parent.alignment,
                spacingBeforePt = self.spacingBeforePt ?: parent.spacingBeforePt,
                spacingAfterPt = self.spacingAfterPt ?: parent.spacingAfterPt,
                lineSpacingMultiplier = self.lineSpacingMultiplier ?: parent.lineSpacingMultiplier,
                leftIndentPt = self.leftIndentPt ?: parent.leftIndentPt,
                firstLineIndentPt = self.firstLineIndentPt ?: parent.firstLineIndentPt
            )
            cache[id] = merged
            return merged
        }
        for (id in raw.keys) resolve(id, HashSet())
        return cache
    }

    // ---------- numbering ----------

    private data class NumberingInfo(
        val numToAbstract: Map<String, String>,
        val abstractLevels: Map<String, Map<Int, LevelDef>>
    )

    private fun parseNumbering(xml: ByteArray): NumberingInfo {
        val numToAbstract = HashMap<String, String>()
        val abstractLevels = HashMap<String, MutableMap<Int, LevelDef>>()
        val parser = newParser(xml)

        var currentAbstractId: String? = null
        var currentNumId: String? = null
        var currentIlvl = -1
        var numFmt = "bullet"
        var lvlText = "•"
        var leftIndent = 18f

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (local(parser.name)) {
                        "abstractNum" -> currentAbstractId = attr(parser, "abstractNumId")
                        "lvl" -> {
                            currentIlvl = attr(parser, "ilvl")?.toIntOrNull() ?: 0
                            numFmt = "bullet"
                            lvlText = "•"
                            leftIndent = (currentIlvl + 1) * 18f
                        }
                        "numFmt" -> if (currentIlvl >= 0) numFmt = attr(parser, "val") ?: "bullet"
                        "lvlText" -> if (currentIlvl >= 0) lvlText = attr(parser, "val") ?: "•"
                        "ind" -> if (currentIlvl >= 0) {
                            attr(parser, "left")?.toFloatOrNull()?.let { leftIndent = (it / TWIPS).coerceAtLeast(12f) }
                        }
                        "num" -> currentNumId = attr(parser, "numId")
                        "abstractNumId" -> {
                            val absId = attr(parser, "val")
                            val numId = currentNumId
                            if (numId != null && absId != null) {
                                numToAbstract[numId] = absId
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (local(parser.name)) {
                        "lvl" -> {
                            val absId = currentAbstractId
                            if (absId != null && currentIlvl >= 0) {
                                abstractLevels.getOrPut(absId) { HashMap() }[currentIlvl] =
                                    LevelDef(numFmt, lvlText, leftIndent)
                            }
                            currentIlvl = -1
                        }
                        "abstractNum" -> currentAbstractId = null
                        "num" -> currentNumId = null
                    }
                }
            }
            parser.next()
        }
        return NumberingInfo(numToAbstract, abstractLevels)
    }

    // ---------- document.xml ----------

    private fun parseDocumentXml(
        xml: ByteArray,
        parts: Map<String, ByteArray>,
        rels: Map<String, String>,
        docDefault: StyleDef,
        styles: Map<String, StyleDef>,
        numbering: NumberingInfo
    ): WordDocument {
        val document = WordDocument()
        val baseSize = docDefault.sizePt ?: WordDocument.DEFAULT_FONT_SIZE_PT
        val paragraphStack = ArrayList<WordParagraph>()
        val paragraphStyleStack = ArrayList<StyleDef>()
        val runStack = ArrayList<WordRun>()
        val tableStack = ArrayList<WordTable>()
        val rowStack = ArrayList<MutableList<WordTableCell>>()
        val cellStack = ArrayList<WordTableCell>()

        // Numbering counters per (numId, ilvl)
        val listCounters = HashMap<Pair<String, Int>, Int>()

        var inBody = false
        var skipDepth = 0
        var inPPr = false
        var inRPr = false
        var inNumPr = false
        var inPBdr = false
        var inTblPr = false
        var inTblBorders = false
        var inTcPr = false
        var pendingNumId: String? = null
        var pendingIlvl = 0
        var pendingImageWidthPt: Float? = null
        var pendingImageHeightPt: Float? = null
        var tblBorderNoneCount = 0
        var tblBorderTotalCount = 0

        val parser = newParser(xml)
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = local(parser.name)
                    if (skipDepth > 0) {
                        skipDepth++
                        parser.next()
                        continue
                    }
                    if (tag == "del" || tag == "instrText" || tag == "Fallback" || tag == "fldData") {
                        skipDepth = 1
                        parser.next()
                        continue
                    }

                    when (tag) {
                        "body" -> inBody = true
                        "p" -> {
                            val p = WordParagraph(
                                spacingBeforePt = docDefault.spacingBeforePt ?: 0f,
                                spacingAfterPt = docDefault.spacingAfterPt ?: 4f,
                                lineSpacingMultiplier = docDefault.lineSpacingMultiplier ?: 1.25f,
                                defaultSizePt = baseSize
                            )
                            paragraphStack.add(p)
                            paragraphStyleStack.add(docDefault)
                            when {
                                cellStack.isNotEmpty() -> cellStack.last().paragraphs.add(p)
                                inBody -> document.blocks.add(p)
                            }
                        }
                        "pPr" -> if (paragraphStack.isNotEmpty()) {
                            inPPr = true
                            pendingNumId = null
                            pendingIlvl = 0
                        }
                        "pStyle" -> if (inPPr && paragraphStack.isNotEmpty()) {
                            val styleId = attr(parser, "val")
                            if (styleId != null) {
                                val resolved = styles[styleId] ?: fallbackHeadingStyle(styleId, docDefault)
                                paragraphStyleStack[paragraphStyleStack.lastIndex] = resolved
                                applyParagraphStyle(paragraphStack.last(), resolved)
                            }
                        }
                        "numPr" -> if (inPPr) inNumPr = true
                        "ilvl" -> if (inNumPr) pendingIlvl = attr(parser, "val")?.toIntOrNull() ?: 0
                        "numId" -> if (inNumPr) pendingNumId = attr(parser, "val")
                        "pageBreakBefore" -> if (inPPr && parseToggle(attr(parser, "val"))) {
                            paragraphStack.lastOrNull()?.pageBreakBefore = true
                        }
                        "pBdr" -> if (inPPr) inPBdr = true
                        "bottom" -> {
                            if (inPBdr) {
                                val borderVal = attr(parser, "val")
                                if (borderVal != null && borderVal != "none" && borderVal != "nil") {
                                    paragraphStack.lastOrNull()?.bottomBorderColor =
                                        parseHexColor(attr(parser, "color")) ?: Color.GRAY
                                }
                            } else if (inTblBorders) {
                                tblBorderTotalCount++
                                val borderVal = attr(parser, "val")
                                if (borderVal == "none" || borderVal == "nil") tblBorderNoneCount++
                            }
                        }
                        "top", "left", "right", "insideH", "insideV" -> if (inTblBorders) {
                            tblBorderTotalCount++
                            val borderVal = attr(parser, "val")
                            if (borderVal == "none" || borderVal == "nil") tblBorderNoneCount++
                        }
                        "jc" -> if (inPPr) {
                            paragraphStack.lastOrNull()?.alignment = parseAlignment(attr(parser, "val"))
                        }
                        "spacing" -> if (inPPr) {
                            paragraphStack.lastOrNull()?.let { p ->
                                attr(parser, "before")?.toFloatOrNull()?.let { p.spacingBeforePt = it / TWIPS }
                                attr(parser, "after")?.toFloatOrNull()?.let { p.spacingAfterPt = it / TWIPS }
                                val lineVal = attr(parser, "line")?.toFloatOrNull()
                                val lineRule = attr(parser, "lineRule")
                                if (lineVal != null && (lineRule == null || lineRule == "auto")) {
                                    p.lineSpacingMultiplier = (lineVal / 240f).coerceIn(1.0f, 2.5f)
                                }
                            }
                        }
                        "ind" -> if (inPPr) {
                            paragraphStack.lastOrNull()?.let { p ->
                                attr(parser, "left")?.toFloatOrNull()?.let { p.leftIndentPt = (it / TWIPS).coerceAtLeast(0f) }
                                attr(parser, "firstLine")?.toFloatOrNull()?.let { p.firstLineIndentPt = it / TWIPS }
                                attr(parser, "hanging")?.toFloatOrNull()?.let { p.firstLineIndentPt = -(it / TWIPS) }
                            }
                        }
                        "shd" -> {
                            val fill = parseHexColor(attr(parser, "fill"))
                            if (fill != null) {
                                when {
                                    inTcPr && cellStack.isNotEmpty() -> cellStack.last().shadingColor = fill
                                    inPPr && paragraphStack.isNotEmpty() -> paragraphStack.last().shadingColor = fill
                                }
                            }
                        }
                        "r" -> if (paragraphStack.isNotEmpty()) {
                            val pStyle = paragraphStyleStack.lastOrNull() ?: docDefault
                            val run = WordRun(
                                bold = pStyle.bold == true,
                                italic = pStyle.italic == true,
                                underline = pStyle.underline == true,
                                sizePt = pStyle.sizePt ?: baseSize,
                                color = pStyle.color ?: Color.BLACK
                            )
                            paragraphStack.last().runs.add(run)
                            runStack.add(run)
                        }
                        "rPr" -> if (runStack.isNotEmpty()) inRPr = true
                        "b" -> if (inRPr) runStack.lastOrNull()?.bold = parseToggle(attr(parser, "val"))
                        "i" -> if (inRPr) runStack.lastOrNull()?.italic = parseToggle(attr(parser, "val"))
                        "u" -> if (inRPr) runStack.lastOrNull()?.underline = attr(parser, "val") != "none"
                        "strike", "dstrike" -> if (inRPr) runStack.lastOrNull()?.strikethrough = parseToggle(attr(parser, "val"))
                        "sz", "szCs" -> if (inRPr) {
                            val size = (attr(parser, "val")?.toFloatOrNull() ?: 0f) / 2f
                            if (size > 0f && (tag == "sz" || runStack.lastOrNull()?.sizePt == baseSize)) {
                                runStack.lastOrNull()?.sizePt = size
                                paragraphStack.lastOrNull()?.let { p ->
                                    if (size > p.defaultSizePt) p.defaultSizePt = size
                                }
                            }
                        }
                        "color" -> if (inRPr) {
                            parseHexColor(attr(parser, "val"))?.let { runStack.lastOrNull()?.color = it }
                        }
                        "highlight" -> if (inRPr) {
                            parseHighlightColor(attr(parser, "val"))?.let { runStack.lastOrNull()?.highlightColor = it }
                        }
                        "vertAlign" -> if (inRPr) {
                            when (attr(parser, "val")) {
                                "superscript" -> runStack.lastOrNull()?.superscript = true
                                "subscript" -> runStack.lastOrNull()?.subscript = true
                            }
                        }
                        "t" -> {
                            val text = parser.nextText()
                            if (text.isNotEmpty()) {
                                runStack.lastOrNull()?.let { it.text += text }
                            }
                        }
                        "tab" -> runStack.lastOrNull()?.let { it.text += "    " }
                        "br" -> {
                            if (attr(parser, "type") == "page") {
                                if (cellStack.isEmpty() && inBody) {
                                    document.blocks.add(WordPageBreak)
                                }
                            } else {
                                runStack.lastOrNull()?.let { it.text += "\n" }
                            }
                        }
                        "cr" -> runStack.lastOrNull()?.let { it.text += "\n" }
                        "extent" -> {
                            val cx = parser.getAttributeValue(null, "cx")?.toFloatOrNull()
                            val cy = parser.getAttributeValue(null, "cy")?.toFloatOrNull()
                            if (cx != null && cx > 0f) pendingImageWidthPt = cx / EMU_PER_PT
                            if (cy != null && cy > 0f) pendingImageHeightPt = cy / EMU_PER_PT
                        }
                        "blip" -> {
                            val embed = parser.getAttributeValue(R, "embed")
                                ?: parser.getAttributeValue(null, "r:embed")
                            attachImage(embed, rels, parts, runStack.lastOrNull(), pendingImageWidthPt, pendingImageHeightPt)
                            pendingImageWidthPt = null
                            pendingImageHeightPt = null
                        }
                        "imagedata" -> {
                            val relId = parser.getAttributeValue(R, "id")
                                ?: parser.getAttributeValue(null, "r:id")
                            attachImage(relId, rels, parts, runStack.lastOrNull(), pendingImageWidthPt, pendingImageHeightPt)
                            pendingImageWidthPt = null
                            pendingImageHeightPt = null
                        }
                        "tbl" -> {
                            val table = WordTable()
                            tableStack.add(table)
                            if (cellStack.isEmpty() && inBody) {
                                document.blocks.add(table)
                            }
                        }
                        "tblPr" -> if (tableStack.isNotEmpty()) inTblPr = true
                        "tblBorders" -> if (inTblPr) {
                            inTblBorders = true
                            tblBorderNoneCount = 0
                            tblBorderTotalCount = 0
                        }
                        "gridCol" -> {
                            attr(parser, "w")?.toFloatOrNull()?.let {
                                tableStack.lastOrNull()?.gridPt?.add(it / TWIPS)
                            }
                        }
                        "tr" -> {
                            val row = ArrayList<WordTableCell>()
                            rowStack.add(row)
                            tableStack.lastOrNull()?.rows?.add(row)
                        }
                        "tc" -> {
                            val cell = WordTableCell()
                            val columns = tableStack.lastOrNull()?.gridPt
                            cell.widthPt = columns?.getOrNull(rowStack.lastOrNull()?.size ?: 0) ?: 0f
                            cellStack.add(cell)
                            rowStack.lastOrNull()?.add(cell)
                        }
                        "tcPr" -> if (cellStack.isNotEmpty()) inTcPr = true
                        "tcW" -> if (inTcPr && cellStack.isNotEmpty()) {
                            val type = attr(parser, "type")
                            val w = attr(parser, "w")?.toFloatOrNull()
                            if (w != null && w > 0f && (type == null || type == "dxa")) {
                                cellStack.last().widthPt = w / TWIPS
                            }
                        }
                        "gridSpan" -> if (inTcPr && cellStack.isNotEmpty()) {
                            attr(parser, "val")?.toIntOrNull()?.let {
                                if (it > 1) cellStack.last().colSpan = it
                            }
                        }
                        "vMerge" -> if (inTcPr && cellStack.isNotEmpty()) {
                            val v = attr(parser, "val")
                            if (v == null || v == "continue") {
                                cellStack.last().isVerticalMergeContinue = true
                            }
                        }
                        "pgSz" -> {
                            val w = attr(parser, "w")?.toFloatOrNull()?.div(TWIPS)
                            val h = attr(parser, "h")?.toFloatOrNull()?.div(TWIPS)
                            if (w != null && w > 100f) document.pageWidthPt = w
                            if (h != null && h > 100f) document.pageHeightPt = h
                        }
                        "pgMar" -> {
                            fun margin(name: String, fallback: Float) =
                                (attr(parser, name)?.toFloatOrNull()?.div(TWIPS) ?: fallback).coerceIn(18f, 144f)
                            document.marginTopPt = margin("top", document.marginTopPt)
                            document.marginBottomPt = margin("bottom", document.marginBottomPt)
                            document.marginLeftPt = margin("left", document.marginLeftPt)
                            document.marginRightPt = margin("right", document.marginRightPt)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = local(parser.name)
                    if (skipDepth > 0) {
                        skipDepth--
                        parser.next()
                        continue
                    }
                    when (tag) {
                        "body" -> inBody = false
                        "numPr" -> inNumPr = false
                        "pBdr" -> inPBdr = false
                        "pPr" -> {
                            val numId = pendingNumId
                            if (numId != null && numId != "0" && paragraphStack.isNotEmpty()) {
                                applyListPrefix(paragraphStack.last(), numId, pendingIlvl, numbering, listCounters)
                            }
                            inPPr = false
                        }
                        "rPr" -> inRPr = false
                        "p" -> {
                            if (paragraphStack.isNotEmpty()) paragraphStack.removeLast()
                            if (paragraphStyleStack.isNotEmpty()) paragraphStyleStack.removeLast()
                        }
                        "r" -> runStack.removeLastOrNull()
                        "tblBorders" -> {
                            if (tblBorderTotalCount > 0 && tblBorderNoneCount == tblBorderTotalCount) {
                                tableStack.lastOrNull()?.hasBorders = false
                            }
                            inTblBorders = false
                        }
                        "tblPr" -> inTblPr = false
                        "tcPr" -> inTcPr = false
                        "tbl" -> {
                            val finished = tableStack.removeLastOrNull()
                            if (finished != null) {
                                resolveVerticalMerges(finished)
                                // Flatten nested table text into parent cell so content isn't dropped.
                                if (cellStack.isNotEmpty()) {
                                    for (row in finished.rows) {
                                        for (cell in row) {
                                            cellStack.last().paragraphs.addAll(cell.paragraphs)
                                        }
                                    }
                                }
                            }
                        }
                        "tr" -> rowStack.removeLastOrNull()
                        "tc" -> cellStack.removeLastOrNull()
                        "drawing" -> {
                            pendingImageWidthPt = null
                            pendingImageHeightPt = null
                        }
                    }
                }
            }
            parser.next()
        }
        return document
    }

    private fun attachImage(
        relId: String?,
        rels: Map<String, String>,
        parts: Map<String, ByteArray>,
        run: WordRun?,
        widthPt: Float?,
        heightPt: Float?
    ) {
        if (relId == null || run == null) return
        val path = rels[relId] ?: return
        val bytes = parts[path] ?: parts[path.lowercase()] ?: return
        run.imageBytes = bytes
        run.imageWidthPt = widthPt
        run.imageHeightPt = heightPt
    }

    private fun applyParagraphStyle(p: WordParagraph, style: StyleDef) {
        style.alignment?.let { p.alignment = it }
        style.spacingBeforePt?.let { p.spacingBeforePt = it }
        style.spacingAfterPt?.let { p.spacingAfterPt = it }
        style.lineSpacingMultiplier?.let { p.lineSpacingMultiplier = it }
        style.leftIndentPt?.let { p.leftIndentPt = it.coerceAtLeast(0f) }
        style.firstLineIndentPt?.let { p.firstLineIndentPt = it }
        style.sizePt?.let { p.defaultSizePt = it }
    }

    private fun fallbackHeadingStyle(styleId: String, base: StyleDef): StyleDef {
        val lower = styleId.lowercase()
        val headingSize = when {
            lower == "title" -> 22f
            lower == "subtitle" -> 15f
            lower.startsWith("heading1") || lower == "1" -> 18f
            lower.startsWith("heading2") || lower == "2" -> 15f
            lower.startsWith("heading3") || lower == "3" -> 13f
            lower.startsWith("heading") -> 12f
            else -> null
        } ?: return base
        return base.copy(
            id = styleId,
            bold = true,
            sizePt = headingSize,
            spacingBeforePt = 10f,
            spacingAfterPt = 6f
        )
    }

    private fun applyListPrefix(
        paragraph: WordParagraph,
        numId: String,
        ilvl: Int,
        numbering: NumberingInfo,
        counters: MutableMap<Pair<String, Int>, Int>
    ) {
        val absId = numbering.numToAbstract[numId]
        val level = absId?.let { numbering.abstractLevels[it]?.get(ilvl) }
        val numFmt = level?.numFmt ?: "bullet"
        if (numFmt == "none") return

        // Reset deeper level counters when a shallower level advances
        counters.keys.removeAll { it.first == numId && it.second > ilvl }
        val count = (counters[numId to ilvl] ?: 0) + 1
        counters[numId to ilvl] = count

        val prefix = when (numFmt) {
            "bullet" -> when (ilvl % 3) {
                0 -> "• "
                1 -> "◦ "
                else -> "▪ "
            }
            "lowerLetter" -> "${'a' + ((count - 1) % 26)}. "
            "upperLetter" -> "${'A' + ((count - 1) % 26)}. "
            "lowerRoman" -> "${toRoman(count).lowercase()}. "
            "upperRoman" -> "${toRoman(count)}. "
            else -> "$count. "
        }
        paragraph.listPrefix = prefix
        val indent = level?.leftIndentPt ?: ((ilvl + 1) * 18f)
        if (paragraph.leftIndentPt < indent) paragraph.leftIndentPt = indent
    }

    private fun toRoman(n: Int): String {
        if (n !in 1..3999) return n.toString()
        val values = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val symbols = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        var remaining = n
        val sb = StringBuilder()
        for (i in values.indices) {
            while (remaining >= values[i]) {
                sb.append(symbols[i])
                remaining -= values[i]
            }
        }
        return sb.toString()
    }

    private fun resolveVerticalMerges(table: WordTable) {
        // Compute rowSpan for cells that start a vertical merge
        val activeAtCol = HashMap<Int, WordTableCell>()
        for (row in table.rows) {
            var col = 0
            for (cell in row) {
                if (cell.isVerticalMergeContinue) {
                    activeAtCol[col]?.let { it.rowSpan++ }
                } else {
                    for (c in col until col + cell.colSpan) {
                        activeAtCol[c] = cell
                    }
                }
                col += cell.colSpan
            }
        }
    }

    // ---------- helpers ----------

    private fun newParser(xml: ByteArray): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = true
        return factory.newPullParser().apply {
            setInput(ByteArrayInputStream(xml), null)
        }
    }

    private fun local(name: String?): String = name.orEmpty().substringAfter(':')

    private fun attr(parser: XmlPullParser, localName: String): String? =
        parser.getAttributeValue(W, localName) ?: parser.getAttributeValue(null, localName)

    private fun parseToggle(value: String?): Boolean =
        value == null || value == "1" || value.equals("true", true) || value.equals("on", true)

    private fun parseAlignment(value: String?): WordAlignment = when (value?.lowercase()) {
        "center" -> WordAlignment.CENTER
        "right", "end" -> WordAlignment.RIGHT
        "both", "distribute" -> WordAlignment.JUSTIFY
        else -> WordAlignment.LEFT
    }

    private fun parseHexColor(hex: String?): Int? {
        if (hex == null || hex.length != 6 || hex.equals("auto", true)) return null
        return runCatching {
            Color.rgb(
                hex.substring(0, 2).toInt(16),
                hex.substring(2, 4).toInt(16),
                hex.substring(4, 6).toInt(16)
            )
        }.getOrNull()
    }

    private fun parseHighlightColor(name: String?): Int? = when (name?.lowercase()) {
        "yellow" -> Color.rgb(255, 255, 0)
        "green" -> Color.rgb(144, 238, 144)
        "cyan" -> Color.rgb(173, 240, 255)
        "magenta" -> Color.rgb(255, 182, 255)
        "blue" -> Color.rgb(173, 216, 230)
        "red" -> Color.rgb(255, 182, 182)
        "lightgray", "light_gray" -> Color.rgb(220, 220, 220)
        "darkgray", "dark_gray" -> Color.rgb(180, 180, 180)
        else -> null
    }
}
