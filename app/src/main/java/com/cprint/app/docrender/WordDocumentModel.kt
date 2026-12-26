package com.cprint.app.docrender

import android.graphics.Color

/**
 * Intermediate representation for parsed Word-family documents (.docx, .docm,
 * .dotx, .doc, .rtf, .odt, HTML-exported .doc) before layout/PDF rendering.
 */
internal data class WordDocument(
    val blocks: MutableList<WordBlock> = ArrayList(),
    var pageWidthPt: Float = DEFAULT_PAGE_WIDTH_PT,
    var pageHeightPt: Float = DEFAULT_PAGE_HEIGHT_PT,
    var marginLeftPt: Float = DEFAULT_MARGIN_PT,
    var marginRightPt: Float = DEFAULT_MARGIN_PT,
    var marginTopPt: Float = DEFAULT_MARGIN_PT,
    var marginBottomPt: Float = DEFAULT_MARGIN_PT
) {
    companion object {
        const val DEFAULT_PAGE_WIDTH_PT = 595f   // A4 portrait
        const val DEFAULT_PAGE_HEIGHT_PT = 842f
        const val DEFAULT_MARGIN_PT = 56f        // ~20mm
        const val DEFAULT_FONT_SIZE_PT = 11f
    }
}

internal sealed class WordBlock

internal data class WordParagraph(
    val runs: MutableList<WordRun> = ArrayList(),
    var alignment: WordAlignment = WordAlignment.LEFT,
    var spacingBeforePt: Float = 0f,
    var spacingAfterPt: Float = 4f,
    var lineSpacingMultiplier: Float = 1.25f,
    var leftIndentPt: Float = 0f,
    var firstLineIndentPt: Float = 0f,
    var shadingColor: Int? = null,
    var bottomBorderColor: Int? = null,
    var pageBreakBefore: Boolean = false,
    var listPrefix: String? = null,
    var defaultSizePt: Float = WordDocument.DEFAULT_FONT_SIZE_PT
) : WordBlock() {
    val isEmpty: Boolean
        get() = listPrefix.isNullOrEmpty() && runs.all { it.text.isEmpty() && it.imageBytes == null }
}

internal data class WordRun(
    var text: String = "",
    var bold: Boolean = false,
    var italic: Boolean = false,
    var underline: Boolean = false,
    var strikethrough: Boolean = false,
    var sizePt: Float = WordDocument.DEFAULT_FONT_SIZE_PT,
    var color: Int = Color.BLACK,
    var highlightColor: Int? = null,
    var superscript: Boolean = false,
    var subscript: Boolean = false,
    var breakAfter: Boolean = false,
    var imageBytes: ByteArray? = null,
    var imageWidthPt: Float? = null,
    var imageHeightPt: Float? = null
)

internal enum class WordAlignment { LEFT, CENTER, RIGHT, JUSTIFY }

internal data class WordTable(
    val rows: MutableList<MutableList<WordTableCell>> = ArrayList(),
    val gridPt: MutableList<Float> = ArrayList(),
    var hasBorders: Boolean = true
) : WordBlock()

internal data class WordTableCell(
    val paragraphs: MutableList<WordParagraph> = ArrayList(),
    var widthPt: Float = 0f,
    var colSpan: Int = 1,
    var rowSpan: Int = 1,
    var isVerticalMergeContinue: Boolean = false,
    var shadingColor: Int? = null
)

internal object WordPageBreak : WordBlock()
