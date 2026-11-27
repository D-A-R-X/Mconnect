package com.manjugroups.m_connect.audio

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit

/**
 * Streams the counselling microphone to an Airix live session (MMS-278), so
 * the text shows live in the Airix console. The phone shows nothing.
 *
 * Fire and forget: nothing here can stop or slow the recording. Audio waits
 * (up to [MAX_PENDING_FRAMES]) while connecting; when the connection drops the
 * Airix session ends, so [renew] asks our server for a new session and the
 * stream carries on there. After [MAX_RECONNECTS] failures in a row it stops
 * trying. The saved recording still gets the full transcript afterwards.
 */
class LiveTranscriptStreamer internal constructor(
    initialUrl: String,
    private val renew: suspend () -> String?,
    private val client: OkHttpClient = sharedClient,
    private val retryDelayMs: (attempt: Int) -> Long = { attempt -> 2_000L shl (attempt - 1).coerceAtMost(4) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val pending = ArrayDeque<String>()
    private var socket: WebSocket? = null
    private var ready = false
    private var failures = 0

    @Volatile
    var ended = false
        private set

    init {
        connect(initialUrl)
    }

    /** 100 ms of 16 kHz mono PCM16 from the recorder thread. */
    fun onPcm(pcm: ByteArray) {
        if (ended || pcm.isEmpty()) return
        val frame = """{"type":"audio","audio":"${pcm.toByteString().base64()}","sampleRate":16000}"""
        synchronized(lock) {
            val ws = socket
            if (ready && ws != null) {
                // A slow network must not grow memory: drop audio past ~1 MB queued.
                if (ws.queueSize() < MAX_QUEUE_BYTES) ws.send(frame)
                return
            }
            pending.addLast(frame)
            while (pending.size > MAX_PENDING_FRAMES) pending.removeFirst()
        }
    }

    /** Recording stopped: close the Airix session (it then lists the transcript). */
    fun end() {
        if (ended) return
        ended = true
        synchronized(lock) {
            pending.clear()
            socket?.let { ws ->
                ws.send(END_FRAME)
                ws.close(1000, "recording stopped")
            }
            socket = null
            ready = false
        }
        scope.cancel()
    }

    private fun connect(url: String) {
        val request = runCatching { Request.Builder().url(url).build() }.getOrElse {
            warn("bad live session url", it)
            return
        }
        // Under the lock, so a very fast failure can't arrive before the
        // socket is known (its callbacks wait for the lock).
        synchronized(lock) {
            if (ended) return
            socket = client.newWebSocket(request, Listener())
            ready = false
        }
    }

    private fun onReady(ws: WebSocket) {
        synchronized(lock) {
            if (socket !== ws || ended) return
            ready = true
            failures = 0
            while (pending.isNotEmpty()) ws.send(pending.removeFirst())
        }
    }

    private fun onLost(ws: WebSocket, reason: String) {
        val attempt = synchronized(lock) {
            if (socket !== ws || ended) return
            socket = null
            ready = false
            failures += 1
            failures
        }
        warn("live session lost: $reason")
        if (attempt > MAX_RECONNECTS) {
            warn("live transcript stopped after $MAX_RECONNECTS reconnects")
            return
        }
        scope.launch {
            delay(retryDelayMs(attempt))
            if (ended) return@launch
            val next = runCatching { renew() }.getOrNull()
            if (next.isNullOrBlank() || ended) {
                warn("no new live session; recording continues without live text")
                return@launch
            }
            connect(next)
        }
    }

    /** Logging must never break the stream (it is a stub in JVM unit tests). */
    private fun warn(message: String, error: Throwable? = null) {
        runCatching { Log.w(TAG, message, error) }
    }

    private inner class Listener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            when (TYPE_PATTERN.find(text)?.groupValues?.get(1)) {
                "ready" -> onReady(webSocket)
                "error" -> warn("live transcript error: ${text.take(200)}")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            onLost(webSocket, "closed $code $reason")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            onLost(webSocket, "failed ${response?.code ?: ""} ${t.message}")
        }
    }

    companion object {
        private const val TAG = "LiveTranscript"
        private const val END_FRAME = """{"type":"end"}"""
        private val TYPE_PATTERN = Regex(""""type"\s*:\s*"([a-z_]+)"""")
        /** 5 s of audio kept while (re)connecting. */
        internal const val MAX_PENDING_FRAMES = 50
        internal const val MAX_RECONNECTS = 5
        private const val MAX_QUEUE_BYTES = 1L shl 20

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        /** Connects to [wsUrl]; [renew] fetches a fresh wsUrl after a drop. */
        fun open(wsUrl: String, renew: suspend () -> String?): LiveTranscriptStreamer =
            LiveTranscriptStreamer(wsUrl, renew)
    }
}
