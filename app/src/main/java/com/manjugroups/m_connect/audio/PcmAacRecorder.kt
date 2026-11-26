package com.manjugroups.m_connect.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * One microphone stream for the SV counselling with live transcript (MMS-278).
 *
 * Android lets only one recorder use the microphone, so when live text is on
 * this replaces MediaRecorder: AudioRecord reads 16 kHz mono PCM16, the
 * encoder writes AAC-LC in ADTS frames (the same .aac format as MediaRecorder's
 * AAC_ADTS, so the upload and the server don't change), and every 100 ms of
 * PCM also goes to [onPcm] for the live stream. Without live text the old
 * MediaRecorder path is used, unchanged.
 */
internal class PcmAacRecorder(
    private val file: File,
    private val maxDurationMs: Long,
    private val onPcm: (ByteArray) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var failed = false

    /** True once the recording reached [maxDurationMs] and stopped capturing. */
    @Volatile
    var maxDurationReached = false
        private set

    private var thread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var output: FileOutputStream? = null
    private val info = MediaCodec.BufferInfo()

    /** False when the mic or the encoder cannot start; nothing is left open. */
    @SuppressLint("MissingPermission") // MeetingAudioRecorder checks RECORD_AUDIO first.
    fun start(): Boolean = try {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minBuffer > 0) { "no PCM buffer size ($minBuffer)" }
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer, CHUNK_BYTES * 4),
        )
        audioRecord = record
        check(record.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord not initialised" }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES * 2)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec = encoder
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        output = FileOutputStream(file)
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "the microphone is busy" }
        running = true
        thread = Thread(::captureLoop, "meeting-audio-pcm").apply { start() }
        true
    } catch (error: Exception) {
        Log.w(TAG, "could not start the PCM recorder", error)
        release()
        false
    }

    /** Stops capturing, finishes the file and returns true when it has audio. */
    fun stop(): Boolean {
        running = false
        runCatching { thread?.join(3_000) }
        thread = null
        release()
        return file.exists() && file.length() > 0 && !(failed && file.length() == 0L)
    }

    private fun captureLoop() {
        val record = audioRecord ?: return
        val encoder = codec ?: return
        val chunk = ByteArray(CHUNK_BYTES)
        val maxSamples = maxDurationMs * SAMPLE_RATE / 1000
        var samples = 0L
        try {
            while (running) {
                val read = record.read(chunk, 0, chunk.size)
                if (read < 0) {
                    Log.w(TAG, "microphone read failed: $read")
                    failed = true
                    break
                }
                if (read == 0) continue
                queueInput(encoder, chunk, read, samples, endOfStream = false)
                samples += read / 2
                drain(encoder, untilEndOfStream = false)
                // The live stream must never stop the recording.
                runCatching { onPcm(chunk.copyOf(read)) }
                if (samples >= maxSamples) {
                    maxDurationReached = true
                    break
                }
            }
            queueInput(encoder, chunk, 0, samples, endOfStream = true)
            drain(encoder, untilEndOfStream = true)
        } catch (error: Exception) {
            Log.w(TAG, "PCM recorder stopped", error)
            failed = true
        }
    }

    /** Feeds [length] bytes to the encoder (in parts if its buffer is smaller). */
    private fun queueInput(encoder: MediaCodec, data: ByteArray, length: Int, samples: Long, endOfStream: Boolean) {
        var offset = 0
        do {
            var index = encoder.dequeueInputBuffer(TIMEOUT_US)
            var waits = 0
            while (index < 0) {
                drain(encoder, untilEndOfStream = false)
                if (++waits > 50) return
                index = encoder.dequeueInputBuffer(TIMEOUT_US)
            }
            val buffer = encoder.getInputBuffer(index) ?: return
            buffer.clear()
            val size = minOf(length - offset, buffer.remaining())
            buffer.put(data, offset, size)
            val presentationUs = (samples + offset / 2) * 1_000_000L / SAMPLE_RATE
            val last = offset + size >= length
            encoder.queueInputBuffer(
                index,
                0,
                size,
                presentationUs,
                if (endOfStream && last) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
            )
            offset += size
        } while (offset < length)
    }

    /** Writes every encoded frame to the file, each with its ADTS header. */
    private fun drain(encoder: MediaCodec, untilEndOfStream: Boolean) {
        var waits = 0
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, if (untilEndOfStream) TIMEOUT_US else 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!untilEndOfStream || ++waits > 100) return
                }
                index >= 0 -> {
                    val buffer = encoder.getOutputBuffer(index)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buffer != null && info.size > 0 && !config) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val frame = ByteArray(info.size + ADTS_HEADER_BYTES)
                        writeAdtsHeader(frame, frame.size)
                        buffer.get(frame, ADTS_HEADER_BYTES, info.size)
                        output?.write(frame)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                // Format / buffers changed: nothing to write, keep draining.
                else -> Unit
            }
        }
    }

    private fun release() {
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { output?.flush() }
        runCatching { output?.close() }
        output = null
    }

    companion object {
        private const val TAG = "PcmAacRecorder"
        /** Airix live wants 16 kHz mono PCM16; speech AAC is fine at 16 kHz. */
        const val SAMPLE_RATE = 16_000
        /** 100 ms of 16 kHz mono PCM16. */
        const val CHUNK_BYTES = 3_200
        private const val BIT_RATE = 32_000
        private const val TIMEOUT_US = 10_000L
        const val ADTS_HEADER_BYTES = 7

        /**
         * 7-byte ADTS header for one AAC-LC frame, 16 kHz, mono, no CRC.
         * [packetLength] includes the header.
         */
        fun writeAdtsHeader(packet: ByteArray, packetLength: Int) {
            val profile = 2 // AAC LC
            val frequencyIndex = 8 // 16 000 Hz
            val channels = 1
            packet[0] = 0xFF.toByte()
            packet[1] = 0xF1.toByte()
            packet[2] = (((profile - 1) shl 6) + (frequencyIndex shl 2) + (channels shr 2)).toByte()
            packet[3] = (((channels and 3) shl 6) + (packetLength shr 11)).toByte()
            packet[4] = ((packetLength and 0x7FF) shr 3).toByte()
            packet[5] = (((packetLength and 7) shl 5) + 0x1F).toByte()
            packet[6] = 0xFC.toByte()
        }
    }
}
