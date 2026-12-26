package com.cprint.app.docrender

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class DocxToPdfTest {

    private fun zipOf(entries: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun docx(
        documentXml: String,
        extraParts: Map<String, ByteArray> = emptyMap()
    ): ByteArray {
        val fullDoc = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
                xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
                xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006">
            <w:body>$documentXml<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>"""
        return zipOf(mapOf("word/document.xml" to fullDoc.toByteArray()) + extraParts)
    }

    private fun tinyPng(): ByteArray {
        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.BLUE)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun assertRenderableLayout(doc: WordDocument) {
        assertTrue("Document should have at least one block", doc.blocks.isNotEmpty())
        val contentWidth = doc.pageWidthPt - doc.marginLeftPt - doc.marginRightPt
        for (block in doc.blocks) {
            when (block) {
                is WordParagraph -> {
                    val sp = WordToPdfRenderer.buildSpannable(block.runs, block.listPrefix, block.firstLineIndentPt, block.defaultSizePt)
                    if (!block.isEmpty && block.runs.any { it.text.isNotEmpty() }) {
                        assertTrue("Non-empty paragraph should build non-empty spannable", sp.isNotEmpty())
                    }
                }
                is WordTable -> {
                    val cols = maxOf(block.gridPt.size, block.rows.maxOfOrNull { r -> r.sumOf { it.colSpan } } ?: 1)
                    val widths = WordToPdfRenderer.resolveColumnWidths(block, cols, contentWidth)
                    assertEquals(cols, widths.size)
                    assertEquals(contentWidth, widths.sum(), 2f)
                }
                WordPageBreak -> Unit
            }
        }
    }

    @Test fun `invalid document fails with a readable message`() {
        try {
            DocxToPdf.convert(ByteArrayInputStream("not a zip".toByteArray()))
            throw AssertionError("expected ConversionException")
        } catch (expected: DocxToPdf.ConversionException) {
            assertTrue(expected.message!!.isNotEmpty())
        }
    }

    @Test fun `empty body fails`() {
        try {
            DocxToPdf.convert(ByteArrayInputStream(docx("")))
            throw AssertionError("expected ConversionException")
        } catch (expected: DocxToPdf.ConversionException) {
            assertEquals("Word 文档内容为空", expected.message)
        }
    }

    @Test fun `docx parses chinese text without bogus spaces, resolves styles, numbering, images, and merged tables`() {
        val relsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/img1.png"/>
            </Relationships>""".toByteArray()

        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                <w:style w:type="paragraph" w:styleId="Heading1">
                    <w:rPr><w:b/><w:sz w:val="36"/><w:color w:val="1F4E79"/></w:rPr>
                </w:style>
            </w:styles>""".toByteArray()

        val numberingXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                <w:abstractNum w:abstractNumId="1">
                    <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl>
                </w:abstractNum>
                <w:num w:numId="10"><w:abstractNumId w:val="1"/></w:num>
            </w:numbering>""".toByteArray()

        val body = """
            <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>中文标题测试</w:t></w:r></w:p>
            <w:p>
                <w:r><w:t>这是一段</w:t></w:r>
                <w:r><w:rPr><w:b/></w:rPr><w:t>连续的中文段落</w:t></w:r>
                <w:del><w:r><w:delText>已删除文本</w:delText></w:r></w:del>
                <w:r><w:instrText>HYPERLINK "https://example.com"</w:instrText></w:r>
            </w:p>
            <w:p><w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="10"/></w:numPr></w:pPr><w:r><w:t>第一条事项</w:t></w:r></w:p>
            <w:p><w:r><w:drawing><wp:inline><wp:extent cx="1270000" cy="635000"/><a:blip r:embed="rId1"/></wp:inline></w:drawing></w:r></w:p>
            <w:tbl>
                <w:tblGrid><w:gridCol w:w="4000"/><w:gridCol w:w="4000"/></w:tblGrid>
                <w:tr>
                    <w:tc><w:tcPr><w:gridSpan w:val="2"/><w:shd w:fill="EEEEEE"/></w:tcPr><w:p><w:r><w:t>合并表头</w:t></w:r></w:p></w:tc>
                </w:tr>
                <w:tr>
                    <w:tc><w:tcPr><w:vMerge w:val="restart"/></w:tcPr><w:p><w:r><w:t>跨行</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>单元格A</w:t></w:r></w:p></w:tc>
                </w:tr>
                <w:tr>
                    <w:tc><w:tcPr><w:vMerge/></w:tcPr><w:p/></w:tc>
                    <w:tc><w:p><w:r><w:t>单元格B</w:t></w:r></w:p></w:tc>
                </w:tr>
            </w:tbl>
        """.trimIndent()

        val bytes = docx(
            body,
            mapOf(
                "word/_rels/document.xml.rels" to relsXml,
                "word/styles.xml" to stylesXml,
                "word/numbering.xml" to numberingXml,
                "word/media/img1.png" to tinyPng()
            )
        )

        val parsed = WordDocumentParser.parseBytes(bytes, "测试.docx")
        val p0 = parsed.blocks[0] as WordParagraph
        assertEquals("中文标题测试", p0.runs.joinToString("") { it.text })
        assertTrue(p0.runs[0].bold)
        assertEquals(18f, p0.runs[0].sizePt)

        val p1 = parsed.blocks[1] as WordParagraph
        assertEquals("这是一段连续的中文段落", p1.runs.joinToString("") { it.text })

        val p2 = parsed.blocks[2] as WordParagraph
        assertEquals("1. ", p2.listPrefix)

        val p3 = parsed.blocks[3] as WordParagraph
        assertNotNull(p3.runs.firstOrNull()?.imageBytes)
        assertEquals(100f, p3.runs.first().imageWidthPt!!, 0.5f)

        val table = parsed.blocks[4] as WordTable
        assertEquals(2, table.rows[0][0].colSpan)
        assertEquals(2, table.rows[1][0].rowSpan)
        assertTrue(table.rows[2][0].isVerticalMergeContinue)

        assertRenderableLayout(parsed)
    }

    @Test fun `binary legacy doc parses UTF-16LE Chinese, strips field codes, and builds tables`() {
        val text = "会议纪要\r\u0013HYPERLINK \"https://a.b\"\u0014官网链接\u0015正文\r姓名\u0007部门\u0007\u0007张三\u0007研发部\u0007\u0007"
        val docBytes = buildMinimalOle2Doc(text, encrypted = false)

        val parsed = WordDocumentParser.parseBytes(docBytes, "legacy.doc")
        assertTrue(parsed.blocks.size >= 3)
        val first = parsed.blocks[0] as WordParagraph
        assertEquals("会议纪要", first.runs.joinToString("") { it.text })
        val second = parsed.blocks[1] as WordParagraph
        assertEquals("官网链接正文", second.runs.joinToString("") { it.text })
        val table = parsed.blocks.filterIsInstance<WordTable>().single()
        assertEquals(2, table.rows.size)
        assertEquals("张三", table.rows[1][0].paragraphs[0].runs.joinToString("") { it.text })
        assertEquals("研发部", table.rows[1][1].paragraphs[0].runs.joinToString("") { it.text })

        assertRenderableLayout(parsed)
    }

    @Test fun `encrypted legacy doc fails with friendly Chinese error`() {
        val docBytes = buildMinimalOle2Doc("secret\r", encrypted = true)
        try {
            WordDocumentParser.parseBytes(docBytes, "locked.doc")
            throw AssertionError("expected ConversionException")
        } catch (expected: DocxToPdf.ConversionException) {
            assertTrue(expected.message!!.contains("加密"))
        }
    }

    @Test fun `rtf parses GBK hex escapes, unicode escapes, skips fonttbl, and builds tables`() {
        val gbk = Charset.forName("GB18030")
        fun toHexEscapes(s: String) = s.toByteArray(gbk).joinToString("") { "\\'%02x".format(it.toInt() and 0xFF) }
        val rtf = """{\rtf1\ansi\ansicpg936{\fonttbl{\f0 SimSun;}}\b\fs28 ${toHexEscapes("中文内容")}\b0\par \u27979?${toHexEscapes("试表格")}\par \trowd ${toHexEscapes("甲")}\cell ${toHexEscapes("乙")}\cell\row}"""
        val bytes = rtf.toByteArray(Charsets.US_ASCII)

        val parsed = WordDocumentParser.parseBytes(bytes, "sample.rtf")
        val p0 = parsed.blocks[0] as WordParagraph
        assertEquals("中文内容", p0.runs.joinToString("") { it.text })
        assertTrue(p0.runs[0].bold)
        assertEquals(14f, p0.runs[0].sizePt)
        val p1 = parsed.blocks[1] as WordParagraph
        assertEquals("测试表格", p1.runs.joinToString("") { it.text })
        val table = parsed.blocks.filterIsInstance<WordTable>().single()
        assertEquals(1, table.rows.size)
        assertEquals(2, table.rows[0].size)
        assertEquals("甲", table.rows[0][0].paragraphs[0].runs.joinToString("") { it.text })

        assertRenderableLayout(parsed)
    }

    @Test fun `odt parses headings, lists, and tables`() {
        val contentXml = """<?xml version="1.0" encoding="UTF-8"?>
            <office:document-content
                xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0"
                xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0">
              <office:body><office:text>
                <text:h text:outline-level="1">ODT 标题</text:h>
                <text:p>正文段落</text:p>
                <text:list><text:list-item><text:p>项目一</text:p></text:list-item></text:list>
                <table:table><table:table-row><table:table-cell><text:p>表格单元格</text:p></table:table-cell></table:table-row></table:table>
              </office:text></office:body>
            </office:document-content>""".toByteArray()
        val bytes = zipOf(mapOf("content.xml" to contentXml))

        val parsed = WordDocumentParser.parseBytes(bytes, "doc.odt")
        assertEquals("ODT 标题", (parsed.blocks[0] as WordParagraph).runs.joinToString("") { it.text })
        assertEquals("• ", (parsed.blocks[2] as WordParagraph).listPrefix)
        assertFalse(parsed.blocks.filterIsInstance<WordTable>().isEmpty())

        assertRenderableLayout(parsed)
    }

    @Test fun `html exported as doc parses Chinese text and tables`() {
        val html = """<!DOCTYPE html><html><head><meta charset="utf-8"><style>body{color:red}</style></head>
            <body><h1>通知公告</h1><p>请各位老师查看附件。</p><table><tr><th>姓名</th><th>状态</th></tr><tr><td>李四</td><td>已确认</td></tr></table></body></html>"""
        val bytes = html.toByteArray(Charsets.UTF_8)

        val parsed = WordDocumentParser.parseBytes(bytes, "export.doc")
        assertEquals("通知公告", (parsed.blocks[0] as WordParagraph).runs.joinToString("") { it.text })
        val table = parsed.blocks.filterIsInstance<WordTable>().single()
        assertEquals(2, table.rows.size)
        assertRenderableLayout(parsed)
    }

    // ---------- Minimal valid MS-CFB (OLE2) + MS-DOC generator for tests ----------

    private fun buildMinimalOle2Doc(text: String, encrypted: Boolean): ByteArray {
        val textBytes = text.toByteArray(Charsets.UTF_16LE)
        val textOffsetInWordStream = 512

        // Build WordDocument stream (FIB + text at offset 512)
        val wordStreamSize = maxOf(4096, textOffsetInWordStream + textBytes.size)
        val wd = ByteBuffer.allocate(wordStreamSize).order(ByteOrder.LITTLE_ENDIAN)
        wd.putShort(0, 0xA5EC.toShort()) // wIdent
        wd.putShort(2, 0x00C1.toShort()) // nFib Word 97
        val flags = 0x0200 or (if (encrypted) 0x0100 else 0) // 1Table + optional fEncrypted
        wd.putShort(0x000A, flags.toShort())
        wd.putShort(32, 14) // csw
        val cslwPos = 32 + 2 + 14 * 2 // 62
        wd.putShort(cslwPos, 22) // cslw
        wd.putInt(cslwPos + 2 + 12, text.length) // ccpText
        val cbRgFcLcbPos = cslwPos + 2 + 22 * 4 // 152
        wd.putShort(cbRgFcLcbPos, 93) // cbRgFcLcb
        val clxPairPos = cbRgFcLcbPos + 2 + 33 * 8 // 418 = 0x1A2

        // Build 1Table stream containing CLX (1 UTF-16LE piece)
        val clxLen = 1 + 4 + 8 + 8 // 0x02 + lcb(16) + 2*CP + 1*Pcd
        wd.putInt(clxPairPos, 0) // fcClx = 0
        wd.putInt(clxPairPos + 4, clxLen) // lcbClx
        System.arraycopy(textBytes, 0, wd.array(), textOffsetInWordStream, textBytes.size)

        val tbl = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        tbl.put(0, 0x02) // Pcdt
        tbl.putInt(1, 16) // lcb = 4 + 12 * 1
        tbl.putInt(5, 0) // cp[0]
        tbl.putInt(9, text.length) // cp[1]
        tbl.putShort(13, 0) // pcd flags
        tbl.putInt(15, textOffsetInWordStream) // fcCompressed (bit 30 = 0 -> UTF-16LE)

        return packOle2(mapOf("WordDocument" to wd.array(), "1Table" to tbl.array()))
    }

    private fun packOle2(streams: Map<String, ByteArray>): ByteArray {
        val sectorSize = 512
        val dataSectors = ArrayList<ByteArray>()
        val fat = ArrayList<Int>()

        fun allocateChain(bytes: ByteArray): Int {
            val start = dataSectors.size
            val count = (bytes.size + sectorSize - 1) / sectorSize
            for (i in 0 until count) {
                val sec = ByteArray(sectorSize)
                val off = i * sectorSize
                val len = minOf(sectorSize, bytes.size - off)
                System.arraycopy(bytes, off, sec, 0, len)
                dataSectors.add(sec)
                fat.add(if (i + 1 < count) start + i + 1 else 0xFFFFFFFE.toInt())
            }
            return start
        }

        // Allocate stream chains (>= 4096 bytes so they use main FAT, no mini-stream needed)
        val entries = ArrayList<Triple<String, Int, Int>>()
        for ((name, bytes) in streams) {
            val start = allocateChain(bytes)
            entries.add(Triple(name, start, bytes.size))
        }

        // Directory sector
        val dirBuf = ByteBuffer.allocate(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
        fun writeDirEntry(slot: Int, name: String, type: Byte, startSector: Int, size: Int) {
            val base = slot * 128
            val nameBytes = (name + "\u0000").toByteArray(Charsets.UTF_16LE)
            System.arraycopy(nameBytes, 0, dirBuf.array(), base, nameBytes.size)
            dirBuf.putShort(base + 64, nameBytes.size.toShort())
            dirBuf.put(base + 66, type)
            dirBuf.putInt(base + 116, startSector)
            dirBuf.putInt(base + 120, size)
        }
        writeDirEntry(0, "Root Entry", 5, 0xFFFFFFFE.toInt(), 0)
        entries.forEachIndexed { idx, (name, start, size) ->
            writeDirEntry(idx + 1, name, 2, start, size)
        }
        val dirSector = allocateChain(dirBuf.array())

        // FAT sector itself
        val fatSector = dataSectors.size
        fat.add(0xFFFFFFFD.toInt()) // FATSECT
        val fatBytes = ByteBuffer.allocate(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sectorSize / 4) {
            fatBytes.putInt(i * 4, if (i < fat.size) fat[i] else 0xFFFFFFFF.toInt())
        }
        dataSectors.add(fatBytes.array())

        // 512-byte CFB header
        val header = ByteBuffer.allocate(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
        val magic = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )
        System.arraycopy(magic, 0, header.array(), 0, 8)
        header.putShort(0x18, 0x003E)
        header.putShort(0x1A, 0x0003)
        header.putShort(0x1C, 0xFFFE.toShort())
        header.putShort(0x1E, 9) // 512B sectors
        header.putShort(0x20, 6) // 64B mini-sectors
        header.putInt(0x2C, 1) // 1 FAT sector
        header.putInt(0x30, dirSector)
        header.putInt(0x38, 4096) // miniStreamCutoff
        header.putInt(0x3C, 0xFFFFFFFE.toInt()) // no MiniFAT
        header.putInt(0x44, 0xFFFFFFFE.toInt()) // no extra DIFAT
        header.putInt(0x48, 0)
        header.putInt(0x4C, fatSector)
        for (i in 1 until 109) header.putInt(0x4C + i * 4, 0xFFFFFFFF.toInt())

        val out = ByteArrayOutputStream()
        out.write(header.array())
        for (s in dataSectors) out.write(s)
        return out.toByteArray()
    }
}
