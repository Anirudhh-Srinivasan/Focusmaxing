package com.topdawg.focusmaxxing.data

import com.topdawg.focusmaxxing.solo.SoloConstants
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

data class BackendResponse(val bytes: ByteArray, val contentType: String = "application/json", val disposition: String? = null) {
    fun text() = bytes.toString(Charsets.UTF_8)
}

interface BackendTransport {
    suspend fun request(path: String, body: RequestBody? = null, get: Boolean = false): BackendResponse
}

class AuthenticatedBackendTransport(
    private val baseUrl: String,
    private val uid: () -> String?,
    private val token: suspend () -> String?,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(SoloConstants.BACKEND_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(SoloConstants.BACKEND_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(SoloConstants.BACKEND_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).build()
) : BackendTransport {
    override suspend fun request(path: String, body: RequestBody?, get: Boolean): BackendResponse {
        check(baseUrl.isNotBlank()) { "Study service is not configured in this build." }
        val owner = uid() ?: error("Please sign in again.")
        val idToken = token()?.takeIf { it.isNotBlank() } ?: error("Please sign in again to connect to the study service.")
        check(owner == uid()) { "Your account changed. Please retry." }
        val request = Request.Builder().url("${baseUrl.trimEnd('/')}$path")
            .header("Authorization", "Bearer $idToken")
            .apply { if (get) get() else post(body ?: ByteArray(0).toRequestBody(null)) }.build()
        val call = client.newCall(request)
        val response = suspendCancellableCoroutine<BackendResponse> { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (!continuation.isCancelled) continuation.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val result = response.use {
                            val output = java.io.ByteArrayOutputStream()
                            it.body?.byteStream()?.use { input ->
                                val buffer = ByteArray(16 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (output.size() + count > SoloConstants.MAX_UPLOAD_BYTES) throw IOException("Study service response exceeds 20 MB.")
                                    output.write(buffer, 0, count)
                                }
                            }
                            val bytes = output.toByteArray()
                            if (!it.isSuccessful) throw IOException(backendError(it.code, bytes.toString(Charsets.UTF_8)))
                            BackendResponse(bytes, it.header("Content-Type").orEmpty(), it.header("Content-Disposition"))
                        }
                        continuation.resumeWith(Result.success(result))
                    } catch (e: Exception) { if (!continuation.isCancelled) continuation.resumeWithException(e) }
                }
            })
        }
        check(owner == uid()) { "Your account changed. Please retry." }
        return response
    }
}

internal fun backendError(code: Int, body: String): String {
    val detail = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(body).let { it as? kotlinx.serialization.json.JsonObject }?.get("detail") }.getOrNull()
    val message = when (detail) {
        is kotlinx.serialization.json.JsonObject -> (detail["message"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        is kotlinx.serialization.json.JsonPrimitive -> detail.content
        else -> null
    }
    return message ?: when (code) {
        401 -> "Your sign-in expired. Sign in again and retry."
        403 -> "Your account cannot perform this action."
        409 -> "The session or room changed. Refresh and retry."
        else -> "Study service request failed ($code). Your saved session can be retried."
    }
}
