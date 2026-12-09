

package jetbrains.buildServer.serverSide.artifacts.google.signedUrl

import com.google.auth.oauth2.ServiceAccountCredentials
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.HttpMethod
import com.google.cloud.storage.StorageOptions
import jetbrains.buildServer.serverSide.artifacts.google.GoogleConstants
import jetbrains.buildServer.serverSide.artifacts.google.GoogleContentTypes
import org.testng.Assert.assertEquals
import org.testng.Assert.assertFalse
import org.testng.Assert.assertTrue
import org.testng.annotations.Test
import java.net.URL
import java.net.URLDecoder
import java.security.KeyPairGenerator
import java.util.concurrent.TimeUnit

class SignUrlOptionsTest {
    // Signs locally with a throwaway key; nothing here talks to GCS.
    private val storage = StorageOptions.newBuilder()
        .setProjectId("test-project")
        .setCredentials(
            ServiceAccountCredentials.newBuilder()
                .setClientEmail("signer@test-project.iam.gserviceaccount.com")
                .setPrivateKey(KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.genKeyPair().private)
                .build()
        )
        .build()
        .service

    @Test
    fun getUrlCarriesResponseContentType() {
        val query = sign(
            HttpMethod.GET,
            mapOf(GoogleConstants.RESPONSE_CONTENT_TYPE to GoogleContentTypes.TEXT_PLAIN_UTF8)
        )

        assertEquals(query["response-content-type"], GoogleContentTypes.TEXT_PLAIN_UTF8)
        assertTrue(query.containsKey("X-Goog-Signature"))
    }

    @Test
    fun getUrlWithoutResponseContentType() {
        val query = sign(HttpMethod.GET, emptyMap())

        assertFalse(query.containsKey("response-content-type"))
        assertTrue(query.containsKey("X-Goog-Signature"))
    }

    @Test
    fun postUrlIgnoresResponseContentType() {
        val query = sign(
            HttpMethod.POST,
            mapOf(
                "contentType" to "application/zip",
                GoogleConstants.RESPONSE_CONTENT_TYPE to GoogleContentTypes.TEXT_PLAIN_UTF8
            )
        )

        assertFalse(query.containsKey("response-content-type"))
        assertTrue(query.getValue("X-Goog-SignedHeaders").contains("x-goog-resumable"))
    }

    private fun sign(httpMethod: HttpMethod, parameters: Map<String, String>): Map<String, String> {
        val options = getSignUrlOptions(httpMethod, parameters)
        val blobInfo = BlobInfo.newBuilder("bucket", "Project_Build/123/logs/test.log")
            .setContentType(parameters["contentType"])
            .build()
        val url = storage.signUrl(
            blobInfo,
            60,
            TimeUnit.SECONDS,
            *options.toTypedArray()
        )
        return parseQuery(url)
    }

    private fun parseQuery(url: URL): Map<String, String> =
        url.query.split('&').associate {
            val (name, value) = it.split('=', limit = 2)
            URLDecoder.decode(name, "UTF-8") to URLDecoder.decode(value, "UTF-8")
        }
}
