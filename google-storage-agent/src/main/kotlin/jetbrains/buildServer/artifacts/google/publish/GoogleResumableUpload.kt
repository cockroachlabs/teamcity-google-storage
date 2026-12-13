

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
 * The size of the upload is the file's length when the session starts, and stays
 * the same for every attempt in that session. A file that is still being written
 * is uploaded as it was at that point; bytes added later are left out. A file
 * that becomes shorter than that size is uploaded again in a new session.
 *
 * A file that doesn't exist when a session would start, or is deleted before
 * it is read, isn't uploaded at all. A file that exists but can't be opened is
 * uploaded again in a new session: we can't finish a session with bytes we
 * never read.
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

    // The number of bytes the current session uploads.
    private var uploadSize = 0L

    // The number of leading bytes of the file that GCS has persisted in the current session.
    private var persistedBytes = 0L

    // Set when an attempt failed without telling us how much of the file GCS has,
    // so the next attempt must ask before sending more.
    private var statusUnknown = false

    /**
     * Returns the number of bytes uploaded once the upload is complete,
     * or null when the file doesn't exist, so there is nothing to upload.
     */
    fun attempt(): Long? {
        if (sessionUrl != null && file.length() < uploadSize) {
            // The session can't be finished: the file no longer has the bytes it promised GCS.
            resetSession()
        }

        val currentUrl = sessionUrl
        if (currentUrl != null && statusUnknown && queryStatus(currentUrl)) {
            return uploadSize
        }

        val url = sessionUrl ?: startNewSession() ?: return null
        try {
            upload(url)
        } catch (e: IOException) {
            if (isFileOpenFailure(e) && !file.isFile) {
                return null
            }
            throw e
        }
        return uploadSize
    }

    private fun startNewSession(): String? {
        // File.length() is 0 for a file that doesn't exist, and a session for 0 bytes ends as an empty object.
        if (!file.isFile) {
            return null
        }
        persistedBytes = 0
        statusUnknown = false
        uploadSize = file.length()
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
    private fun queryStatus(url: String): Boolean {
        val response = execute(url, EmptyContent(), "bytes */$uploadSize")
        try {
            val statusCode = response.statusCode
            when {
                response.isSuccessStatusCode -> {
                    statusUnknown = false
                    return true
                }
                statusCode == RESUME_INCOMPLETE -> {
                    updatePersistedBytes(response)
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

    private fun upload(url: String) {
        val offset = persistedBytes
        val content: HttpContent
        val contentRange: String?
        when {
            offset == 0L -> {
                content = FileRangeContent(contentType, file, 0, uploadSize)
                contentRange = null
            }
            offset < uploadSize -> {
                content = FileRangeContent(contentType, file, offset, uploadSize)
                contentRange = "bytes $offset-${uploadSize - 1}/$uploadSize"
            }
            else -> {
                // GCS has every byte but hasn't finalized the object; tell it the total size.
                content = EmptyContent()
                contentRange = "bytes */$uploadSize"
            }
        }

        val response = try {
            execute(url, content, contentRange)
        } catch (e: IOException) {
            if (isFileOpenFailure(e)) {
                // We sent none of the file. Asking GCS for the status of this session could finish it
                // with bytes we never read, so start over.
                resetSession()
            } else {
                // The connection broke mid-request; GCS may have persisted part of what we sent.
                statusUnknown = true
            }
            throw e
        }

        try {
            val statusCode = response.statusCode
            when {
                response.isSuccessStatusCode -> return
                statusCode == RESUME_INCOMPLETE -> {
                    updatePersistedBytes(response)
                    throw IOException("Upload incomplete: $persistedBytes of $uploadSize bytes persisted")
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

    private fun updatePersistedBytes(response: HttpResponse) {
        try {
            persistedBytes = getPersistedBytes(response.headers.range, uploadSize)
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
        internal fun getPersistedBytes(range: String?, uploadSize: Long): Long {
            if (range.isNullOrBlank()) {
                return 0
            }
            val match = RANGE_HEADER.matchEntire(range.trim())
                ?: throw IOException("Unexpected Range header in upload status response: $range")
            val persisted = match.groupValues[1].toLong() + 1
            if (persisted > uploadSize) {
                throw IOException("Upload status reports $persisted bytes persisted, but the upload has $uploadSize")
            }
            return persisted
        }

        // The HTTP client may wrap what the content throws, so look through the causes.
        private fun isFileOpenFailure(e: Throwable) = generateSequence(e) { it.cause }.any { it is FileOpenException }

        private fun isSessionGone(statusCode: Int) = statusCode == 404 || statusCode == 410

        private fun isRetryable(statusCode: Int) = statusCode == 408 || statusCode == 429 || statusCode >= 500

        private fun describe(response: HttpResponse) = "${response.statusMessage} (HTTP ${response.statusCode})"
    }
}
