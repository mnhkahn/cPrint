package com.cprint.app.driver.ipp

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Minimal IPP/2.0 encoder for the one operation an IPP Everywhere printer needs:
 * Print-Job with an image/pwg-raster document, plus response status decoding.
 * Wire format per RFC 8010; operation semantics per RFC 8011.
 */
object IppEncoder {
    const val OPERATION_PRINT_JOB = 0x0002
    const val VERSION_2_0 = 0x0200

    // delimiter tags
    private const val TAG_OPERATION_ATTRIBUTES = 0x01
    private const val TAG_JOB_ATTRIBUTES = 0x02
    private const val TAG_END = 0x03

    // value tags
    private const val TAG_CHARSET = 0x47
    private const val TAG_NATURAL_LANGUAGE = 0x48
    private const val TAG_URI = 0x45
    private const val TAG_NAME_WITHOUT_LANGUAGE = 0x42
    private const val TAG_KEYWORD = 0x44
    private const val TAG_BOOLEAN = 0x22
    private const val TAG_MIME_MEDIA_TYPE = 0x49
    private const val TAG_INTEGER = 0x21

    /** IPP content for one Print-Job: request attributes followed by [document]. */
    fun printJob(
        printerUri: String,
        jobName: String,
        userName: String,
        copies: Int,
        document: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream(document.size + 512)
        out.write(byteArrayOf(
            (VERSION_2_0 shr 8).toByte(), VERSION_2_0.toByte(),
            (OPERATION_PRINT_JOB shr 8).toByte(), OPERATION_PRINT_JOB.toByte(),
            0, 0, 0, 1 // request-id 1
        ))
        out.write(TAG_OPERATION_ATTRIBUTES)
        charset(out, "attributes-charset", "utf-8")
        naturalLanguage(out, "attributes-natural-language", "en")
        uri(out, "printer-uri", printerUri)
        name(out, "requesting-user-name", userName)
        name(out, "job-name", jobName)
        boolean(out, "ipp-attribute-fidelity", false)
        mime(out, "document-format", "image/pwg-raster")
        if (copies > 1) {
            out.write(TAG_JOB_ATTRIBUTES)
            integer(out, "copies", copies)
        }
        out.write(TAG_END)
        out.write(document)
        return out.toByteArray()
    }

    /** Status code from a Print-Job response, or null when the frame is malformed. */
    fun responseStatusCode(response: ByteArray): Int? {
        if (response.size < 8) return null
        return ((response[2].toInt() and 0xff) shl 8) or (response[3].toInt() and 0xff)
    }

    /** True for the four "successful" IPP status families (0x0000-0x0006 informational ok). */
    fun isOk(status: Int): Boolean = status == 0x0000 || (status in 0x0001..0x0006)

    fun statusText(status: Int): String = when (status) {
        0x0000 -> "成功"
        0x0001 -> "成功（详细信息）"
        0x0003 -> "打印机接受任务，尚未排队"
        0x0004 -> "任务已排队"
        0x0005 -> "任务处理中"
        0x0006 -> "任务已完成"
        0x0400 -> "错误：请求错误（客户端）"
        0x0401 -> "错误：禁止访问"
        0x0404 -> "错误：客户端不支持"
        0x0408 -> "错误：请求实体过大"
        0x0500 -> "错误：内部错误（打印机）"
        0x0503 -> "错误：服务不可用（打印机忙）"
        0x0531 -> "错误：打印机不支持的属性"
        else -> "IPP 状态 0x" + Integer.toHexString(status)
    }

    // ---------- attribute writers ----------

    private fun attribute(out: OutputStream, tag: Int, name: String, value: ByteArray) {
        val nameBytes = name.toByteArray(Charsets.US_ASCII)
        out.write(byteArrayOf(tag.toByte()))
        out.write(byteArrayOf((nameBytes.size shr 8).toByte(), nameBytes.size.toByte()))
        out.write(nameBytes)
        out.write(byteArrayOf((value.size shr 8).toByte(), value.size.toByte()))
        out.write(value)
    }

    private fun charset(out: OutputStream, name: String, value: String) =
        attribute(out, TAG_CHARSET, name, value.toByteArray(Charsets.US_ASCII))

    private fun naturalLanguage(out: OutputStream, name: String, value: String) =
        attribute(out, TAG_NATURAL_LANGUAGE, name, value.toByteArray(Charsets.US_ASCII))

    private fun uri(out: OutputStream, name: String, value: String) =
        attribute(out, TAG_URI, name, value.toByteArray(Charsets.US_ASCII))

    private fun name(out: OutputStream, name: String, value: String) =
        attribute(out, TAG_NAME_WITHOUT_LANGUAGE, name, value.toByteArray(Charsets.US_ASCII))

    private fun keyword(out: OutputStream, name: String) =
        attribute(out, TAG_KEYWORD, name, ByteArray(0))

    private fun boolean(out: OutputStream, name: String, value: Boolean) =
        attribute(out, TAG_BOOLEAN, name, byteArrayOf((if (value) 1 else 0).toByte()))

    private fun mime(out: OutputStream, name: String, value: String) =
        attribute(out, TAG_MIME_MEDIA_TYPE, name, value.toByteArray(Charsets.US_ASCII))

    private fun integer(out: OutputStream, name: String, value: Int) =
        attribute(out, TAG_INTEGER, name, byteArrayOf(
            (value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte()
        ))
}
