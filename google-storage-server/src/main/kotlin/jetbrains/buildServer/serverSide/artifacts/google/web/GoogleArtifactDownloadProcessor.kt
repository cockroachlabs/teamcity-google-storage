

package jetbrains.buildServer.serverSide.artifacts.google.web

import com.google.cloud.storage.HttpMethod
import com.google.cloud.storage.StorageException
import com.intellij.openapi.diagnostic.Logger
import jetbrains.buildServer.serverSide.BuildPromotion
import jetbrains.buildServer.serverSide.TeamCityProperties
import jetbrains.buildServer.serverSide.artifacts.StoredBuildArtifactInfo
import jetbrains.buildServer.serverSide.artifacts.google.GoogleConstants
import jetbrains.buildServer.serverSide.artifacts.google.GoogleContentTypes
import jetbrains.buildServer.serverSide.artifacts.google.GoogleUtils
import jetbrains.buildServer.serverSide.artifacts.google.signedUrl.GoogleSignedUrlProvider
import jetbrains.buildServer.web.openapi.artifacts.ArtifactDownloadProcessor
import org.springframework.http.HttpHeaders
import java.io.IOException
import javax.servlet.http.HttpServletRequest
import javax.servlet.http.HttpServletResponse

class GoogleArtifactDownloadProcessor(private val signedUrlProvider: GoogleSignedUrlProvider) : ArtifactDownloadProcessor {

    override fun processDownload(artifactInfo: StoredBuildArtifactInfo,
                                 buildPromotion: BuildPromotion,
                                 request: HttpServletRequest,
                                 response: HttpServletResponse): Boolean {
        val artifactData = artifactInfo.artifactData
                ?: throw IOException("Can not process artifact download request for a folder")

        val path = GoogleUtils.getArtifactPath(artifactInfo.commonProperties, artifactData.path)
        val parameters = getResponseContentType(path)?.let {
            artifactInfo.storageSettings + (GoogleConstants.RESPONSE_CONTENT_TYPE to it)
        } ?: artifactInfo.storageSettings

        val result = try {
            signedUrlProvider.getSignedUrl(HttpMethod.GET, path, parameters)
        } catch (e: StorageException) {
            val errorType = if (e.isRetryable) "intermittent" else ""
            val message = "Failed to get signed URL for blob $path due to $errorType Google Cloud Storage error, try to access it later"
            LOG.infoAndDebugDetails(message, e)

            response.status = HttpServletResponse.SC_BAD_GATEWAY
            response.sendError(HttpServletResponse.SC_BAD_GATEWAY, e.message)

            return true
        } catch (e: Throwable) {
            val message = "Failed to get signed URL for blob $path from Google Cloud Storage due to unexpected error"
            LOG.warnAndDebugDetails(message, e)
            throw IOException(message + ": " + e.message, e)
        }

        response.setHeader(HttpHeaders.CACHE_CONTROL, "max-age=" + result.second)
        response.sendRedirect(result.first)

        return true
    }

    override fun getType() = GoogleConstants.STORAGE_TYPE

    // Serve plain-text artifacts as text even when they were stored as application/octet-stream.
    private fun getResponseContentType(path: String): String? {
        if (!TeamCityProperties.getBooleanOrTrue(GoogleConstants.SIGNED_URL_RESPONSE_CONTENT_TYPE_ENABLED)) {
            return null
        }
        return GoogleContentTypes.getTextContentType(path)
    }

    companion object {
        private val LOG = Logger.getInstance(GoogleArtifactDownloadProcessor::class.java.name)
    }
}