package com.cprint.app.docrender

import java.io.File
import java.io.InputStream

/**
 * Pure-local Word-family document (.docx, .doc, .docm, .dotx, .rtf, .odt) to PDF converter.
 * Zero third-party dependencies, 100% offline, powered by [WordDocumentParser] and [WordToPdfRenderer].
 */
object DocxToPdf {

    class ConversionException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    fun convert(input: InputStream, fileName: String? = null): ByteArray {
        val document = WordDocumentParser.parse(input, fileName)
        if (document.blocks.isEmpty()) throw ConversionException("Word 文档内容为空")
        return WordToPdfRenderer.render(document)
    }

    fun convertToFile(input: InputStream, target: File, fileName: String? = null): File {
        target.writeBytes(convert(input, fileName))
        return target
    }
}
