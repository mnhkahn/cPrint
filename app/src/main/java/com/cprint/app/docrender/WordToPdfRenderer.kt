package com.cprint.app.docrender

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.UnderlineSpan
import java.io.ByteArrayOutputStream

/**
 * Renders a [WordDocument] into a paginated PDF using Android's native
 * [StaticLayout] + [PdfDocument], providing accurate CJK/Latin line breaking,
 * rich inline styles, embedded images, and tables with colSpan/rowSpan.
 */
internal object WordToPdfRenderer {

    private const val CELL_PAD_X = 5f
    private const val CELL_PAD_Y = 4f
    private const val MIN_CONTENT_WIDTH = 72f

    fun render(document: WordDocument): ByteArray {
        val pageWidth = document.pageWidthPt.coerceAtLeast(200f)
        val pageHeight = document.pageHeightPt.coerceAtLeast(200f)
        val marginLeft = document.marginLeftPt.coerceIn(18f, pageWidth * 0.35f)
        val marginRight = document.marginRightPt.coerceIn(18f, pageWidth * 0.35f)
        val marginTop = document.marginTopPt.coerceIn(18f, pageHeight * 0.35f)
        val marginBottom = document.marginBottomPt.coerceIn(18f, pageHeight * 0.35f)
        val contentWidth = (pageWidth - marginLeft - marginRight).coerceAtLeast(MIN_CONTENT_WIDTH)
        val maxContentHeight = (pageHeight - marginTop - marginBottom).coerceAtLeast(MIN_CONTENT_WIDTH)

        val pdf = PdfDocument()
        try {
            val baseTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = WordDocument.DEFAULT_FONT_SIZE_PT
            typeface = Typeface.SANS_SERIF
        }
        val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.6f
            color = Color.rgb(180, 180, 180)
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        var pageNo = 1
        var page = pdf.startPage(
            PdfDocument.PageInfo.Builder(pageWidth.toInt(), pageHeight.toInt(), pageNo).create()
        )
        var canvas: Canvas = page.canvas
        var y = marginTop
        var pageHasContent = false

        fun newPage() {
            pdf.finishPage(page)
            pageNo++
            page = pdf.startPage(
                PdfDocument.PageInfo.Builder(pageWidth.toInt(), pageHeight.toInt(), pageNo).create()
            )
            canvas = page.canvas
            y = marginTop
            pageHasContent = false
        }

        fun remainingHeight(): Float = (pageHeight - marginBottom) - y

        fun ensureSpace(needed: Float) {
            if (pageHasContent && y + needed > pageHeight - marginBottom) {
                newPage()
            }
        }

        fun drawImage(bytes: ByteArray, explicitW: Float?, explicitH: Float?, leftX: Float, availWidth: Float, alignment: WordAlignment) {
            val decoded = decodeBitmapForPdf(bytes, availWidth, maxContentHeight - 8f, explicitW, explicitH) ?: return
            try {
                ensureSpace(decoded.drawHeightPt + 6f)
                val x = when (alignment) {
                    WordAlignment.CENTER -> leftX + ((availWidth - decoded.drawWidthPt) / 2f).coerceAtLeast(0f)
                    WordAlignment.RIGHT -> leftX + (availWidth - decoded.drawWidthPt).coerceAtLeast(0f)
                    else -> leftX + ((availWidth - decoded.drawWidthPt) / 2f).coerceAtLeast(0f)
                }
                val dst = RectF(x, y + 2f, x + decoded.drawWidthPt, y + 2f + decoded.drawHeightPt)
                canvas.drawBitmap(decoded.bitmap, null, dst, bitmapPaint)
                y += decoded.drawHeightPt + 6f
                pageHasContent = true
            } finally {
                decoded.bitmap.recycle()
            }
        }

        fun drawParagraph(paragraph: WordParagraph) {
            if (paragraph.pageBreakBefore && pageHasContent) {
                newPage()
            }

            if (paragraph.isEmpty) {
                val gap = (paragraph.defaultSizePt * paragraph.lineSpacingMultiplier).coerceIn(8f, 24f)
                if (pageHasContent && y + gap <= pageHeight - marginBottom) {
                    y += gap
                }
                return
            }

            if (pageHasContent && paragraph.spacingBeforePt > 0f) {
                y = (y + paragraph.spacingBeforePt).coerceAtMost(pageHeight - marginBottom)
            }

            val indentLeft = paragraph.leftIndentPt.coerceIn(0f, contentWidth * 0.5f)
            val paraX = marginLeft + indentLeft
            val paraWidth = (contentWidth - indentLeft).coerceAtLeast(MIN_CONTENT_WIDTH)

            // Split paragraph into alternating text segments and standalone images
            val textBuffer = ArrayList<WordRun>()
            var prefixConsumed = false

            fun flushTextRuns() {
                val prefix = if (!prefixConsumed) {
                    prefixConsumed = true
                    paragraph.listPrefix
                } else {
                    null
                }
                if (textBuffer.isEmpty() && prefix.isNullOrEmpty()) return

                val spannable = buildSpannable(
                    runs = textBuffer,
                    listPrefix = prefix,
                    firstLineIndentPt = paragraph.firstLineIndentPt,
                    defaultSizePt = paragraph.defaultSizePt
                )
                textBuffer.clear()
                if (spannable.isEmpty()) return

                val layout = buildStaticLayout(
                    text = spannable,
                    paint = baseTextPaint,
                    width = paraWidth.toInt().coerceAtLeast(1),
                    alignment = paragraph.alignment,
                    lineSpacingMultiplier = paragraph.lineSpacingMultiplier
                )

                // Draw line-by-line so multi-line paragraphs paginate cleanly across pages
                var lineIndex = 0
                val totalLines = layout.lineCount
                while (lineIndex < totalLines) {
                    val startLine = lineIndex
                    val startTop = layout.getLineTop(startLine).toFloat()
                    var avail = remainingHeight()
                    val firstLineHeight = (layout.getLineBottom(startLine) - layout.getLineTop(startLine)).toFloat()
                    if (pageHasContent && firstLineHeight > avail) {
                        newPage()
                        avail = remainingHeight()
                    }
                    var endLine = startLine
                    while (endLine + 1 < totalLines) {
                        val nextBottom = layout.getLineBottom(endLine + 1).toFloat()
                        if (nextBottom - startTop <= avail) {
                            endLine++
                        } else {
                            break
                        }
                    }
                    val sliceHeight = (layout.getLineBottom(endLine) - layout.getLineTop(startLine)).toFloat()

                    paragraph.shadingColor?.let { bg ->
                        fillPaint.color = bg
                        canvas.drawRect(paraX - 2f, y, paraX + paraWidth + 2f, y + sliceHeight, fillPaint)
                    }

                    canvas.save()
                    canvas.clipRect(paraX, y, paraX + paraWidth, y + sliceHeight + 1f)
                    canvas.translate(paraX, y - startTop)
                    layout.draw(canvas)
                    canvas.restore()

                    y += sliceHeight
                    pageHasContent = true
                    lineIndex = endLine + 1
                    if (lineIndex < totalLines) {
                        newPage()
                    }
                }
            }

            for (run in paragraph.runs) {
                val img = run.imageBytes
                if (img != null) {
                    flushTextRuns()
                    drawImage(img, run.imageWidthPt, run.imageHeightPt, paraX, paraWidth, paragraph.alignment)
                } else {
                    textBuffer.add(run)
                }
            }
            flushTextRuns()

            paragraph.bottomBorderColor?.let { borderColor ->
                val hrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = borderColor
                    strokeWidth = 0.8f
                }
                canvas.drawLine(paraX, y + 2f, paraX + paraWidth, y + 2f, hrPaint)
                y += 4f
            }

            if (paragraph.spacingAfterPt > 0f) {
                y += paragraph.spacingAfterPt
            }
        }

        fun drawTable(table: WordTable) {
            if (table.rows.isEmpty()) return
            val columnCount = maxOf(
                table.gridPt.size,
                table.rows.maxOfOrNull { row -> row.sumOf { it.colSpan } } ?: 1
            ).coerceAtLeast(1)

            val colWidths = resolveColumnWidths(table, columnCount, contentWidth)

            // Pre-measure every row height so vertical merges can span accurately
            val measuredRows = ArrayList<MeasuredRow>(table.rows.size)
            for (row in table.rows) {
                val measuredCells = ArrayList<MeasuredCell>()
                var colIdx = 0
                var maxRowHeight = WordDocument.DEFAULT_FONT_SIZE_PT * 1.4f + CELL_PAD_Y * 2
                for (cell in row) {
                    val span = cell.colSpan.coerceAtLeast(1)
                    val spanWidth = sumColWidths(colWidths, colIdx, span)
                    val cellInnerWidth = (spanWidth - CELL_PAD_X * 2).coerceAtLeast(20f)
                    val cellElements = ArrayList<CellElement>()
                    var contentHeight = 0f

                    if (!cell.isVerticalMergeContinue) {
                        for (p in cell.paragraphs) {
                            if (p.isEmpty) {
                                contentHeight += 4f
                                continue
                            }
                            val textRuns = ArrayList<WordRun>()
                            var cellPrefixUsed = false
                            for (r in p.runs) {
                                val img = r.imageBytes
                                if (img != null) {
                                    if (textRuns.isNotEmpty()) {
                                        val prefix = if (!cellPrefixUsed) { cellPrefixUsed = true; p.listPrefix } else null
                                        val sp = buildSpannable(textRuns, prefix, p.firstLineIndentPt, p.defaultSizePt)
                                        val lay = buildStaticLayout(sp, baseTextPaint, cellInnerWidth.toInt(), p.alignment, p.lineSpacingMultiplier)
                                        cellElements.add(CellElement.Text(lay))
                                        contentHeight += lay.height + 2f
                                        textRuns.clear()
                                    }
                                    val dec = decodeBitmapForPdf(img, cellInnerWidth, maxContentHeight * 0.5f, r.imageWidthPt, r.imageHeightPt)
                                    if (dec != null) {
                                        cellElements.add(CellElement.Image(dec))
                                        contentHeight += dec.drawHeightPt + 4f
                                    }
                                } else {
                                    textRuns.add(r)
                                }
                            }
                            if (textRuns.isNotEmpty()) {
                                val prefix = if (!cellPrefixUsed) p.listPrefix else null
                                val sp = buildSpannable(textRuns, prefix, p.firstLineIndentPt, p.defaultSizePt)
                                if (sp.isNotEmpty()) {
                                    val lay = buildStaticLayout(sp, baseTextPaint, cellInnerWidth.toInt(), p.alignment, p.lineSpacingMultiplier)
                                    cellElements.add(CellElement.Text(lay))
                                    contentHeight += lay.height + 2f
                                }
                            }
                        }
                    }

                    val cellHeight = contentHeight + CELL_PAD_Y * 2
                    if (cell.rowSpan <= 1 && cellHeight > maxRowHeight) {
                        maxRowHeight = cellHeight
                    }
                    measuredCells.add(
                        MeasuredCell(
                            cell = cell,
                            colStart = colIdx,
                            width = spanWidth,
                            elements = cellElements,
                            minHeight = cellHeight
                        )
                    )
                    colIdx += span
                }
                measuredRows.add(MeasuredRow(measuredCells, maxRowHeight))
            }

            // Ensure vertically merged cells have enough combined height across their spanned rows
            for ((rowIdx, mRow) in measuredRows.withIndex()) {
                for (mc in mRow.cells) {
                    if (mc.cell.rowSpan > 1 && !mc.cell.isVerticalMergeContinue) {
                        val endRow = (rowIdx + mc.cell.rowSpan - 1).coerceAtMost(measuredRows.lastIndex)
                        val combined = (rowIdx..endRow).sumOf { measuredRows[it].height.toDouble() }.toFloat()
                        if (mc.minHeight > combined) {
                            measuredRows[endRow].height += (mc.minHeight - combined)
                        }
                    }
                }
            }

            // Draw rows with automatic page breaks
            try {
                for ((rowIdx, mRow) in measuredRows.withIndex()) {
                    val rowHeight = mRow.height.coerceAtMost(maxContentHeight)
                    ensureSpace(rowHeight + 2f)

                    for (mc in mRow.cells) {
                        val cx = marginLeft + sumColWidths(colWidths, 0, mc.colStart)
                        if (mc.cell.isVerticalMergeContinue) {
                            // Vertical continuation: draw only left/right/bottom border if applicable
                            if (table.hasBorders) {
                                canvas.drawLine(cx, y, cx, y + rowHeight, borderPaint)
                                canvas.drawLine(cx + mc.width, y, cx + mc.width, y + rowHeight, borderPaint)
                                val nextRowContinues = measuredRows.getOrNull(rowIdx + 1)
                                    ?.cells?.any { it.colStart == mc.colStart && it.cell.isVerticalMergeContinue } == true
                                if (!nextRowContinues) {
                                    canvas.drawLine(cx, y + rowHeight, cx + mc.width, y + rowHeight, borderPaint)
                                }
                            }
                            continue
                        }

                        // Background shading
                        mc.cell.shadingColor?.let { bg ->
                            fillPaint.color = bg
                            canvas.drawRect(cx, y, cx + mc.width, y + rowHeight, fillPaint)
                        }

                        // Cell borders (omit bottom border if cell spans into next row)
                        if (table.hasBorders) {
                            canvas.drawLine(cx, y, cx + mc.width, y, borderPaint)
                            canvas.drawLine(cx, y, cx, y + rowHeight, borderPaint)
                            canvas.drawLine(cx + mc.width, y, cx + mc.width, y + rowHeight, borderPaint)
                            if (mc.cell.rowSpan <= 1) {
                                canvas.drawLine(cx, y + rowHeight, cx + mc.width, y + rowHeight, borderPaint)
                            }
                        }

                        // Cell contents
                        var cy = y + CELL_PAD_Y
                        for (el in mc.elements) {
                            when (el) {
                                is CellElement.Text -> {
                                    canvas.save()
                                    canvas.translate(cx + CELL_PAD_X, cy)
                                    el.layout.draw(canvas)
                                    canvas.restore()
                                    cy += el.layout.height + 2f
                                }
                                is CellElement.Image -> {
                                    val dst = RectF(
                                        cx + CELL_PAD_X,
                                        cy,
                                        cx + CELL_PAD_X + el.decoded.drawWidthPt,
                                        cy + el.decoded.drawHeightPt
                                    )
                                    canvas.drawBitmap(el.decoded.bitmap, null, dst, bitmapPaint)
                                    cy += el.decoded.drawHeightPt + 4f
                                }
                            }
                        }
                    }

                    y += rowHeight
                    pageHasContent = true
                }
            } finally {
                // Always recycle decoded table cell bitmaps
                for (mRow in measuredRows) {
                    for (mc in mRow.cells) {
                        for (el in mc.elements) {
                            if (el is CellElement.Image) el.decoded.bitmap.recycle()
                        }
                    }
                }
            }

            y += 6f
        }

        // Main block loop
        for (block in document.blocks) {
            when (block) {
                is WordPageBreak -> if (pageHasContent) newPage()
                is WordParagraph -> drawParagraph(block)
                is WordTable -> drawTable(block)
            }
        }

        pdf.finishPage(page)
        val output = ByteArrayOutputStream()
        pdf.writeTo(output)
        return output.toByteArray()
        } finally {
            pdf.close()
        }
    }

    // ---------- helpers ----------

    private data class DecodedImage(
        val bitmap: Bitmap,
        val drawWidthPt: Float,
        val drawHeightPt: Float
    )

    private sealed class CellElement {
        class Text(val layout: StaticLayout) : CellElement()
        class Image(val decoded: DecodedImage) : CellElement()
    }

    private class MeasuredCell(
        val cell: WordTableCell,
        val colStart: Int,
        val width: Float,
        val elements: List<CellElement>,
        val minHeight: Float
    )

    private class MeasuredRow(
        val cells: List<MeasuredCell>,
        var height: Float
    )

    internal fun buildSpannable(
        runs: List<WordRun>,
        listPrefix: String?,
        firstLineIndentPt: Float,
        defaultSizePt: Float
    ): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        if (!listPrefix.isNullOrEmpty()) {
            val start = sb.length
            sb.append(listPrefix)
            sb.setSpan(AbsoluteSizeSpan(defaultSizePt.toInt().coerceAtLeast(6), false), start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        for (run in runs) {
            if (run.text.isEmpty()) continue
            val start = sb.length
            sb.append(run.text)
            val end = sb.length

            val style = when {
                run.bold && run.italic -> Typeface.BOLD_ITALIC
                run.bold -> Typeface.BOLD
                run.italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            if (style != Typeface.NORMAL) {
                sb.setSpan(StyleSpan(style), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (run.underline) {
                sb.setSpan(UnderlineSpan(), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (run.strikethrough) {
                sb.setSpan(StrikethroughSpan(), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            sb.setSpan(
                AbsoluteSizeSpan(run.sizePt.toInt().coerceIn(6, 72), false),
                start,
                end,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (run.color != Color.BLACK) {
                sb.setSpan(ForegroundColorSpan(run.color), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            run.highlightColor?.let { bg ->
                sb.setSpan(BackgroundColorSpan(bg), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (run.superscript) {
                sb.setSpan(SuperscriptSpan(), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(0.75f), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (run.subscript) {
                sb.setSpan(SubscriptSpan(), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(0.75f), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (firstLineIndentPt > 1f && sb.isNotEmpty()) {
            sb.setSpan(
                LeadingMarginSpan.Standard(firstLineIndentPt.toInt().coerceAtMost(120), 0),
                0,
                sb.length,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return sb
    }

    private fun buildStaticLayout(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        alignment: WordAlignment,
        lineSpacingMultiplier: Float
    ): StaticLayout {
        val layoutAlign = when (alignment) {
            WordAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
            WordAlignment.RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
            WordAlignment.LEFT, WordAlignment.JUSTIFY -> Layout.Alignment.ALIGN_NORMAL
        }
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
            .setAlignment(layoutAlign)
            .setLineSpacing(0f, lineSpacingMultiplier.coerceIn(1.0f, 2.5f))
            .setIncludePad(false)
        if (alignment == WordAlignment.JUSTIFY && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            builder.setJustificationMode(android.text.Layout.JUSTIFICATION_MODE_INTER_WORD)
        }
        return builder.build()
    }

    private fun decodeBitmapForPdf(
        bytes: ByteArray,
        maxWidthPt: Float,
        maxHeightPt: Float,
        explicitW: Float?,
        explicitH: Float?
    ): DecodedImage? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        // Decode at ~2x target resolution (up to 1600px) to stay crisp without OOM
        val maxPx = 1600
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxPx || bounds.outHeight / (sample * 2) >= maxPx) {
            sample *= 2
        }
        val bitmap = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return null

        val aspect = bounds.outWidth.toFloat() / bounds.outHeight.toFloat()
        var drawW = explicitW?.takeIf { it > 4f } ?: (bounds.outWidth * 0.75f)
        var drawH = explicitH?.takeIf { it > 4f } ?: (drawW / aspect)

        if (drawW > maxWidthPt) {
            val s = maxWidthPt / drawW
            drawW *= s
            drawH *= s
        }
        if (drawH > maxHeightPt) {
            val s = maxHeightPt / drawH
            drawW *= s
            drawH *= s
        }
        return DecodedImage(bitmap, drawW.coerceAtLeast(8f), drawH.coerceAtLeast(8f))
    }

    internal fun resolveColumnWidths(table: WordTable, columnCount: Int, contentWidth: Float): List<Float> {
        if (table.gridPt.size >= columnCount && table.gridPt.take(columnCount).sum() > 0f) {
            val slice = table.gridPt.take(columnCount)
            val scale = contentWidth / slice.sum()
            return slice.map { (it * scale).coerceAtLeast(16f) }
        }
        // Fallback: check first row explicit cell widths if single-colspan
        val firstRow = table.rows.firstOrNull()
        if (firstRow != null && firstRow.size == columnCount && firstRow.all { it.widthPt > 0f && it.colSpan == 1 }) {
            val sum = firstRow.sumOf { it.widthPt.toDouble() }.toFloat()
            if (sum > 0f) {
                val scale = contentWidth / sum
                return firstRow.map { (it.widthPt * scale).coerceAtLeast(16f) }
            }
        }
        return List(columnCount) { contentWidth / columnCount }
    }

    private fun sumColWidths(colWidths: List<Float>, start: Int, span: Int): Float {
        var total = 0f
        for (i in start until (start + span).coerceAtMost(colWidths.size)) {
            total += colWidths[i]
        }
        return total.coerceAtLeast(24f)
    }
}
