package com.cprint.app.docrender

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class DocxToPdfTest {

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
}
