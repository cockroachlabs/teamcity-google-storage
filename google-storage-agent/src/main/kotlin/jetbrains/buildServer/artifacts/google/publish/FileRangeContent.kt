

package jetbrains.buildServer.artifacts.google.publish

import com.google.api.client.http.AbstractInputStreamContent
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * The bytes of [file] starting at [offset], the number of leading bytes to skip.
 */
class FileRangeContent(type: String, private val file: File, private val offset: Long = 0) :
    AbstractInputStreamContent(type) {

    override fun getLength(): Long {
        return file.length() - offset
    }

    override fun retrySupported(): Boolean {
        return true
    }

    override fun getInputStream(): InputStream {
        return FileInputStream(this.file).apply {
            if (offset > 0) {
                channel.position(offset)
            }
        }
    }
}
