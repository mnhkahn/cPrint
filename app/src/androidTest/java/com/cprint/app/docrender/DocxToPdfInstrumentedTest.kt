package com.cprint.app.docrender

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class DocxToPdfInstrumentedTest {

    private fun docx(documentXml: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                <w:body>$documentXml<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>""".toByteArray())
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    @Test fun rendersParagraphsToPdf() {
        val pdf = DocxToPdf.convert(ByteArrayInputStream(docx(
            """<w:p><w:r><w:rPr><w:b/><w:sz w:val="28"/></w:rPr><w:t>大标题</w:t></w:r>
               <w:r><w:t>and body text</w:t></w:r></w:p>
               <w:p><w:r><w:t>second line</w:t></w:r></w:p>"""
        )))
        assertEquals("%PDF", String(pdf, 0, 4, Charsets.US_ASCII))
    }

    @Test fun rendersTablesWithBorders() {
        val pdf = DocxToPdf.convert(ByteArrayInputStream(docx(
            """<w:tbl><w:tblGrid><w:gridCol w:w="4000"/><w:gridCol w:w="4000"/></w:tblGrid>
               <w:tr><w:tc><w:p><w:r><w:t>A1</w:t></w:r></w:p></w:tc>
               <w:tc><w:p><w:r><w:t>B1</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"""
        )))
        assertEquals("%PDF", String(pdf, 0, 4, Charsets.US_ASCII))
    }

    @Test fun manyParagraphsPaginate() {
        val paragraphs = (1..120).joinToString("") { n ->
            "<w:p><w:r><w:t>第 $n 段：这是一段较长的中文正文内容，用来验证多段落和中文长句在 A4 页面宽度下可以自动换行并分页。</w:t></w:r></w:p>"
        }
        val pdf = DocxToPdf.convert(ByteArrayInputStream(docx(paragraphs)))
        assertEquals("%PDF", String(pdf, 0, 4, Charsets.US_ASCII))
    }

    @Test fun rendersRtfAndHtmlToPdf() {
        val rtf = """{\rtf1\ansi\ansicpg936\b Hello\b0\par World}""".toByteArray(Charsets.US_ASCII)
        val rtfPdf = DocxToPdf.convert(ByteArrayInputStream(rtf), "sample.rtf")
        assertEquals("%PDF", String(rtfPdf, 0, 4, Charsets.US_ASCII))

        val html = "<html><body><h1>标题</h1><p>内容</p></body></html>".toByteArray(Charsets.UTF_8)
        val htmlPdf = DocxToPdf.convert(ByteArrayInputStream(html), "export.doc")
        assertEquals("%PDF", String(htmlPdf, 0, 4, Charsets.US_ASCII))
    }
}
