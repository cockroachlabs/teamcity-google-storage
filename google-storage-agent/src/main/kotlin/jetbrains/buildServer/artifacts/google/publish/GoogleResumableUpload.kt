

package jetbrains.buildServer.artifacts.google.publish

import com.google.api.client.http.EmptyContent
import com.google.api.client.http.GenericUrl
import com.google.api.client.http.HttpContent
import com.google.api.client.http.HttpRequestFactory
import com.google.api.client.http.HttpResponse
import java.io.File
import java.io.IOException

/**
 * Uploads one file through a Google Cloud Storage resumable upload session.
 *
 * Each [attempt] either finishes the upload or throws, and the caller retries.
 * When an attempt fails in a way that may have left part of the file in the
 * session, the next attempt asks GCS how many bytes it has persisted and sends
 * only the rest. When the session itself is unusable, the next attempt starts a
 * new one with [startSession] and uploads from the first byte.
 *
 * See https://cloud.google.com/storage/docs/performing-resumable-uploads
 */
class GoogleResumableUpload(
    private val requestFactory: HttpRequestFactory,
    private val file: File,
    private val contentType: String,
    private val startSession: () -> String
) {
    private var sessionUrl: String? = null

    // The number of leading bytes of the file that GCS has persisted in the current session.
    private var persistedBytes = 0L

    // Set when an attempt failed without telling us how much of the file GCS has,
    // so the next attempt must ask before sending more.
    private var statusUnknown = false

    fun attempt() {
        val fileLength = file.length()

        val currentUrl = sessionUrl
        if (currentUrl != null && statusUnknown && queryStatus(currentUrl, fileLength)) {
            return
        }

        val url = sessionUrl ?: startNewSession()
        upload(url, fileLength)
    }

    private fun startNewSession(): String {
        persistedBytes = 0
        statusUnknown = false
        return startSession().also { sessionUrl = it }
    }

    private fun resetSession() {
        sessionUrl = null
        persistedBytes = 0
        statusUnknown = false
    }

    /**
     * Asks GCS how much of the file the session has. Returns true when the upload is already complete.
     */
    private fun queryStatus(url: String, fileLength: Long): Boolean {
        val response = execute(url, EmptyContent(), "bytes */$fileLength")
        try {
            val statusCode = response.statusCode
            when {
                response.isSuccessStatusCode -> {
                    statusUnknown = false
                    return true
                }
                statusCode == RESUME_INCOMPLETE -> {
                    updatePersistedBytes(response, fileLength)
                    statusUnknown = false
                    return false
                }
                isSessionGone(statusCode) -> {
                    resetSession()
                    return false
                }
                isRetryable(statusCode) -> throw IOException("Can't get upload status: ${describe(response)}")
                else -> {
                    resetSession()
                    throw IOException("Can't get upload status: ${describe(response)}")
                }
            }
        } finally {
            response.disconnect()
        }
    }

    private fun upload(url: String, fileLength: Long) {
        val offset = persistedBytes
        val content: HttpContent
        val contentRange: String?
        when {
            offset == 0L -> {
                content = FileRangeContent(contentType, file)
                contentRange = null
            }
            offset < fileLength -> {
                content = FileRangeContent(contentType, file, offset)
                contentRange = "bytes $offset-${fileLength - 1}/$fileLength"
            }
            else -> {
                // GCS has every byte but hasn't finalized the object; tell it the total size.
                content = EmptyContent()
                contentRange = "bytes */$fileLength"
            }
        }

        val response = try {
            execute(url, content, contentRange)
        } catch (e: IOException) {
            // The connection broke mid-request; GCS may have persisted part of what we sent.
            statusUnknown = true
            throw e
        }

        try {
            val statusCode = response.statusCode
            when {
                response.isSuccessStatusCode -> return
                statusCode == RESUME_INCOMPLETE -> {
                    updatePersistedBytes(response, fileLength)
                    throw IOException("Upload incomplete: $persistedBytes of $fileLength bytes persisted")
                }
                isSessionGone(statusCode) -> {
                    resetSession()
                    throw IOException("Upload session expired: ${describe(response)}")
                }
                isRetryable(statusCode) -> {
                    statusUnknown = true
                    throw IOException("Upload failed: ${describe(response)}")
                }
                else -> {
                    resetSession()
                    throw IOException("Invalid response code $statusCode. Response body:\n" + response.parseAsString())
                }
            }
        } finally {
            response.disconnect()
        }
    }

    private fun updatePersistedBytes(response: HttpResponse, fileLength: Long) {
        try {
            persistedBytes = getPersistedBytes(response.headers.range, fileLength)
        } catch (e: IOException) {
            // We can't tell where to resume, so start over in a new session.
            resetSession()
            throw e
        }
    }

    private fun execute(url: String, content: HttpContent, contentRange: String?): HttpResponse {
        val request = requestFactory.buildPutRequest(GenericUrl(url), content).apply {
            // Status codes are handled above, and GCS uses 308 without a Location header for "resume incomplete".
            throwExceptionOnExecuteError = false
            followRedirects = false
            if (contentRange != null) {
                headers.contentRange = contentRange
            }
        }
        return request.execute()
    }

    companion object {
        private const val RESUME_INCOMPLETE = 308
        private val RANGE_HEADER = Regex("""bytes=0-(\d+)""")

        /**
         * Converts the Range header of a 308 response into the number of bytes persisted.
         * GCS reports the last persisted byte index, and leaves the header out when it has nothing.
         */
        internal fun getPersistedBytes(range: String?, fileLength: Long): Long {
            if (range.isNullOrBlank()) {
                return 0
            }
            val match = RANGE_HEADER.matchEntire(range.trim())
                ?: throw IOException("Unexpected Range header in upload status response: $range")
            val persisted = match.groupValues[1].toLong() + 1
            if (persisted > fileLength) {
                throw IOException("Upload status reports $persisted bytes persisted, but the file has $fileLength")
            }
            return persisted
        }

        private fun isSessionGone(statusCode: Int) = statusCode == 404 || statusCode == 410

        private fun isRetryable(statusCode: Int) = statusCode == 408 || statusCode == 429 || statusCode >= 500

        private fun describe(response: HttpResponse) = "${response.statusMessage} (HTTP ${response.statusCode})"
    }
}
