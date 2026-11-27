package com.manjugroups.m_connect.audio

import com.google.gson.JsonParser
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LiveDictationTest {

    private val server = MockWebServer()

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun wsUrl() = server.url("/v1/live/stream?session=d1&token=t").toString().replaceFirst("http", "ws")

    private fun event(json: String) = JsonParser.parseString(json).asJsonObject

    @Test
    fun `final sentences plus the words still being spoken make the text`() {
        val t = DictationTranscript()
        assertTrue(t.isEmpty())
        assertTrue(t.apply(event("""{"type":"partial","speaker":"customer","text":"Client site"}""")))
        assertEquals("Client site", t.text())
        assertFalse(t.apply(event("""{"type":"partial","text":"Client site"}""")))
        assertTrue(t.apply(event("""{"type":"segment","segment":{"id":"1","text":"Client site-ku late-aa vandhaanga."}}""")))
        assertEquals("Client site-ku late-aa vandhaanga.", t.text())
        t.apply(event("""{"type":"partial","text":"Cab driver   rude"}"""))
        assertEquals("Client site-ku late-aa vandhaanga. Cab driver rude", t.text())
        assertFalse(t.apply(event("""{"type":"agent","state":"thinking"}""")))
        // No final sentence came for the last words: they are kept.
        t.finish()
        assertEquals("Client site-ku late-aa vandhaanga. Cab driver rude", t.text())
    }

    /** A fake Airix session that answers like the real one. */
    private class FakeAirix : WebSocketListener() {
        val received = LinkedBlockingQueue<String>()
        val socket = AtomicReference<WebSocket>()
        val opened = CountDownLatch(1)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket.set(webSocket)
            opened.countDown()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            received.add(text)
            if (text.contains(""""type":"end"""")) {
                webSocket.send("""{"type":"segment","segment":{"text":"pickup venum."}}""")
                webSocket.send("""{"type":"ended","session":{}}""")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    /** Hands PCM to the dictation when the test says so. */
    private class FakeMic(private val ok: Boolean = true) : LiveDictation.PcmSource {
        var sink: ((ByteArray) -> Unit)? = null
        var stopped = false
        override fun start(onPcm: (ByteArray) -> Unit): Boolean {
            sink = onPcm
            return ok
        }
        override fun stop() {
            stopped = true
        }
    }

    @Test
    fun `audio streams after ready, text comes back live, stop writes the last words`() {
        val airix = FakeAirix()
        server.enqueue(MockResponse().withWebSocketUpgrade(airix))
        val texts = LinkedBlockingQueue<String>()
        val finished = LinkedBlockingQueue<String>()
        val mic = FakeMic()
        val dictation = LiveDictation(
            wsUrl(),
            onText = { texts.add(it) },
            onFinished = { finished.add(it ?: "ok") },
            mic = mic,
        )
        assertTrue(dictation.start())
        assertTrue(airix.opened.await(5, TimeUnit.SECONDS))

        // Audio waits for "ready", then goes out.
        mic.sink!!(byteArrayOf(1, 2, 3, 4))
        assertNull(airix.received.poll(300, TimeUnit.MILLISECONDS))
        airix.socket.get().send("""{"type":"ready"}""")
        val first = airix.received.poll(5, TimeUnit.SECONDS)!!
        assertTrue(first.contains(""""type":"audio"""") && first.contains(""""audio":"AQIDBA==""""))

        airix.socket.get().send("""{"type":"partial","text":"Wife-um"}""")
        assertEquals("Wife-um", texts.poll(5, TimeUnit.SECONDS))
        airix.socket.get().send("""{"type":"segment","segment":{"text":"Wife-um varuvaanga,"}}""")
        assertEquals("Wife-um varuvaanga,", texts.poll(5, TimeUnit.SECONDS))

        dictation.stop()
        assertTrue(mic.stopped)
        assertEquals("""{"type":"end"}""", airix.received.poll(5, TimeUnit.SECONDS))
        // The last sentence after "end" is written, then it finishes once.
        var last = texts.poll(5, TimeUnit.SECONDS)
        while (texts.peek() != null) last = texts.poll()
        assertEquals("Wife-um varuvaanga, pickup venum.", last)
        assertEquals("ok", finished.poll(5, TimeUnit.SECONDS))
        assertNull(finished.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a busy microphone reports an error and nothing is streamed`() {
        val airix = FakeAirix()
        server.enqueue(MockResponse().withWebSocketUpgrade(airix))
        val finished = LinkedBlockingQueue<String>()
        val dictation = LiveDictation(
            wsUrl(),
            onText = {},
            onFinished = { finished.add(it ?: "ok") },
            mic = FakeMic(ok = false),
        )
        assertFalse(dictation.start())
        assertTrue(finished.poll(5, TimeUnit.SECONDS)!!.contains("microphone is busy"))
    }
}
