package com.cprint.app.docrender

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

/**
 * Pure-Kotlin legacy Word 97-2003 (.doc) parser implementing:
 * 1. MS-CFB (OLE2 Compound Binary File Format) stream extraction
 * 2. MS-DOC FIB + CLX/PieceTable (PlcPcd) text reconstruction (UTF-16LE & CP1252)
 * 3. Word control-character decoding (paragraphs, tables via 0x07, page breaks,
 *    soft line breaks, and nested field stripping 0x13..0x14..0x15)
 */
internal object BinaryDocParser {

    private val OLE2_MAGIC = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
    )
    private const val END_OF_CHAIN = 0xFFFFFFFE.toInt()
    private const val FREE_SECT = 0xFFFFFFFF.toInt()
    private const val WORD_IDENT = 0xA5EC
    private val CP1252: Charset = runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)

    fun isOle2(bytes: ByteArray): Boolean {
        if (bytes.size < 512) return false
        for (i in OLE2_MAGIC.indices) {
            if (bytes[i] != OLE2_MAGIC[i]) return false
        }
        return true
    }

    fun parse(bytes: ByteArray): WordDocument {
        val cfb = Ole2CompoundFile(bytes)
        val wordStream = cfb.readStream("WordDocument")
            ?: throw DocxToPdf.ConversionException("不是有效的 .doc 文档（缺少 WordDocument 数据流）")
        if (wordStream.size < 68) {
            throw DocxToPdf.ConversionException("不是有效的 .doc 文档（文件头不完整）")
        }

        val wIdent = u16(wordStream, 0)
        if (wIdent != WORD_IDENT) {
            throw DocxToPdf.ConversionException("不支持的旧版文档格式（非 Word 97-2003 文档）")
        }

        val flags = u16(wordStream, 0x000A)
        val isEncrypted = (flags and 0x0100) != 0
        if (isEncrypted) {
            throw DocxToPdf.ConversionException("该 Word 文档已加密，暂不支持直接打开")
        }
        val tableStreamName = if ((flags and 0x0200) != 0) "1Table" else "0Table"
        val tableStream = cfb.readStream(tableStreamName)
            ?: throw DocxToPdf.ConversionException("无法读取 .doc 文档表数据流（$tableStreamName）")

        // Walk FIB dynamically across Word 97/2000/2002/2003/2007 versions
        var pos = 32
        if (pos + 2 > wordStream.size) throw DocxToPdf.ConversionException(".doc 文件头已损坏")
        val csw = u16(wordStream, pos)
        pos += 2 + csw * 2

        if (pos + 2 > wordStream.size) throw DocxToPdf.ConversionException(".doc 文件头已损坏")
        val cslw = u16(wordStream, pos)
        val ccpText = if (cslw >= 4 && pos + 2 + 16 <= wordStream.size) {
            i32(wordStream, pos + 2 + 12)
        } else {
            0
        }
        pos += 2 + cslw * 4

        if (pos + 2 > wordStream.size) throw DocxToPdf.ConversionException(".doc 文件头已损坏")
        val cbRgFcLcb = u16(wordStream, pos)
        pos += 2
        if (cbRgFcLcb <= 33 || pos + 34 * 8 > wordStream.size) {
            throw DocxToPdf.ConversionException(".doc 文档缺少正文索引表（CLX）")
        }

        val fcClx = u32(wordStream, pos + 33 * 8).toInt()
        val lcbClx = u32(wordStream, pos + 33 * 8 + 4).toInt()
        if (fcClx < 0 || lcbClx <= 0 || fcClx.toLong() + lcbClx.toLong() > tableStream.size) {
            throw DocxToPdf.ConversionException(".doc 正文索引超出数据流范围")
        }

        val rawText = extractTextFromClx(wordStream, tableStream, fcClx, lcbClx, ccpText)
        val document = buildWordDocument(rawText)
        if (document.blocks.isEmpty()) {
            throw DocxToPdf.ConversionException("Word 文档内容为空")
        }
        return document
    }

    private fun extractTextFromClx(
        wordStream: ByteArray,
        tableStream: ByteArray,
        fcClx: Int,
        lcbClx: Int,
        ccpText: Int
    ): String {
        val end = fcClx + lcbClx
        var p = fcClx

        // Skip any Prc (type 0x01) records before Pcdt (type 0x02)
        while (p < end && tableStream[p].toInt() == 0x01) {
            if (p + 3 > end) break
            val cbGrpprl = u16(tableStream, p + 1)
            p += 3 + cbGrpprl
        }

        if (p + 5 > end || tableStream[p].toInt() != 0x02) {
            throw DocxToPdf.ConversionException(".doc 正文分片表格式无效")
        }
        val lcb = i32(tableStream, p + 1)
        p += 5
        if (lcb < 16 || p + lcb > end) {
            throw DocxToPdf.ConversionException(".doc 正文分片表长度无效")
        }

        val pieceCount = (lcb - 4) / 12
        val cps = IntArray(pieceCount + 1) { idx -> i32(tableStream, p + idx * 4) }
        val pcdBase = p + (pieceCount + 1) * 4

        val sb = StringBuilder()
        for (i in 0 until pieceCount) {
            val charCount = cps[i + 1] - cps[i]
            if (charCount <= 0) continue
            val pcdOffset = pcdBase + i * 8
            val fcCompressed = u32(tableStream, pcdOffset + 2)
            val isCompressed = (fcCompressed and 0x40000000L) != 0L
            val fc = (fcCompressed and 0x3FFFFFFFL).toInt()

            if (isCompressed) {
                val byteOffset = fc / 2
                val available = (wordStream.size - byteOffset).coerceAtLeast(0)
                val len = minOf(charCount, available)
                if (len > 0) {
                    sb.append(String(wordStream, byteOffset, len, CP1252))
                }
            } else {
                val byteOffset = fc
                val byteLen = charCount * 2
                val available = (wordStream.size - byteOffset).coerceAtLeast(0)
                val len = minOf(byteLen, available) and 0x7FFFFFFE // even byte count
                if (len > 0) {
                    sb.append(String(wordStream, byteOffset, len, Charsets.UTF_16LE))
                }
            }

            if (ccpText > 0 && sb.length >= ccpText) {
                break
            }
        }

        return if (ccpText > 0 && ccpText < sb.length) sb.substring(0, ccpText) else sb.toString()
    }

    private fun buildWordDocument(rawText: String): WordDocument {
        val document = WordDocument()
        val cleaned = stripFields(rawText)

        var activeTable: WordTable? = null
        var currentRow = ArrayList<WordTableCell>()
        val paraBuf = StringBuilder()

        fun flushTableIfOpen() {
            if (currentRow.isNotEmpty()) {
                val table = activeTable ?: WordTable().also { activeTable = it; document.blocks.add(it) }
                table.rows.add(currentRow)
                currentRow = ArrayList()
            }
            activeTable = null
        }

        fun commitNormalParagraph(text: String) {
            flushTableIfOpen()
            val trimmedEnd = text.trimEnd('\r', '\n')
            val p = WordParagraph()
            if (trimmedEnd.isNotEmpty()) {
                p.runs.add(WordRun(text = trimmedEnd))
            }
            document.blocks.add(p)
        }

        var i = 0
        while (i < cleaned.length) {
            when (val ch = cleaned[i]) {
                '\u0007' -> {
                    // In MS-DOC, 0x07 terminates a table cell; an empty segment followed by 0x07 terminates the row.
                    if (paraBuf.isEmpty() && currentRow.isNotEmpty()) {
                        val table = activeTable ?: WordTable().also { activeTable = it; document.blocks.add(it) }
                        table.rows.add(currentRow)
                        currentRow = ArrayList()
                    } else {
                        val cell = WordTableCell()
                        val text = paraBuf.toString().trim()
                        paraBuf.setLength(0)
                        val p = WordParagraph()
                        if (text.isNotEmpty()) p.runs.add(WordRun(text = text))
                        cell.paragraphs.add(p)
                        currentRow.add(cell)
                    }
                }
                '\r' -> {
                    if (activeTable != null || currentRow.isNotEmpty()) {
                        // Paragraph break inside a table cell if followed later by 0x07; treat as newline inside cell
                        // unless we aren't inside a row.
                        if (hasUpcomingCellMark(cleaned, i + 1)) {
                            paraBuf.append('\n')
                        } else {
                            commitNormalParagraph(paraBuf.toString())
                            paraBuf.setLength(0)
                        }
                    } else {
                        commitNormalParagraph(paraBuf.toString())
                        paraBuf.setLength(0)
                    }
                }
                '\u000C' -> {
                    if (paraBuf.isNotEmpty()) {
                        commitNormalParagraph(paraBuf.toString())
                        paraBuf.setLength(0)
                    } else {
                        flushTableIfOpen()
                    }
                    document.blocks.add(WordPageBreak)
                }
                '\u000B' -> paraBuf.append('\n')
                '\t' -> paraBuf.append("    ")
                '\n', '\u0001', '\u0002', '\u0005', '\u0008', '\u001E', '\u001F' -> {
                    // Skip Word internal footnote/drawing/non-breaking control markers
                }
                else -> {
                    if (ch >= ' ') paraBuf.append(ch)
                }
            }
            i++
        }

        if (paraBuf.isNotEmpty()) {
            commitNormalParagraph(paraBuf.toString())
        } else {
            flushTableIfOpen()
        }

        // Remove trailing blank paragraphs
        while (document.blocks.isNotEmpty()) {
            val last = document.blocks.last()
            if (last is WordParagraph && last.isEmpty) {
                document.blocks.removeLast()
            } else {
                break
            }
        }
        return document
    }

    /** Heuristic check whether a '\r' sits inside a table cell before the cell's 0x07 mark. */
    private fun hasUpcomingCellMark(text: String, start: Int): Boolean {
        val limit = minOf(text.length, start + 512)
        for (j in start until limit) {
            when (text[j]) {
                '\u0007' -> return true
                '\u000C' -> return false
            }
        }
        return false
    }

    /**
     * Strips MS-DOC field instruction text between 0x13 (field begin) and 0x14 (separator),
     * keeping only the visible field result between 0x14 and 0x15 (field end).
     */
    private fun stripFields(input: String): String {
        val out = StringBuilder(input.length)
        // Stack holds whether we are currently inside the hidden instruction part of a field
        val fieldStack = ArrayList<Boolean>()
        for (ch in input) {
            when (ch) {
                '\u0013' -> fieldStack.add(true) // begin hidden instruction
                '\u0014' -> if (fieldStack.isNotEmpty()) fieldStack[fieldStack.lastIndex] = false // switch to visible result
                '\u0015' -> if (fieldStack.isNotEmpty()) fieldStack.removeLast() // end field
                else -> if (fieldStack.none { it }) out.append(ch)
            }
        }
        return out.toString()
    }

    // ---------- MS-CFB (OLE2) reader ----------

    private class Ole2CompoundFile(private val data: ByteArray) {
        private val sectorSize: Int
        private val miniSectorSize: Int
        private val miniStreamCutoff: Int
        private val fat: IntArray
        private val miniFat: IntArray
        private val entries: List<DirEntry>
        private val miniStream: ByteArray

        private data class DirEntry(
            val name: String,
            val type: Int,
            val startSector: Int,
            val size: Int
        )

        init {
            if (!isOle2(data)) {
                throw DocxToPdf.ConversionException("不是有效的 OLE2 复合文档")
            }
            val sectorShift = u16(data, 0x1E)
            val miniSectorShift = u16(data, 0x20)
            sectorSize = 1 shl sectorShift.coerceIn(9, 12)
            miniSectorSize = 1 shl miniSectorShift.coerceIn(6, 9)

            val firstDirSector = i32(data, 0x30)
            miniStreamCutoff = i32(data, 0x38).takeIf { it > 0 } ?: 4096
            val firstMiniFatSector = i32(data, 0x3C)
            val firstDifatSector = i32(data, 0x44)
            val numDifatSectors = i32(data, 0x48).coerceAtLeast(0)

            // 1. Collect FAT sector indices from inline DIFAT (109 entries at 0x4C) + chained DIFAT sectors
            val fatSectors = ArrayList<Int>()
            for (i in 0 until 109) {
                val s = i32(data, 0x4C + i * 4)
                if (s >= 0) fatSectors.add(s)
            }
            var difatSector = firstDifatSector
            var difatRemaining = numDifatSectors
            val seenDifat = HashSet<Int>()
            while (difatSector >= 0 && difatRemaining > 0 && seenDifat.add(difatSector)) {
                val offset = sectorOffset(difatSector)
                if (offset + sectorSize > data.size) break
                val entriesPerSector = sectorSize / 4 - 1
                for (i in 0 until entriesPerSector) {
                    val s = i32(data, offset + i * 4)
                    if (s >= 0) fatSectors.add(s)
                }
                difatSector = i32(data, offset + entriesPerSector * 4)
                difatRemaining--
            }

            // 2. Build FAT table
            val intsPerSector = sectorSize / 4
            fat = IntArray(fatSectors.size * intsPerSector) { FREE_SECT }
            for ((idx, sect) in fatSectors.withIndex()) {
                val offset = sectorOffset(sect)
                if (offset + sectorSize > data.size) continue
                for (j in 0 until intsPerSector) {
                    fat[idx * intsPerSector + j] = i32(data, offset + j * 4)
                }
            }

            // 3. Read MiniFAT
            val miniFatBytes = if (firstMiniFatSector >= 0) readFatChain(firstMiniFatSector, -1) else ByteArray(0)
            miniFat = IntArray(miniFatBytes.size / 4) { i -> i32(miniFatBytes, i * 4) }

            // 4. Read Directory entries
            val dirBytes = readFatChain(firstDirSector, -1)
            val parsedEntries = ArrayList<DirEntry>()
            var pos = 0
            while (pos + 128 <= dirBytes.size) {
                val type = dirBytes[pos + 66].toInt() and 0xFF
                if (type == 2 || type == 5) { // Stream or Root
                    val nameBytes = u16(dirBytes, pos + 64).coerceIn(0, 64)
                    val charBytes = (nameBytes - 2).coerceAtLeast(0)
                    val name = String(dirBytes, pos, charBytes, Charsets.UTF_16LE)
                    val startSect = i32(dirBytes, pos + 116)
                    val size = i32(dirBytes, pos + 120)
                    parsedEntries.add(DirEntry(name, type, startSect, size))
                }
                pos += 128
            }
            entries = parsedEntries

            // 5. Read Root mini-stream container
            val root = entries.firstOrNull { it.type == 5 }
            miniStream = if (root != null && root.startSector >= 0 && root.size > 0) {
                readFatChain(root.startSector, root.size)
            } else {
                ByteArray(0)
            }
        }

        fun readStream(name: String): ByteArray? {
            val entry = entries.firstOrNull { it.type == 2 && it.name.equals(name, ignoreCase = true) }
                ?: return null
            if (entry.size <= 0 || entry.startSector < 0) return ByteArray(0)
            return if (entry.size < miniStreamCutoff) {
                readMiniChain(entry.startSector, entry.size)
            } else {
                readFatChain(entry.startSector, entry.size)
            }
        }

        private fun sectorOffset(sector: Int): Int = (sector + 1) * sectorSize

        private fun readFatChain(startSector: Int, expectedSize: Int): ByteArray {
            val out = ByteArrayOutputStream()
            var current = startSector
            val visited = HashSet<Int>()
            while (current >= 0 && current != END_OF_CHAIN && current != FREE_SECT && visited.add(current)) {
                val offset = sectorOffset(current)
                if (offset < 0 || offset >= data.size) break
                val available = minOf(sectorSize, data.size - offset)
                out.write(data, offset, available)
                if (expectedSize >= 0 && out.size() >= expectedSize) break
                current = if (current < fat.size) fat[current] else END_OF_CHAIN
            }
            val result = out.toByteArray()
            return if (expectedSize in 0 until result.size) result.copyOf(expectedSize) else result
        }

        private fun readMiniChain(startSector: Int, expectedSize: Int): ByteArray {
            val out = ByteArrayOutputStream()
            var current = startSector
            val visited = HashSet<Int>()
            while (current >= 0 && current != END_OF_CHAIN && current != FREE_SECT && visited.add(current)) {
                val offset = current * miniSectorSize
                if (offset < 0 || offset >= miniStream.size) break
                val available = minOf(miniSectorSize, miniStream.size - offset)
                out.write(miniStream, offset, available)
                if (out.size() >= expectedSize) break
                current = if (current < miniFat.size) miniFat[current] else END_OF_CHAIN
            }
            val result = out.toByteArray()
            return if (expectedSize in 0 until result.size) result.copyOf(expectedSize) else result
        }
    }

    // ---------- little-endian helpers ----------

    private fun u16(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun i32(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)

    private fun u32(buf: ByteArray, offset: Int): Long = i32(buf, offset).toLong() and 0xFFFFFFFFL
}
