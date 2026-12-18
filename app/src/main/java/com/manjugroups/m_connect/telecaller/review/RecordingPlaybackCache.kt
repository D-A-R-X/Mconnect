package com.manjugroups.m_connect.telecaller.review

import android.content.Context
import java.io.File
import java.net.URI

/** Only app-created private playback files may be removed. Never follows arbitrary paths. */
object RecordingPlaybackCache {
    fun release(context: Context, url: String?) {
        val file = runCatching { URI(url ?: return).takeIf { it.scheme == "file" }?.let(::File) }.getOrNull() ?: return
        if (file.parentFile?.canonicalFile == context.cacheDir.canonicalFile && file.name.startsWith("mms-recording-")) file.delete()
    }
    fun clear(context: Context) {
        context.cacheDir.listFiles { f -> f.isFile && f.name.startsWith("mms-recording-") }?.forEach { it.delete() }
    }
}
