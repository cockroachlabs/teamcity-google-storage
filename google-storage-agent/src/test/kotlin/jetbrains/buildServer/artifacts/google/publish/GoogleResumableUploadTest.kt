

package jetbrains.buildServer.artifacts.google.publish

import com.google.api.client.http.HttpTransport
import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.http.LowLevelHttpResponse
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import org.testng.Assert.assertEquals
import org.testng.Assert.assertNull
import org.testng.Assert.assertTrue
import org.testng.Assert.fail
import org.testng.SkipException
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.DataProvider
import org.testng.annotations.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class GoogleResumableUploadTest {
    private lateinit var data: ByteArray
    private lateinit var file: File
    private lateinit var gcs: ScriptedTransport
    private var sessionsStarted = 0

    @BeforeMethod
    fun setUp() {
        data = ByteArray(1000) { (it % 251).toByte() }
        file = File.createTempFile("GoogleResumableUploadTest", ".bin")
        file.writeBytes(data)
        gcs = ScriptedTransport()
        sessionsStarted = 0
    }

    @AfterMethod
    fun tearDown() {
        file.delete()
    }

    @Test
    fun uploadsWholeFileInOneRequest() {
        gcs.respond(200)

        val uploaded = newUpload().attempt()

        assertEquals(uploaded, 1000L)
        val put = gcs.requests.single()
        assertEquals(put.method, "PUT")
        assertEquals(put.url, sessionUrl(1))
        assertNull(put.contentRange)
        assertBody(put, 0)
    }

    @Test
    fun uploadsEmptyFile() {
        file.writeBytes(ByteArray(0))
        gcs.respond(200)

        newUpload().attempt()

        val put = gcs.requests.single()
        assertNull(put.contentRange)
        assertEquals(put.body.size, 0)
    }

    @DataProvider
    fun retryableStatusCodes(): Array<Array<Any>> = arrayOf(arrayOf(408), arrayOf(429), arrayOf(500), arrayOf(503))

    @Test(dataProvider = "retryableStatusCodes")
    fun resumesAfterTheLastPersistedByte(statusCode: Int) {
        gcs.respond(statusCode).respond(308, "bytes=0-399").respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(gcs.requests.size, 3)
        assertStatusQuery(gcs.requests[1])
        val resume = gcs.requests[2]
        assertEquals(resume.contentRange, "bytes 400-999/1000")
        assertBody(resume, 400)
        assertEquals(sessionsStarted, 1)
        assertTrue(gcs.requests.all { it.url == sessionUrl(1) })
    }

    @Test
    fun resumesFromTheStartWhenNothingIsPersisted() {
        // GCS leaves out the Range header when it has no bytes of the upload.
        gcs.respond(503).respond(308).respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(gcs.requests.size, 3)
        assertStatusQuery(gcs.requests[1])
        assertNull(gcs.requests[2].contentRange)
        assertBody(gcs.requests[2], 0)
        assertEquals(sessionsStarted, 1)
    }

    @Test
    fun queriesStatusAfterConnectionFailure() {
        gcs.fail().respond(308, "bytes=0-0").respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        upload.attempt()

        assertStatusQuery(gcs.requests[1])
        assertEquals(gcs.requests[2].contentRange, "bytes 1-999/1000")
        assertBody(gcs.requests[2], 1)
    }

    @DataProvider
    fun successStatusCodes(): Array<Array<Any>> = arrayOf(arrayOf(200), arrayOf(201))

    @Test(dataProvider = "successStatusCodes")
    fun finishesWhenStatusQueryReportsUploadComplete(statusCode: Int) {
        // The upload went through, but the connection broke before the response arrived.
        gcs.fail().respond(statusCode)
        val upload = newUpload()

        assertAttemptFails(upload)
        val uploaded = upload.attempt()

        assertEquals(uploaded, 1000L)
        assertEquals(gcs.requests.size, 2)
        assertStatusQuery(gcs.requests[1])
    }

    @Test
    fun uploadsTheFileAsItWasWhenTheSessionStarted() {
        // A log that is still being written grows while it is read.
        gcs.respond(200)
        gcs.beforeBody[0] = { file.appendBytes(ByteArray(500) { 7 }) }

        val uploaded = newUpload().attempt()

        assertEquals(uploaded, 1000L)
        val put = gcs.requests.single()
        assertNull(put.contentRange)
        assertBody(put, 0)
    }

    @Test
    fun keepsTheSessionSizeWhenTheFileGrowsBetweenAttempts() {
        gcs.respond(503).respond(308, "bytes=0-399").respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        file.appendBytes(ByteArray(500) { 7 })
        val uploaded = upload.attempt()

        assertEquals(uploaded, 1000L)
        assertEquals(sessionsStarted, 1)
        assertStatusQuery(gcs.requests[1])
        assertEquals(gcs.requests[2].contentRange, "bytes 400-999/1000")
        assertBody(gcs.requests[2], 400)
    }

    @Test
    fun startsNewSessionWhenTheFileGetsShorter() {
        gcs.respond(503).respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        data = data.copyOf(600)
        file.writeBytes(data)
        val uploaded = upload.attempt()

        assertEquals(uploaded, 600L)
        assertEquals(sessionsStarted, 2)
        assertEquals(gcs.requests.size, 2)
        val put = gcs.requests[1]
        assertEquals(put.url, sessionUrl(2))
        assertNull(put.contentRange)
        assertBody(put, 0)
    }

    @Test
    fun skipsMissingFile() {
        file.delete()

        val uploaded = newUpload().attempt()

        assertNull(uploaded)
        assertEquals(sessionsStarted, 0)
        assertTrue(gcs.requests.isEmpty())
    }

    @Test
    fun skipsFileThatDisappearsBeforeItIsRead() {
        // The file is deleted after the session starts, so there is nothing to retry.
        gcs.beforeBody[0] = { file.delete() }

        val uploaded = newUpload().attempt()

        assertNull(uploaded)
        assertEquals(sessionsStarted, 1)
        assertTrue(gcs.requests.isEmpty())
    }

    @Test
    fun startsNewSessionWhenTheFileCantBeOpened() {
        // The file exists, but can't be read between the session start and the upload.
        file.setReadable(false)
        if (file.canRead()) {
            throw SkipException("file permissions don't apply to this user")
        }
        file.setReadable(true)
        gcs.respond(200)
        gcs.beforeBody[0] = { file.setReadable(false) }
        val upload = newUpload()

        assertAttemptFails(upload)
        file.setReadable(true)
        val uploaded = upload.attempt()

        assertEquals(uploaded, 1000L)
        assertEquals(sessionsStarted, 2)
        // The failed attempt sent no body, so the transport didn't record it.
        val put = gcs.requests.single()
        assertEquals(put.url, sessionUrl(2))
        assertNull(put.contentRange)
        assertBody(put, 0)
    }

    @Test
    fun skipsFileDeletedAfterAFailedAttempt() {
        gcs.fail()
        val upload = newUpload()

        assertAttemptFails(upload)
        file.delete()
        val uploaded = upload.attempt()

        assertNull(uploaded)
        assertEquals(gcs.requests.size, 1)
    }

    @Test
    fun retriesStatusQueryUntilItAnswers() {
        gcs.fail().fail().respond(503).respond(308, "bytes=0-499").respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        assertAttemptFails(upload)
        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(gcs.requests.size, 5)
        gcs.requests.subList(1, 4).forEach { assertStatusQuery(it) }
        assertEquals(gcs.requests[4].contentRange, "bytes 500-999/1000")
        assertBody(gcs.requests[4], 500)
        assertEquals(sessionsStarted, 1)
    }

    @Test
    fun resumesAfterIncompleteResponse() {
        gcs.respond(308, "bytes=0-599").respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(gcs.requests.size, 2)
        assertEquals(gcs.requests[1].contentRange, "bytes 600-999/1000")
        assertBody(gcs.requests[1], 600)
    }

    @Test
    fun finalizesWhenEveryByteIsPersisted() {
        gcs.respond(503).respond(308, "bytes=0-999").respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(gcs.requests.size, 3)
        assertEquals(gcs.requests[2].contentRange, "bytes */1000")
        assertEquals(gcs.requests[2].body.size, 0)
    }

    @DataProvider
    fun sessionGoneStatusCodes(): Array<Array<Any>> = arrayOf(arrayOf(404), arrayOf(410))

    @Test(dataProvider = "sessionGoneStatusCodes")
    fun startsNewSessionWhenStatusQueryReportsSessionGone(statusCode: Int) {
        gcs.respond(503).respond(statusCode).respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(sessionsStarted, 2)
        assertEquals(gcs.requests.size, 3)
        assertEquals(gcs.requests[1].url, sessionUrl(1))
        val put = gcs.requests[2]
        assertEquals(put.url, sessionUrl(2))
        assertNull(put.contentRange)
        assertBody(put, 0)
    }

    @Test(dataProvider = "sessionGoneStatusCodes")
    fun startsNewSessionWhenUploadReportsSessionGone(statusCode: Int) {
        gcs.respond(statusCode).respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(sessionsStarted, 2)
        assertEquals(gcs.requests[1].url, sessionUrl(2))
        assertNull(gcs.requests[1].contentRange)
        assertBody(gcs.requests[1], 0)
    }

    @Test
    fun startsNewSessionFromTheStartAfterClientError() {
        // A session that had persisted bytes must not leak its offset into the new session.
        gcs.respond(308, "bytes=0-299").respond(400).respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(sessionsStarted, 2)
        assertEquals(gcs.requests[1].contentRange, "bytes 300-999/1000")
        val put = gcs.requests[2]
        assertEquals(put.url, sessionUrl(2))
        assertNull(put.contentRange)
        assertBody(put, 0)
    }

    @Test
    fun startsNewSessionWhenStatusQueryGetsClientError() {
        gcs.respond(503).respond(400).respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(sessionsStarted, 2)
        assertEquals(gcs.requests.size, 3)
        assertStatusQuery(gcs.requests[1])
        assertEquals(gcs.requests[2].url, sessionUrl(2))
        assertBody(gcs.requests[2], 0)
    }

    @Test
    fun startsNewSessionWhenRangeIsInvalid() {
        gcs.respond(503).respond(308, "bytes=0-5000").respond(200)
        val upload = newUpload()

        assertAttemptFails(upload)
        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(sessionsStarted, 2)
        assertEquals(gcs.requests[2].url, sessionUrl(2))
        assertBody(gcs.requests[2], 0)
    }

    @Test
    fun retriesFailedSessionStart() {
        var calls = 0
        val upload = GoogleResumableUpload(gcs.createRequestFactory(), file, CONTENT_TYPE) {
            calls++
            if (calls == 1) {
                throw IOException("TeamCity server unavailable")
            }
            sessionUrl(calls)
        }
        gcs.respond(200)

        assertAttemptFails(upload)
        upload.attempt()

        assertEquals(calls, 2)
        assertEquals(gcs.requests.single().url, sessionUrl(2))
    }

    @DataProvider
    fun rangeHeaders(): Array<Array<Any?>> = arrayOf(
        arrayOf(null, 0L),
        arrayOf("", 0L),
        arrayOf("bytes=0-0", 1L),
        arrayOf("bytes=0-399", 400L),
        arrayOf("bytes=0-999", 1000L)
    )

    @Test(dataProvider = "rangeHeaders")
    fun convertsRangeHeaderToPersistedBytes(range: String?, expected: Long) {
        assertEquals(GoogleResumableUpload.getPersistedBytes(range, 1000), expected)
    }

    @DataProvider
    fun invalidRangeHeaders(): Array<Array<Any>> = arrayOf(
        arrayOf("bytes=0-1000"),
        arrayOf("bytes=10-99"),
        arrayOf("bytes=0-"),
        arrayOf("0-99")
    )

    @Test(dataProvider = "invalidRangeHeaders", expectedExceptions = [IOException::class])
    fun rejectsInvalidRangeHeader(range: String) {
        GoogleResumableUpload.getPersistedBytes(range, 1000)
    }

    private fun newUpload() = GoogleResumableUpload(gcs.createRequestFactory(), file, CONTENT_TYPE) {
        sessionsStarted++
        sessionUrl(sessionsStarted)
    }

    private fun sessionUrl(n: Int) = "https://storage.googleapis.com/upload/storage/v1/b/bucket/o?upload_id=session-$n"

    private fun assertAttemptFails(upload: GoogleResumableUpload) {
        try {
            upload.attempt()
        } catch (e: IOException) {
            return
        }
        fail("expected the upload attempt to fail")
    }

    private fun assertStatusQuery(request: Recorded) {
        assertEquals(request.method, "PUT")
        assertEquals(request.contentRange, "bytes */1000")
        assertEquals(request.body.size, 0)
    }

    private fun assertBody(request: Recorded, offset: Int) {
        val expected = data.copyOfRange(offset, data.size)
        assertTrue(
            request.body.contentEquals(expected),
            "expected ${expected.size} bytes from offset $offset, got ${request.body.size} bytes"
        )
    }

    class Recorded(val method: String, val url: String, val contentRange: String?, val body: ByteArray)

    /**
     * Records every request and answers with the next scripted response, standing in for GCS.
     */
    class ScriptedTransport : HttpTransport() {
        val requests = mutableListOf<Recorded>()
        private val responses = ArrayDeque<() -> LowLevelHttpResponse>()

        // Actions to run before the body of the request with that index is read.
        val beforeBody = mutableMapOf<Int, () -> Unit>()

        fun respond(statusCode: Int, range: String? = null) = apply {
            responses.add {
                MockLowLevelHttpResponse().setStatusCode(statusCode).apply {
                    if (range != null) {
                        addHeader("Range", range)
                    }
                }
            }
        }

        fun fail() = apply {
            responses.add { throw IOException("Connection reset") }
        }

        override fun buildRequest(method: String, url: String): LowLevelHttpRequest =
            object : MockLowLevelHttpRequest(url) {
                override fun execute(): LowLevelHttpResponse {
                    beforeBody.remove(requests.size)?.invoke()
                    val body = ByteArrayOutputStream().also { streamingContent?.writeTo(it) }.toByteArray()
                    requests.add(Recorded(method, url, getFirstHeaderValue("Content-Range"), body))
                    // The JDK client sends Content-Length up front and fails when the body doesn't match it.
                    if (streamingContent != null && contentLength >= 0) {
                        if (body.size > contentLength) {
                            throw IOException("too many bytes written")
                        }
                        if (body.size < contentLength) {
                            throw IOException("insufficient data written")
                        }
                    }
                    val next = responses.removeFirstOrNull() ?: throw AssertionError("Unexpected request: $method $url")
                    return next()
                }
            }
    }

    companion object {
        private const val CONTENT_TYPE = "application/octet-stream"
    }
}
