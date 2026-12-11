

package jetbrains.buildServer.artifacts.google.publish

import com.google.api.client.http.AbstractInputStreamContent
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * The file couldn't be opened, so none of its bytes were sent.
 */
class FileOpenException(cause: IOException) : IOException(cause.message, cause)

/**
 * The bytes of [file] from [offset] up to, but not including, [end].
 *
 * Reading stops at [end] even if the file has grown since. The HTTP client sends the length as
 * Content-Length and fails when the body is longer, so a file that is still being written must not
 * be read to its end.
 */
class FileRangeContent(
    type: String,
    private val file: File,
    private val offset: Long,
    private val end: Long
) : AbstractInputStreamContent(type) {

    override fun getLength(): Long {
        return end - offset
    }

    override fun retrySupported(): Boolean {
        return true
    }

    override fun getInputStream(): InputStream {
        val stream = try {
            FileInputStream(this.file).apply {
                if (offset > 0) {
                    channel.position(offset)
                }
            }
        } catch (e: IOException) {
            throw FileOpenException(e)
        }
        return LimitedInputStream(stream, end - offset)
    }

    private class LimitedInputStream(stream: InputStream, private var remaining: Long) : FilterInputStream(stream) {
        override fun read(): Int {
            if (remaining <= 0) {
                return -1
            }
            val b = super.read()
            if (b != -1) {
                remaining--
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) {
                return -1
            }
            val n = super.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) {
                remaining -= n
            }
            return n
        }

        override fun skip(n: Long): Long {
            val skipped = super.skip(minOf(n, remaining))
            remaining -= skipped
            return skipped
        }

        override fun available(): Int {
            return minOf(super.available().toLong(), remaining).toInt()
        }

        override fun markSupported(): Boolean {
            return false
        }
    }
}
