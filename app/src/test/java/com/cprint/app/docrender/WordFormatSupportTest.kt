package com.cprint.app.docrender

import android.app.Application
import android.content.Intent
import android.net.Uri
import com.cprint.app.domain.model.RecentDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class WordFormatSupportTest {

    @Test fun `recognizes supported Word series extensions and excludes wps`() {
        for (name in listOf("a.docx", "b.DOC", "c.docm", "d.dotx", "e.rtf", "f.ODT")) {
            assertTrue("Expected $name to be supported", WordFormatSupport.isWordDocument(name, "application/octet-stream"))
        }
        for (name in listOf("a.wps", "b.pdf", "c.png", "d.xlsx", "e.pptx")) {
            assertFalse("Expected $name NOT to be Word", WordFormatSupport.isWordDocument(name, "application/octet-stream"))
        }
    }

    @Test fun `RecentDocument distinguishes Word files from PDFs even when rendered URI is PDF`() {
        val word = RecentDocument(
            name = "劳动合同.docx",
            uri = "content://com.cprint.app.fileprovider/internal_files/imported-documents/abc",
            type = "application/pdf",
            size = 2048,
            pageCount = 3
        )
        assertTrue(word.isWord())
        assertFalse(word.isPdf())
        assertFalse(word.isImage())

        val pdf = word.copy(name = "发票.pdf")
        assertFalse(pdf.isWord())
        assertTrue(pdf.isPdf())
    }

    @Test fun `AndroidManifest registers MainActivity as handler for Word MIME types and extensions`() {
        val pm = RuntimeEnvironment.getApplication().packageManager
        val mainName = "com.cprint.app.presentation.main.MainActivity"

        fun matches(intent: Intent): Boolean =
            pm.queryIntentActivities(intent, 0).any { it.activityInfo.name == mainName }

        // Standard MIME types
        val mimeCases = listOf(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/msword",
            "application/vnd.ms-word.document.macroEnabled.12",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
            "application/rtf",
            "text/rtf",
            "application/vnd.oasis.opendocument.text"
        )
        for (mime in mimeCases) {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("content://com.example.files/doc"), mime)
            }
            assertTrue("ACTION_VIEW should match $mime", matches(viewIntent))

            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
            }
            assertTrue("ACTION_SEND should match $mime", matches(sendIntent))
        }

        // Extension matching under application/octet-stream (WeChat / QQ / file manager fallback)
        for (uri in listOf(
            "content://com.tencent.mm.external.fileprovider/Download/合同.docx",
            "content://com.example/files/报告.v2.doc",
            "content://com.example/files/说明.rtf",
            "content://com.example/files/文档.odt"
        )) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uri), "application/octet-stream")
            }
            assertTrue("ACTION_VIEW octet-stream should match $uri", matches(intent))
        }

        // file:// URI without explicit MIME type
        val fileIntent = Intent(Intent.ACTION_VIEW, Uri.parse("file:///sdcard/Download/计划.docx"))
        assertTrue("ACTION_VIEW file:// .docx should match", matches(fileIntent))

        // Must NOT falsely hijack .wps under octet-stream
        val wpsIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse("content://com.example/files/old.wps"), "application/octet-stream")
        }
        assertFalse("ACTION_VIEW octet-stream must not claim .wps", matches(wpsIntent))
    }

    @Test fun `canonicalMimeType resolves Word extensions accurately`() {
        assertEquals(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            WordFormatSupport.canonicalMimeType("test.docx", "application/octet-stream")
        )
        assertEquals("application/msword", WordFormatSupport.canonicalMimeType("test.doc", null))
        assertEquals("application/rtf", WordFormatSupport.canonicalMimeType("test.rtf", null))
        assertEquals("application/vnd.oasis.opendocument.text", WordFormatSupport.canonicalMimeType("test.odt", null))
    }
}
