package com.cprint.app.docrender

import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * Pure-Kotlin RTF (Rich Text Format) parser.
 *
 * Handles:
 * - RTF groups & nested state (bold, italic, underline, strikethrough, font size, alignment, color)
 * - Codepages (ansicpg936 GB18030/GBK, 950 Big5, 932 Shift-JIS, 949 EUC-KR, 1252, 65001)
 * - Multi-byte hex escapes (hex bytes buffered before decoding so Chinese GBK decodes cleanly)
 * - Unicode escapes (uN with ucN fallback skip count)
 * - Paragraphs (par), line breaks (line), tabs (tab), page breaks (page)
 * - Tables (trowd, cell, row)
 * - Skipping non-content destinations (fonttbl, stylesheet, info, pict, header/footer)
 */
internal object RtfParser {

    private val SKIP_DESTINATIONS = setOf(
        "fonttbl", "colortbl", "stylesheet", "info", "pict", "object", "datafield",
        "header", "headerl", "headerr", "headerf",
        "footer", "footerl", "footerr", "footerf",
        "listtable", "listoverridetable", "revtbl", "rsidtbl", "generator",
        "mmathPr", "themedata", "colorschememapping", "latentstyles", "datastore",
        "xmlnstbl", "fldinst", "bkmkstart", "bkmkend", "xe", "tc", "rxe"
    )

    private data class State(
        var bold: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false,
        var strikethrough: Boolean = false,
        var sizePt: Float = WordDocument.DEFAULT_FONT_SIZE_PT,
        var alignment: WordAlignment = WordAlignment.LEFT,
        var colorIndex: Int = 0,
        var ucSkip: Int = 1,
        var skipGroup: Boolean = false,
        var inColorTbl: Boolean = false
    )

    fun isRtf(bytes: ByteArray): Boolean {
        var i = 0
        // Skip optional UTF-8 BOM and whitespace
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            i = 3
        }
        while (i < bytes.size && i < 32 && (bytes[i] == ' '.code.toByte() || bytes[i] == '\r'.code.toByte() || bytes[i] == '\n'.code.toByte() || bytes[i] == '\t'.code.toByte())) {
            i++
        }
        return i + 5 <= bytes.size &&
            bytes[i] == '{'.code.toByte() &&
            bytes[i + 1] == '\\'.code.toByte() &&
            bytes[i + 2] == 'r'.code.toByte() &&
            bytes[i + 3] == 't'.code.toByte() &&
            bytes[i + 4] == 'f'.code.toByte()
    }

    fun parse(bytes: ByteArray): WordDocument {
        val document = WordDocument()
        val stateStack = ArrayDeque<State>()
        var state = State()
        var charset: Charset = Charset.forName("GB18030") // safe default for Chinese + ASCII
        val colorTable = ArrayList<Int>().apply { add(Color.BLACK) } // index 0 = auto/black
        var colorR = 0
        var colorG = 0
        var colorB = 0
        var colorSeenComponent = false

        val hexBuffer = ByteArrayOutputStream()
        var currentParagraph = WordParagraph()
        var activeTable: WordTable? = null
        var currentRow = ArrayList<WordTableCell>()
        var currentCellParagraphs = ArrayList<WordParagraph>()
        var inTableRow = false

        fun flushHex() {
            if (hexBuffer.size() == 0) return
            val decoded = String(hexBuffer.toByteArray(), charset)
            hexBuffer.reset()
            if (!state.skipGroup && decoded.isNotEmpty()) {
                appendText(currentParagraph, decoded, state, colorTable)
            }
        }

        fun finishTableIfNeeded() {
            if (inTableRow) {
                if (currentRow.isNotEmpty()) {
                    val table = activeTable ?: WordTable().also { activeTable = it; document.blocks.add(it) }
                    table.rows.add(currentRow)
                    currentRow = ArrayList()
                }
                activeTable = null
                inTableRow = false
            }
        }

        fun emitParagraph() {
            flushHex()
            currentParagraph.alignment = state.alignment
            if (inTableRow) {
                currentCellParagraphs.add(currentParagraph)
            } else {
                finishTableIfNeeded()
                document.blocks.add(currentParagraph)
            }
            currentParagraph = WordParagraph(alignment = state.alignment)
        }

        var i = 0
        val len = bytes.size
        while (i < len) {
            val b = bytes[i].toInt() and 0xFF
            when (b) {
                '{'.code -> {
                    flushHex()
                    stateStack.addLast(state.copy())
                    i++
                }
                '}'.code -> {
                    flushHex()
                    state = if (stateStack.isNotEmpty()) stateStack.removeLast() else State()
                    i++
                }
                '\\'.code -> {
                    i++
                    if (i >= len) break
                    val next = bytes[i].toInt() and 0xFF
                    when (next) {
                        '\''.code -> {
                            // Hex escape \'hh
                            if (i + 2 < len) {
                                val h1 = hexVal(bytes[i + 1].toInt() and 0xFF)
                                val h2 = hexVal(bytes[i + 2].toInt() and 0xFF)
                                if (h1 >= 0 && h2 >= 0) {
                                    if (!state.skipGroup) hexBuffer.write((h1 shl 4) or h2)
                                    i += 3
                                    continue
                                }
                            }
                            i++
                        }
                        '*'.code -> {
                            flushHex()
                            state.skipGroup = true
                            i++
                        }
                        '\\'.code, '{'.code, '}'.code -> {
                            flushHex()
                            if (!state.skipGroup) appendText(currentParagraph, next.toChar().toString(), state, colorTable)
                            i++
                        }
                        '~'.code -> {
                            flushHex()
                            if (!state.skipGroup) appendText(currentParagraph, " ", state, colorTable)
                            i++
                        }
                        '-'.code, '_'.code -> {
                            flushHex()
                            if (!state.skipGroup) appendText(currentParagraph, "-", state, colorTable)
                            i++
                        }
                        '\r'.code, '\n'.code -> {
                            emitParagraph()
                            i++
                        }
                        else -> {
                            flushHex()
                            // Read control word [a-zA-Z]+
                            val wordStart = i
                            while (i < len && isAsciiLetter(bytes[i].toInt() and 0xFF)) i++
                            val word = String(bytes, wordStart, i - wordStart, Charsets.US_ASCII)

                            // Optional signed integer parameter
                            var hasParam = false
                            var param = 0
                            if (i < len && (bytes[i] == '-'.code.toByte() || isAsciiDigit(bytes[i].toInt() and 0xFF))) {
                                hasParam = true
                                var neg = false
                                if (bytes[i] == '-'.code.toByte()) {
                                    neg = true
                                    i++
                                }
                                while (i < len && isAsciiDigit(bytes[i].toInt() and 0xFF)) {
                                    param = param * 10 + ((bytes[i].toInt() and 0xFF) - '0'.code)
                                    i++
                                }
                                if (neg) param = -param
                            }
                            // Consume single delimiting space if present
                            if (i < len && bytes[i] == ' '.code.toByte()) i++

                            if (word == "colortbl") {
                                state.inColorTbl = true
                                state.skipGroup = true
                                colorR = 0; colorG = 0; colorB = 0; colorSeenComponent = false
                                continue
                            }
                            if (state.inColorTbl) {
                                when (word) {
                                    "red" -> { colorR = param.coerceIn(0, 255); colorSeenComponent = true }
                                    "green" -> { colorG = param.coerceIn(0, 255); colorSeenComponent = true }
                                    "blue" -> { colorB = param.coerceIn(0, 255); colorSeenComponent = true }
                                }
                                continue
                            }
                            if (word in SKIP_DESTINATIONS) {
                                state.skipGroup = true
                                continue
                            }
                            if (state.skipGroup) continue

                            when (word) {
                                "ansicpg" -> if (hasParam) charset = charsetForCodepage(param)
                                "uc" -> if (hasParam) state.ucSkip = param.coerceIn(0, 8)
                                "u" -> if (hasParam) {
                                    val codePoint = if (param < 0) param + 65536 else param
                                    appendText(currentParagraph, codePoint.toChar().toString(), state, colorTable)
                                    // Skip the ucSkip ANSI fallback characters following \uN
                                    var toSkip = state.ucSkip
                                    while (toSkip > 0 && i < len) {
                                        val cb = bytes[i].toInt() and 0xFF
                                        if (cb == '\\'.code && i + 3 < len && bytes[i + 1] == '\''.code.toByte()) {
                                            i += 4
                                            toSkip--
                                        } else if (cb == '{'.code || cb == '}'.code || cb == '\\'.code) {
                                            break
                                        } else {
                                            i++
                                            toSkip--
                                        }
                                    }
                                }
                                "b" -> state.bold = !hasParam || param != 0
                                "i" -> state.italic = !hasParam || param != 0
                                "ul" -> state.underline = !hasParam || param != 0
                                "ulnone" -> state.underline = false
                                "strike" -> state.strikethrough = !hasParam || param != 0
                                "fs" -> if (hasParam && param > 0) state.sizePt = (param / 2f).coerceIn(6f, 72f)
                                "cf" -> if (hasParam) state.colorIndex = param
                                "plain" -> {
                                    state.bold = false
                                    state.italic = false
                                    state.underline = false
                                    state.strikethrough = false
                                    state.sizePt = WordDocument.DEFAULT_FONT_SIZE_PT
                                    state.colorIndex = 0
                                }
                                "pard" -> {
                                    state.alignment = WordAlignment.LEFT
                                }
                                "ql" -> state.alignment = WordAlignment.LEFT
                                "qc" -> state.alignment = WordAlignment.CENTER
                                "qr" -> state.alignment = WordAlignment.RIGHT
                                "qj" -> state.alignment = WordAlignment.JUSTIFY
                                "par" -> emitParagraph()
                                "line" -> appendText(currentParagraph, "\n", state, colorTable)
                                "tab" -> appendText(currentParagraph, "    ", state, colorTable)
                                "page" -> {
                                    if (!currentParagraph.isEmpty) emitParagraph()
                                    finishTableIfNeeded()
                                    document.blocks.add(WordPageBreak)
                                }
                                "trowd", "intbl" -> {
                                    inTableRow = true
                                }
                                "cell" -> {
                                    inTableRow = true
                                    currentParagraph.alignment = state.alignment
                                    currentCellParagraphs.add(currentParagraph)
                                    val cell = WordTableCell()
                                    cell.paragraphs.addAll(currentCellParagraphs)
                                    currentRow.add(cell)
                                    currentCellParagraphs = ArrayList()
                                    currentParagraph = WordParagraph(alignment = state.alignment)
                                }
                                "row" -> {
                                    val table = activeTable ?: WordTable().also { activeTable = it; document.blocks.add(it) }
                                    if (currentRow.isNotEmpty()) {
                                        table.rows.add(currentRow)
                                        currentRow = ArrayList()
                                    }
                                    inTableRow = false
                                }
                                "emdash" -> appendText(currentParagraph, "—", state, colorTable)
                                "endash" -> appendText(currentParagraph, "–", state, colorTable)
                                "lquote" -> appendText(currentParagraph, "‘", state, colorTable)
                                "rquote" -> appendText(currentParagraph, "’", state, colorTable)
                                "ldblquote" -> appendText(currentParagraph, "“", state, colorTable)
                                "rdblquote" -> appendText(currentParagraph, "”", state, colorTable)
                                "bullet" -> appendText(currentParagraph, "•", state, colorTable)
                            }
                        }
                    }
                }
                '\r'.code, '\n'.code -> {
                    // Unescaped CR/LF are ignored in RTF
                    i++
                }
                else -> {
                    if (state.inColorTbl && b == ';'.code) {
                        if (colorSeenComponent) {
                            colorTable.add(Color.rgb(colorR, colorG, colorB))
                        }
                        colorR = 0; colorG = 0; colorB = 0; colorSeenComponent = false
                    } else if (!state.skipGroup) {
                        if (b >= 0x80) {
                            hexBuffer.write(b)
                        } else {
                            flushHex()
                            appendText(currentParagraph, b.toChar().toString(), state, colorTable)
                        }
                    }
                    i++
                }
            }
        }

        flushHex()
        if (!currentParagraph.isEmpty) {
            emitParagraph()
        }
        finishTableIfNeeded()

        while (document.blocks.isNotEmpty()) {
            val last = document.blocks.last()
            if (last is WordParagraph && last.isEmpty) document.blocks.removeLast() else break
        }
        if (document.blocks.isEmpty()) {
            throw DocxToPdf.ConversionException("RTF 文档内容为空")
        }
        return document
    }

    private fun appendText(p: WordParagraph, text: String, state: State, colorTable: List<Int>) {
        val color = colorTable.getOrElse(state.colorIndex) { Color.BLACK }
        val last = p.runs.lastOrNull()
        if (last != null &&
            last.imageBytes == null &&
            last.bold == state.bold &&
            last.italic == state.italic &&
            last.underline == state.underline &&
            last.strikethrough == state.strikethrough &&
            last.sizePt == state.sizePt &&
            last.color == color
        ) {
            last.text += text
        } else {
            p.runs.add(
                WordRun(
                    text = text,
                    bold = state.bold,
                    italic = state.italic,
                    underline = state.underline,
                    strikethrough = state.strikethrough,
                    sizePt = state.sizePt,
                    color = color
                )
            )
            if (state.sizePt > p.defaultSizePt) p.defaultSizePt = state.sizePt
        }
    }

    private fun charsetForCodepage(cp: Int): Charset = when (cp) {
        936 -> runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
        950 -> runCatching { Charset.forName("Big5") }.getOrDefault(Charsets.UTF_8)
        932 -> runCatching { Charset.forName("Shift_JIS") }.getOrDefault(Charsets.UTF_8)
        949 -> runCatching { Charset.forName("EUC-KR") }.getOrDefault(Charsets.UTF_8)
        65001 -> Charsets.UTF_8
        else -> runCatching { Charset.forName("windows-$cp") }.getOrDefault(Charsets.ISO_8859_1)
    }

    private fun isAsciiLetter(b: Int): Boolean = (b in 'a'.code..'z'.code) || (b in 'A'.code..'Z'.code)
    private fun isAsciiDigit(b: Int): Boolean = b in '0'.code..'9'.code
    private fun hexVal(b: Int): Int = when (b) {
        in '0'.code..'9'.code -> b - '0'.code
        in 'a'.code..'f'.code -> b - 'a'.code + 10
        in 'A'.code..'F'.code -> b - 'A'.code + 10
        else -> -1
    }
}
