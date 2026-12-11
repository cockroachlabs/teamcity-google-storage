

package jetbrains.buildServer.artifacts.google.publish

import com.google.api.client.http.ByteArrayContent
import com.google.api.client.http.EmptyContent
import com.google.api.client.http.GenericUrl
import com.google.api.client.http.HttpBackOffUnsuccessfulResponseHandler
import com.google.api.client.http.HttpResponse
import com.google.api.client.http.HttpTransport
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.util.ExponentialBackOff
import com.intellij.openapi.diagnostic.Logger
import jetbrains.buildServer.agent.AgentRunningBuild
import jetbrains.buildServer.artifacts.ArtifactDataInstance
import jetbrains.buildServer.serverSide.artifacts.google.GoogleConstants
import jetbrains.buildServer.serverSide.artifacts.google.GoogleSignedUrlHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException

class GoogleSignedUrlFileUploader : GoogleFileUploader {

    private val requestFactory = HTTP_TRANSPORT.createRequestFactory()

    override fun publishFiles(
        build: AgentRunningBuild,
        pathPrefix: String,
        filesToPublish: Map<File, String>
    ) = runBlocking {
        filesToPublish.map { (file, path) ->
            FilePublishingContext(file, path, pathPrefix)
        }.map {
            // The session is started inside the retried block, so a failure to get
            // a signed URL or start the session is retried like a failed upload.
            val upload = GoogleResumableUpload(requestFactory, it.file, it.contentType) {
                getLocationUrl(getSignedUrl(build, it.blobName, it.contentType), it.contentType)
            }

            async(Dispatchers.IO) {
                with(it) {
                    exceptionsWrapper {
                        retry(
                            build.buildLogger,
                            ExponentialBackOff(),
                            {
                                logExceptions(build.buildLogger) {
                                    upload.attempt()?.let { uploadedBytes ->
                                        ArtifactDataInstance.create(filePath, uploadedBytes)
                                    }
                                }
                            },
                            { }
                        )
                    } ?: skipMissingFile(build.buildLogger)
                }
            }
        }.mapNotNull { it.await() }
    }

    private fun getLocationUrl(signedUrl: String, contentType: String): String {
        LOG.debug("signed URL: $signedUrl")
        LOG.debug("contentType: $contentType")
        val postRequest = requestFactory.buildPostRequest(GenericUrl(signedUrl), EmptyContent())
        postRequest.unsuccessfulResponseHandler = HttpBackOffUnsuccessfulResponseHandler(ExponentialBackOff())
        postRequest.headers.contentType = contentType
        postRequest.headers["x-goog-resumable"] = "start"

        val response = postRequest.execute()
        if (response.statusCode != 201) {
            throw IOException("Can't get upload location URL: ${getHttpError(response)}")
        }

        return response.headers.location.also {
            LOG.debug("location URL: $it")
        } ?: throw IOException("Can't get upload location URL")
    }

    private fun getSignedUrl(build: AgentRunningBuild, blobName: String, contentType: String): String {
        val agentConfiguration = build.agentConfiguration
        val targetUrl =
            "${agentConfiguration.serverUrl}/httpAuth/plugins/${GoogleConstants.STORAGE_TYPE}/${GoogleConstants.SIGNED_URL_PATH}.html"
        val blobPaths = GoogleSignedUrlHelper.writeBlobPaths(mapOf(blobName to contentType))

        val postRequest = requestFactory.buildPostRequest(
            GenericUrl(targetUrl),
            ByteArrayContent(APPLICATION_XML, blobPaths.toByteArray())
        )
        postRequest.unsuccessfulResponseHandler = HttpBackOffUnsuccessfulResponseHandler(ExponentialBackOff())
        postRequest.headers.setBasicAuthentication(build.accessUser, build.accessCode)

        val response = postRequest.execute()
        if (!response.isSuccessStatusCode) {
            throw IOException("Could not get signed upload URL: ${getHttpError(response)}")
        }

        val mapping = GoogleSignedUrlHelper.readSignedUrlMapping(response.parseAsString())
        return mapping[blobName] ?: throw IOException("Could not get signed upload URL: no info for blob $blobName")
    }

    private fun getHttpError(response: HttpResponse) = "${response.statusMessage} (HTTP ${response.statusCode})"

    companion object {
        private const val APPLICATION_XML = "application/xml"
        val HTTP_TRANSPORT: HttpTransport = NetHttpTransport()
        private val LOG = Logger.getInstance(GoogleSignedUrlFileUploader::class.java.name)
    }
}