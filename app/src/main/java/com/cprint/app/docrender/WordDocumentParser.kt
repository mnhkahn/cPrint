package com.cprint.app.docrender

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Magic-byte format sniffer and unified entry point for all supported Word-series formats:
 * - ZIP OOXML (.docx, .docm, .dotx)
 * - ZIP OpenDocument (.odt)
 * - OLE2 Word 97-2003 binary (.doc)
 * - Rich Text Format (.rtf, or RTF saved with .doc extension)
 * - HTML / Word 2003 XML (often exported as .doc by OA / school portals)
 */
internal object WordDocumentParser {

    fun parse(input: InputStream, fileName: String? = null): WordDocument {
        val bytes = input.readBytes()
        if (bytes.isEmpty()) {
            throw DocxToPdf.ConversionException("Word 文档内容为空")
        }
        return parseBytes(bytes, fileName)
    }

    fun parseBytes(bytes: ByteArray, fileName: String? = null): WordDocument {
        return when {
            isZip(bytes) -> parseZipDocument(bytes)
            BinaryDocParser.isOle2(bytes) -> BinaryDocParser.parse(bytes)
            RtfParser.isRtf(bytes) -> RtfParser.parse(bytes)
            HtmlWordParser.isHtmlOrWordXml(bytes) -> HtmlWordParser.parse(bytes)
            else -> throw DocxToPdf.ConversionException(
                "暂不支持该文件格式${fileName?.let { "（$it）" }.orEmpty()}，请确认文件为未加密的 Word（.docx / .doc / .rtf / .odt）文档"
            )
        }
    }

    private fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte() || bytes[2] == 0x07.toByte())

    private fun parseZipDocument(bytes: ByteArray): WordDocument {
        val parts = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) {
                    parts[entry.name.trimStart('/')] = zip.readBytes()
                }
                zip.closeEntry()
            }
        }
        return when {
            parts.containsKey("word/document.xml") -> DocxParser.parse(parts)
            parts.containsKey("content.xml") -> OdtParser.parse(parts)
            else -> throw DocxToPdf.ConversionException("不是有效的 Word 文档（缺少 document.xml）")
        }
    }
}
