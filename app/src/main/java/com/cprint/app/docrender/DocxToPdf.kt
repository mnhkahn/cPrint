package com.cprint.app.docrender

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.Typeface
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Minimal DOCX (WordprocessingML) to PDF converter — zero external dependencies,
 * safe on Android (XmlPullParser + PdfDocument only).
 *
 * Handles the common Word case: paragraphs with bold/italic/underline/size/color,
 * alignment, explicit breaks, inline images, and simple gridded tables, honouring
 * the document's own page size and margins. Floating shapes, headers/footers and
 * multi-column layouts degrade to plain flow.
 */
object DocxToPdf {

    class ConversionException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val TWIPS = 20f
    private const val DEFAULT_SIZE = 11f

    // ---------- public API ----------

    fun convert(input: InputStream): ByteArray {
        val parts = readParts(input)
        val documentXml = parts["word/document.xml"]
            ?: throw ConversionException("不是有效的 Word 文档（缺少 document.xml）")
        val document = parseDocument(documentXml, parts)
        if (document.blocks.isEmpty()) throw ConversionException("Word 文档内容为空")
        return render(document)
    }

    fun convertToFile(input: InputStream, target: File): File {
        target.writeBytes(convert(input))
        return target
    }

    // ---------- data model ----------

    private class StyledRun {
        var text: String = ""
        var bold = false
        var italic = false
        var underline = false
        var sizePt = DEFAULT_SIZE
        var color = Color.BLACK
        var breakAfter = false
        var image: ByteArray? = null
    }

    private class Paragraph {
        val runs = ArrayList<StyledRun>()
        var alignment = Alignment.LEFT
        var spacingBeforePt = 0f
        var spacingAfterPt = 0f
        var defaultSizePt = DEFAULT_SIZE
        val isEmpty: Boolean get() = runs.all { it.text.isBlank() && it.image == null }
    }

    private enum class Alignment { LEFT, CENTER, RIGHT }

    private class Table {
        val rows = ArrayList<MutableList<Cell>>()
        val gridPt = ArrayList<Float>()
    }

    private class Cell {
        val paragraphs = ArrayList<Paragraph>()
        var widthPt = 0f
    }

    private class Document {
        val blocks = ArrayList<Any>() // Paragraph | Table
        var pageWidthPt = 595f
        var pageHeightPt = 842f
        var marginLeftPt = 72f
        var marginRightPt = 72f
        var marginTopPt = 72f
        var marginBottomPt = 72f
    }

    // ---------- OOXML parsing ----------

    private fun readParts(input: InputStream): Map<String, ByteArray> {
        val parts = HashMap<String, ByteArray>()
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) parts[entry.name.trimStart('/')] = zip.readBytes()
                zip.closeEntry()
            }
        }
        return parts
    }

    private fun parseDocument(xml: ByteArray, parts: Map<String, ByteArray>): Document {
        val rels = HashMap<String, String>()
        val document = Document()
        val paragraphStack = ArrayList<Paragraph>()
        val runStack = ArrayList<StyledRun>()
        val tableStack = ArrayList<Table>()
        val rowStack = ArrayList<MutableList<Cell>>()
        val cellStack = ArrayList<Cell>()
        var inBody = false

        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(ByteArrayInputStream(xml), null)
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG) {
                when (local(parser.name)) {
                    "body" -> inBody = true
                    "p" -> {
                        val p = Paragraph()
                        paragraphStack.add(p)
                        when {
                            cellStack.isNotEmpty() -> cellStack.last().paragraphs.add(p)
                            inBody -> document.blocks.add(p)
                        }
                    }
                    "r" -> if (paragraphStack.isNotEmpty()) {
                        runStack.add(StyledRun().also { paragraphStack.last().runs.add(it) })
                    }
                    "b" -> {
                        val v = parser.getAttributeValue(W, "val")
                        runStack.lastOrNull()?.bold = v == null || v == "1" || v.equals("true", true)
                    }
                    "i" -> {
                        val v = parser.getAttributeValue(W, "val")
                        runStack.lastOrNull()?.italic = v == null || v == "1" || v.equals("true", true)
                    }
                    "u" -> runStack.lastOrNull()?.underline = parser.getAttributeValue(W, "val") != "none"
                    "sz" -> {
                        val size = (parser.getAttributeValue(W, "val")?.toFloatOrNull() ?: 0f) / 2f
                        if (size > 0f) {
                            runStack.lastOrNull()?.sizePt = size
                            paragraphStack.lastOrNull()?.defaultSizePt = size
                        }
                    }
                    "color" -> {
                        val rgb = parser.getAttributeValue(W, "val")
                        if (rgb != null && rgb.length == 6 && !rgb.equals("auto", true) && runStack.isNotEmpty()) {
                            runStack.last().color = Color.rgb(
                                rgb.substring(0, 2).toInt(16), rgb.substring(2, 4).toInt(16), rgb.substring(4, 6).toInt(16)
                            )
                        }
                    }
                    "jc" -> {
                        val v = parser.getAttributeValue(W, "val")
                        paragraphStack.lastOrNull()?.alignment = when (v) {
                            "center" -> Alignment.CENTER
                            "right", "end" -> Alignment.RIGHT
                            else -> Alignment.LEFT
                        }
                    }
                    "spacing" -> {
                        paragraphStack.lastOrNull()?.let { p ->
                            parser.getAttributeValue(W, "before")?.toFloatOrNull()?.let { p.spacingBeforePt = it / TWIPS }
                            parser.getAttributeValue(W, "after")?.toFloatOrNull()?.let { p.spacingAfterPt = it / TWIPS }
                        }
                    }
                    "t" -> {
                        if (parser.getAttributeValue("http://www.w3.org/XML/1998/namespace", "space") == "preserve") {
                            runStack.lastOrNull()?.text += parser.nextText()
                        } else {
                            runStack.lastOrNull()?.text += parser.nextText().trim().let { if (it.isEmpty()) "" else " $it" }
                        }
                    }
                    "br", "cr" -> runStack.lastOrNull()?.breakAfter = true
                    "tab" -> runStack.lastOrNull()?.text += "\t"
                    "blip" -> {
                        val embed = parser.getAttributeValue(R, "embed")
                        val bytes = embed?.let { rels[it] }?.let { parts[it] }
                        if (bytes != null && runStack.isNotEmpty()) runStack.last().image = bytes
                    }
                    "tbl" -> {
                        val table = Table()
                        tableStack.add(table)
                        when {
                            cellStack.isNotEmpty() -> cellStack.last().paragraphs // nested table: skip for MVP
                            else -> document.blocks.add(table)
                        }
                    }
                    "gridCol" -> {
                        parser.getAttributeValue(W, "w")?.toFloatOrNull()?.let {
                            tableStack.lastOrNull()?.gridPt?.add(it / TWIPS)
                        }
                    }
                    "tr" -> {
                        val row = ArrayList<Cell>()
                        rowStack.add(row)
                        tableStack.lastOrNull()?.rows?.add(row)
                    }
                    "tc" -> {
                        val cell = Cell()
                        val columns = tableStack.lastOrNull()?.gridPt
                        cell.widthPt = columns?.getOrNull(rowStack.lastOrNull()?.size ?: 0) ?: 0f
                        cellStack.add(cell)
                        rowStack.lastOrNull()?.add(cell)
                    }
                    "tcW" -> {
                        val v = (parser.getAttributeValue(W, "w") ?: parser.getAttributeValue(null, "w"))?.toFloatOrNull()
                        if (v != null && cellStack.isNotEmpty()) cellStack.last().widthPt = v / TWIPS
                    }
                    "sectPr" -> Unit
                    "pgSz" -> {
                        document.pageWidthPt = (parser.getAttributeValue(W, "w")?.toFloatOrNull() ?: (document.pageWidthPt * TWIPS)) / TWIPS
                        document.pageHeightPt = (parser.getAttributeValue(W, "h")?.toFloatOrNull() ?: (document.pageHeightPt * TWIPS)) / TWIPS
                    }
                    "pgMar" -> {
                        fun margin(name: String, fallback: Float) =
                            (parser.getAttributeValue(W, name)?.toFloatOrNull() ?: fallback * TWIPS) / TWIPS
                        document.marginTopPt = margin("top", document.marginTopPt)
                        document.marginBottomPt = margin("bottom", document.marginBottomPt)
                        document.marginLeftPt = margin("left", document.marginLeftPt)
                        document.marginRightPt = margin("right", document.marginRightPt)
                    }
                }
            } else if (parser.eventType == XmlPullParser.END_TAG) {
                when (local(parser.name)) {
                    "body" -> inBody = false
                    "p" -> if (paragraphStack.isNotEmpty()) paragraphStack.removeLast()
                    "r" -> runStack.removeLastOrNull()
                    "tbl" -> if (tableStack.isNotEmpty()) tableStack.removeLast()
                    "tr" -> if (rowStack.isNotEmpty()) rowStack.removeLast()
                    "tc" -> if (cellStack.isNotEmpty()) cellStack.removeLast()
                }
            }
            parser.next()
        }
        return document
    }

    private fun local(name: String?): String = name.orEmpty().substringAfter(':')

    // ---------- rendering ----------

    private sealed class Item {
        class Line(val spans: List<Span>, val heightPt: Float, val alignment: Alignment) : Item()
        class Image(val bitmap: Bitmap, val heightPt: Float) : Item()
        class Gap(val heightPt: Float) : Item()
        /** A table row is atomic: measured in advance and drawn whole, page-break before if needed. */
        class TableRowItem(val columns: List<Float>, val cellLines: List<List<Line>>, val heightPt: Float) : Item()
    }

    private class Span(val text: String, val style: StyledRun?)

    private class Layout(
        val items: ArrayList<Item> = ArrayList(),
        var pageWidthPt: Float = 0f, var pageHeightPt: Float = 0f,
        var marginX: Float = 0f, var marginTopPt: Float = 0f, var marginBottomPt: Float = 0f
    )

    private fun render(document: Document): ByteArray {
        val layout = Layout()
        val contentWidth = document.pageWidthPt - document.marginLeftPt - document.marginRightPt
        val measure = Paint(Paint.ANTI_ALIAS_FLAG)

        for (block in document.blocks) {
            when (block) {
                is Paragraph -> layoutParagraph(layout, block, contentWidth, measure)
                is Table -> layoutTable(layout, block, contentWidth, measure)
            }
        }

        // Paginate
        val pdf = PdfDocument()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        var pageNo = 1
        var info = PdfDocument.PageInfo.Builder(document.pageWidthPt.toInt(), document.pageHeightPt.toInt(), pageNo).create()
        var page = pdf.startPage(info)
        var canvas: Canvas = page.canvas
        var y = document.marginTopPt

        fun newPage() {
            pdf.finishPage(page)
            pageNo++
            info = PdfDocument.PageInfo.Builder(document.pageWidthPt.toInt(), document.pageHeightPt.toInt(), pageNo).create()
            page = pdf.startPage(info)
            canvas = page.canvas
            y = document.marginTopPt
        }

        fun ensure(needed: Float) {
            if (y + needed > document.pageHeightPt - document.marginBottomPt) newPage()
        }

        for (item in layout.items) {
            when (item) {
                is Item.Gap -> y += item.heightPt
                is Item.Image -> {
                    ensure(item.heightPt + 4f)
                    val x = document.marginLeftPt + ((contentWidth - item.bitmap.width) / 2f).coerceAtLeast(0f)
                    canvas.drawBitmap(item.bitmap, x, y + 2f, paint)
                    y += item.heightPt + 4f
                }
                is Item.TableRowItem -> {
                    ensure(item.heightPt + 4f)
                    val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = 0.75f
                        color = Color.BLACK
                    }
                    var cx = document.marginLeftPt
                    for ((index, lines) in item.cellLines.withIndex()) {
                        val width = item.columns.getOrNull(index) ?: contentWidth / item.cellLines.size
                        canvas.drawRect(cx, y, cx + width, y + item.heightPt, border)
                        var ly = y + 3f
                        for (line in lines) {
                            paint.textSize = line.spans.maxOfOrNull { it.style?.sizePt ?: DEFAULT_SIZE } ?: DEFAULT_SIZE
                            var lx = cx + 4f
                            for (span in line.spans) {
                                applyStyle(paint, span.style)
                                canvas.drawText(span.text, lx, ly + paint.textSize * 0.9f, paint)
                                lx += paint.measureText(span.text)
                            }
                            ly += line.heightPt
                        }
                        cx += width
                    }
                    y += item.heightPt
                }
                is Item.Line -> {
                    ensure(item.heightPt)
                    paint.textSize = item.spans.maxOfOrNull { it.style?.sizePt ?: DEFAULT_SIZE } ?: DEFAULT_SIZE
                    val width = spanWidth(item.spans, paint)
                    var x = when (item.alignment) {
                        Alignment.CENTER -> document.marginLeftPt + (contentWidth - width) / 2f
                        Alignment.RIGHT -> document.marginLeftPt + contentWidth - width
                        Alignment.LEFT -> document.marginLeftPt
                    }.coerceAtLeast(document.marginLeftPt)
                    for (span in item.spans) {
                        applyStyle(paint, span.style)
                        canvas.drawText(span.text, x, y + paint.textSize * 0.9f, paint)
                        x += paint.measureText(span.text)
                    }
                    y += item.heightPt
                }
            }
        }
        pdf.finishPage(page)
        val output = ByteArrayOutputStream()
        pdf.writeTo(output)
        pdf.close()
        return output.toByteArray()
    }

    private fun layoutParagraph(layout: Layout, paragraph: Paragraph, contentWidth: Float, measure: Paint) {
        val lineHeight = paragraph.runs.maxOfOrNull { it.sizePt }?.times(1.2f) ?: DEFAULT_SIZE * 1.2f
        if (paragraph.isEmpty) {
            layout.items.add(Item.Gap(maxOf(lineHeight, 8f)))
            return
        }
        if (paragraph.spacingBeforePt > 0f) layout.items.add(Item.Gap(paragraph.spacingBeforePt))

        var line = ArrayList<Span>()
        var lineWidth = 0f
        val font = measure

        fun flush() {
            if (line.isNotEmpty()) layout.items.add(Item.Line(line.toList(), lineHeight, paragraph.alignment))
            line = ArrayList()
            lineWidth = 0f
        }

        for (run in paragraph.runs) {
            val image = run.image?.let { decodeScaled(it, contentWidth) }
            if (image != null) {
                flush()
                layout.items.add(Item.Image(image, image.height.toFloat()))
                continue
            }
            if (run.text.isEmpty() && !run.breakAfter) continue
            font.textSize = run.sizePt
            val pieces = run.text.split("\n")
            for ((index, piece) in pieces.withIndex()) {
                if (index > 0 || run.breakAfter && index == pieces.size - 1 && piece.isEmpty()) flush()
                for (word in piece.split(' ', '\t')) {
                    if (word.isEmpty()) continue
                    val style = run.copyForLayout()
                    val wordWidth = measureWord(font, style, word)
                    if (lineWidth + wordWidth > contentWidth && lineWidth > 0f) flush()
                    line.add(Span(word, style))
                    lineWidth += wordWidth
                    // emit a space after each word, except we trim trailing spaces at wrap
                    val spaceWidth = font.measureText(" ")
                    if (lineWidth + spaceWidth <= contentWidth) {
                        line.add(Span(" ", style))
                        lineWidth += spaceWidth
                    } else {
                        flush()
                    }
                }
            }
        }
        flush()

        if (paragraph.spacingAfterPt > 0f) layout.items.add(Item.Gap(paragraph.spacingAfterPt))
    }

    private fun StyledRun.copyForLayout() = StyledRun().also { copy ->
        copy.text = text
        copy.bold = bold
        copy.italic = italic
        copy.underline = underline
        copy.sizePt = sizePt
        copy.color = color
    }

    private fun measureWord(paint: Paint, style: StyledRun, word: String): Float {
        applyStyle(paint, style)
        return paint.measureText(word)
    }

    private fun applyStyle(paint: Paint, style: StyledRun?) {
        paint.textSize = style?.sizePt ?: DEFAULT_SIZE
        paint.typeface = when {
            style?.bold == true && style?.italic == true -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD_ITALIC)
            style?.bold == true -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            style?.italic == true -> Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
            else -> Typeface.SANS_SERIF
        }
        paint.isUnderlineText = style?.underline == true
        paint.color = style?.color ?: Color.BLACK
    }

    /** Decodes an embedded image and scales it to fit [maxWidthPt]; keeps aspect. */
    private fun decodeScaled(bytes: ByteArray, maxWidthPt: Float): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidthPt * 2) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val widthPt = maxWidthPt
        val heightPt = bounds.outHeight * (widthPt / bounds.outWidth)
        val scaled = Bitmap.createScaledBitmap(source, widthPt.toInt().coerceAtLeast(1), heightPt.toInt().coerceAtLeast(1), true)
        if (scaled !== source) source.recycle()
        return scaled
    }

    private fun spanWidth(spans: List<Span>, paint: Paint): Float {
        var total = 0f
        for (span in spans) {
            applyStyle(paint, span.style)
            total += paint.measureText(span.text)
        }
        return total
    }

    private fun layoutTable(layout: Layout, table: Table, contentWidth: Float, measure: Paint) {
        if (table.rows.isEmpty()) return
        val columnCount = maxOf(table.gridPt.size, table.rows.maxOf { it.size })
        val columns = if (table.gridPt.isNotEmpty() && table.gridPt.sum() > 0f) {
            val scale = contentWidth / table.gridPt.sum()
            table.gridPt.map { it * scale }
        } else {
            List(columnCount) { contentWidth / columnCount }
        }
        for (row in table.rows) {
            var rowHeight = 6f
            val cellLines = ArrayList<List<Item.Line>>()
            for ((index, cell) in row.withIndex()) {
                val width = columns.getOrNull(index) ?: contentWidth / columnCount
                val lines = ArrayList<Item.Line>()
                for (paragraph in cell.paragraphs) {
                    val sub = Layout()
                    layoutParagraph(sub, paragraph, width - 8f, measure)
                    for (item in sub.items) if (item is Item.Line) lines.add(item)
                }
                cellLines.add(lines)
                rowHeight += lines.sumOf { it.heightPt.toDouble() }.toFloat().coerceAtLeast(DEFAULT_SIZE * 1.2f)
            }
            layout.items.add(Item.TableRowItem(columns, cellLines, rowHeight))
        }
    }

}
