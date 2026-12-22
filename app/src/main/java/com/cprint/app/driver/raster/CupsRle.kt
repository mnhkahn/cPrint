package com.cprint.app.driver.raster

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * Encoder for the run-length format libcups applies to every `RaS2` stream it reads
 * (the "modified PackBits" in _cupsRasterReadPixels): a line group starts with
 * `repeatRows - 1`, followed once by the PackBits pixels of that row.
 */
class CupsRle(private val bytesPerLine: Int, private val bytesPerPixel: Int) {
    private var previous: ByteArray? = null
    private var repeatRows = 0
    private val row = ByteArray(bytesPerLine)

    /** Call with rows in feed order; buffers identical rows to emit them as one group. */
    fun writeRow(source: ByteArray, offset: Int, out: OutputStream) {
        System.arraycopy(source, offset, row, 0, bytesPerLine)
        val prev = previous
        if (prev != null && prev.contentEquals(row)) {
            if (repeatRows < 256) {
                repeatRows++
                return
            }
            flush(out)
        }
        flush(out)
        previous = row.copyOf()
        repeatRows = 1
    }

    fun flush(out: OutputStream) {
        val prev = previous ?: return
        out.write(repeatRows - 1)
        out.write(packBits(prev))
        previous = null
        repeatRows = 0
    }

    private fun samePixel(line: ByteArray, a: Int, b: Int): Boolean {
        val pa = a * bytesPerPixel
        val pb = b * bytesPerPixel
        for (k in 0 until bytesPerPixel) if (line[pa + k] != line[pb + k]) return false
        return true
    }

    internal fun packBits(line: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytesPerLine / 4 + 16)
        val pixels = line.size / bytesPerPixel
        var i = 0
        while (i < pixels) {
            var run = 1
            while (i + run < pixels && run < 128 && samePixel(line, i, i + run)) run++
            if (run >= 2) {
                out.write(run - 1)
                out.write(line, i * bytesPerPixel, bytesPerPixel)
                i += run
                continue
            }
            var literal = 1
            while (i + literal < pixels && literal < 128 && !samePixel(line, i + literal - 1, i + literal)) literal++
            if (i + literal < pixels && literal < 128 && samePixel(line, i + literal - 1, i + literal)) literal--
            if (literal <= 1) {
                out.write(0)
                out.write(line, i * bytesPerPixel, bytesPerPixel)
                i += 1
            } else {
                out.write(257 - literal)
                out.write(line, i * bytesPerPixel, literal * bytesPerPixel)
                i += literal
            }
        }
        return out.toByteArray()
    }
}
