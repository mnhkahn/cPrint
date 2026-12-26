package com.cprint.app.docrender

/**
 * Single source of truth for supported Word-family document formats
 * (.docx, .doc, .docm, .dotx, .rtf, .odt).
 */
object WordFormatSupport {

    val SUPPORTED_EXTENSIONS: Set<String> = setOf(
        "docx",
        "doc",
        "docm",
        "dotx",
        "rtf",
        "odt"
    )

    val SUPPORTED_MIME_TYPES: Set<String> = setOf(
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/msword",
        "application/vnd.ms-word",
        "application/vnd.ms-word.document.macroEnabled.12",
        "application/vnd.ms-word.document.macroenabled.12",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
        "application/rtf",
        "text/rtf",
        "application/vnd.oasis.opendocument.text"
    )

    /** MIME filter array for Android document pickers (PDF + images + Word series). */
    val PICKER_MIME_TYPES: Array<String> = arrayOf(
        "application/pdf",
        "image/*",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/msword",
        "application/vnd.ms-word.document.macroEnabled.12",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
        "application/rtf",
        "text/rtf",
        "application/vnd.oasis.opendocument.text"
    )

    fun extensionOf(fileName: String?): String =
        fileName.orEmpty().substringAfterLast('.', "").lowercase()

    fun isWordExtension(fileName: String?): Boolean =
        extensionOf(fileName) in SUPPORTED_EXTENSIONS

    fun isWordMimeType(mimeType: String?): Boolean =
        mimeType != null && mimeType.lowercase() in SUPPORTED_MIME_TYPES.map { it.lowercase() }

    fun isWordDocument(fileName: String?, mimeType: String?): Boolean =
        isWordExtension(fileName) || isWordMimeType(mimeType)

    /** Best-effort canonical MIME type when Android/WeChat sends application/octet-stream. */
    fun canonicalMimeType(fileName: String?, fallbackMime: String?): String {
        return when (extensionOf(fileName)) {
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "doc" -> "application/msword"
            "docm" -> "application/vnd.ms-word.document.macroEnabled.12"
            "dotx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.template"
            "rtf" -> "application/rtf"
            "odt" -> "application/vnd.oasis.opendocument.text"
            else -> fallbackMime ?: "application/octet-stream"
        }
    }
}
