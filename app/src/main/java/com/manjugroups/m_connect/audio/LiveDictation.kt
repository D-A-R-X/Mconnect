package com.manjugroups.m_connect.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.util.Timer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.schedule

/**
 * Not Booking remarks "Record" (MMS-279): the microphone goes to a short Airix
 * live session and the text comes back as the staff talks, in Tamil, Tanglish
 * or English (Airix writes it in English letters). [onText] gets the whole
 * text so far (final sentences + the words still being spoken) after every
 * change; [onFinished] runs once, with an error message or null.
 *
 * Separate from the meeting recording ([LiveTranscriptStreamer]): nothing is
 * saved to a file and there is no reconnect; a dropped connection just keeps
 * the text written so far. Callbacks run on background threads.
 */
class LiveDictation internal constructor(
    private val wsUrl: String,
    private val onText: (String) -> Unit,
    private val onFinished: (error: String?) -> Unit,
    private val mic: PcmSource = DictationMic(),
    private val client: OkHttpClient = sharedClient,
    private val finishGraceMs: Long = FINISH_GRACE_MS,
) {
    /** 16 kHz mono PCM16 in ~100 ms chunks. */
    interface PcmSource {
        fun start(onPcm: (ByteArray) -> Unit): Boolean
        fun stop()
    }

    private val lock = Any()
    private val pending = ArrayDeque<String>()
    private val transcript = DictationTranscript()
    private var socket: WebSocket? = null
    private var ready = false
    private var stopping = false
    private var finished = false
    private var timer: Timer? = null

    /** Opens the session and starts the mic; false (and [onFinished]) if the mic can't start. */
    fun start(): Boolean {
        val request = runCatching { Request.Builder().url(wsUrl).build() }.getOrNull()
            ?: return false.also { finish("Record is not available right now") }
        synchronized(lock) { socket = client.newWebSocket(request, Listener()) }
        if (!mic.start(::onPcm)) {
            cancel()
            finish("The microphone is busy. Close other recordings and try again.")
            return false
        }
        return true
    }

    /** Stop talking: the last words are written, then the session closes. */
    fun stop() {
        val ws = synchronized(lock) {
            if (stopping || finished) return
            stopping = true
            socket
        }
        mic.stop()
        if (ws == null || !ready) {
            // Never got going: keep what we have.
            closeAndFinish(null)
            return
        }
        ws.send(END_FRAME)
        // Airix sends the last sentence and "ended"; don't wait forever.
        timer = Timer("dictation-finish", true).apply {
            schedule(finishGraceMs) { closeAndFinish(null) }
        }
    }

    /** Screen closed: stop everything now, no callbacks after this. */
    fun cancel() {
        mic.stop()
        synchronized(lock) {
            finished = true
            pending.clear()
            socket?.close(1000, "cancelled")
            socket = null
        }
        timer?.cancel()
    }

    private fun onPcm(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val frame = """{"type":"audio","audio":"${pcm.toByteString().base64()}","sampleRate":16000}"""
        synchronized(lock) {
            if (stopping || finished) return
            val ws = socket ?: return
            if (ready) {
                if (ws.queueSize() < MAX_QUEUE_BYTES) ws.send(frame)
            } else {
                pending.addLast(frame)
                while (pending.size > MAX_PENDING_FRAMES) pending.removeFirst()
            }
        }
    }

    private fun closeAndFinish(error: String?) {
        timer?.cancel()
        val text = synchronized(lock) {
            if (finished) return
            finished = true
            socket?.close(1000, "done")
            socket = null
            transcript.finish()
            transcript.text()
        }
        mic.stop()
        if (text.isNotEmpty()) onText(text)
        finish(error)
    }

    private fun finish(error: String?) {
        runCatching { onFinished(error) }
    }

    private fun warn(message: String, error: Throwable? = null) {
        runCatching { Log.w(TAG, message, error) }
    }

    private inner class Listener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val event = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
            when (event.str("type")) {
                "ready" -> synchronized(lock) {
                    if (socket !== webSocket || finished) return
                    ready = true
                    while (pending.isNotEmpty()) webSocket.send(pending.removeFirst())
                }
                "partial", "segment" -> {
                    val changed = synchronized(lock) {
                        if (finished) return
                        transcript.apply(event)
                    }
                    if (changed) onText(synchronized(lock) { transcript.text() })
                }
                "ended" -> closeAndFinish(null)
                "error" -> warn("dictation error: ${text.take(200)}")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            closeAndFinish(null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            warn("dictation connection failed ${response?.code ?: ""}", t)
            val nothingYet = synchronized(lock) { transcript.isEmpty() }
            closeAndFinish(if (nothingYet) "Couldn't reach Airix. Check the internet and try again." else null)
        }
    }

    companion object {
        private const val TAG = "LiveDictation"
        private const val END_FRAME = """{"type":"end"}"""
        private const val MAX_PENDING_FRAMES = 50
        private const val MAX_QUEUE_BYTES = 1L shl 20
        private const val FINISH_GRACE_MS = 4_000L

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        fun open(wsUrl: String, onText: (String) -> Unit, onFinished: (String?) -> Unit): LiveDictation =
            LiveDictation(wsUrl, onText, onFinished)
    }
}

/**
 * The text of one dictation: final sentences ("segment") plus the words still
 * being spoken ("partial"). Airix events:
 *   {"type":"partial","text":"…"}
 *   {"type":"segment","segment":{"text":"…"}}
 */
internal class DictationTranscript {
    private val sentences = mutableListOf<String>()
    private var partial = ""

    /** True when the text changed. */
    fun apply(event: JsonObject): Boolean = when (event.str("type")) {
        "partial" -> {
            val next = event.str("text").orEmpty().trim()
            (next != partial).also { partial = next }
        }
        "segment" -> {
            val segment = event.get("segment")?.takeIf { it.isJsonObject }?.asJsonObject
            val line = (segment?.str("text") ?: event.str("text")).orEmpty().trim()
            partial = ""
            if (line.isNotEmpty()) sentences += line
            true
        }
        else -> false
    }

    /** No final sentence came for the last words: keep them. */
    fun finish() {
        if (partial.isNotEmpty()) sentences += partial
        partial = ""
    }

    fun isEmpty(): Boolean = sentences.isEmpty() && partial.isEmpty()

    fun text(): String = (sentences + listOfNotNull(partial.takeIf { it.isNotEmpty() }))
        .joinToString(" ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

private fun JsonObject.str(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive }?.asString

/** The phone microphone as 16 kHz mono PCM16, ~100 ms per chunk. */
internal class DictationMic : LiveDictation.PcmSource {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission") // The screen asks for RECORD_AUDIO first.
    override fun start(onPcm: (ByteArray) -> Unit): Boolean {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) return false
        val record = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, CHUNK_BYTES * 4),
            )
        }.getOrNull() ?: return false
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        val started = runCatching { record.startRecording() }.isSuccess &&
            record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        if (!started) {
            record.release()
            return false
        }
        running = true
        thread = Thread({
            val buffer = ByteArray(CHUNK_BYTES)
            try {
                while (running) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read > 0) onPcm(buffer.copyOf(read)) else if (read < 0) break
                }
            } finally {
                runCatching { record.stop() }
                record.release()
            }
        }, "dictation-mic").apply { start() }
        return true
    }

    override fun stop() {
        running = false
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_BYTES = 3_200
    }
}
