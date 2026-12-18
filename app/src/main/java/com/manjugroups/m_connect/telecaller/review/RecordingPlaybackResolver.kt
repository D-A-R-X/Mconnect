package com.manjugroups.m_connect.telecaller.review

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Caller verifies the trusted session-proxy origin. Never follows credential redirects. */
internal suspend fun resolveRecordingPlayback(
    http: OkHttpClient, url: String, token: String, cacheDir: File,
    sessionCurrent: () -> Boolean, limit: Long = 64L * 1024 * 1024,
): String {
    var createdFile: File? = null
    try {
        return withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url).get().header("Authorization", "Bearer $token").build()
            val noRedirects = if (http.followRedirects || http.followSslRedirects) {
                http.newBuilder().followRedirects(false).followSslRedirects(false).build()
            } else {
                http
            }
            noRedirects.newCall(request).execute().use { response ->
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (!sessionCurrent()) throw IOException("Session changed")
                when {
                    response.isRedirect -> {
                        val target = response.header("Location")?.let(request.url::resolve) ?: throw IOException("Recording link is missing")
                        if (!target.isHttps || target.username.isNotEmpty() || target.password.isNotEmpty()) throw IOException("Untrusted recording link")
                        target.toString()
                    }
                    response.isSuccessful -> {
                        val body = response.body ?: throw IOException("Empty recording")
                        if (body.contentLength() > limit) throw IOException("Recording is too large")
                        val file = File.createTempFile("mms-recording-", ".audio", cacheDir)
                        createdFile = file
                        var completed = false
                        try {
                            var total = 0L
                            body.byteStream().use { input ->
                                file.outputStream().use { output ->
                                    val buffer = ByteArray(8192)
                                    while (true) {
                                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                        if (!sessionCurrent()) throw IOException("Session changed")
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        total += count
                                        if (total > limit) throw IOException("Recording is too large")
                                        output.write(buffer, 0, count)
                                    }
                                }
                            }
                            if (total == 0L) throw IOException("Empty recording")
                            completed = true
                            file.toURI().toString()
                        } finally {
                            if (!completed) file.delete()
                        }
                    }
                    response.code == 404 -> throw IOException("Recording not found")
                    else -> throw IOException("Recording could not be opened (HTTP ${response.code})")
                }
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        createdFile?.delete()
        throw e
    }
}
