package com.manjugroups.m_connect.audio

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LiveTranscriptStreamerTest {

    private val server = MockWebServer()

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun wsUrl() = server.url("/v1/live/stream?session=s1&token=t").toString().replaceFirst("http", "ws")

    /** A fake Airix session: collects what the phone sends. */
    private class FakeSession(private val sendReadyOnOpen: Boolean) : WebSocketListener() {
        val received = LinkedBlockingQueue<String>()
        val socket = AtomicReference<WebSocket>()
        val opened = CountDownLatch(1)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket.set(webSocket)
            if (sendReadyOnOpen) webSocket.send("""{"type":"ready","mock":true}""")
            opened.countDown()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            received.add(text)
        }

        // Answer the phone's close, as Airix does, so the server can shut down.
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    @Test
    fun `audio waits for ready, then streams, and end closes the session`() {
        val session = FakeSession(sendReadyOnOpen = false)
        server.enqueue(MockResponse().withWebSocketUpgrade(session))
        val streamer = LiveTranscriptStreamer(wsUrl(), renew = { null })

        streamer.onPcm(byteArrayOf(1, 2, 3, 4))
        assertTrue(session.opened.await(5, TimeUnit.SECONDS))
        // Nothing is sent before Airix says ready.
        assertNull(session.received.poll(300, TimeUnit.MILLISECONDS))

        session.socket.get().send("""{"type":"ready","mock":true}""")
        val first = session.received.poll(5, TimeUnit.SECONDS)
        assertNotNull(first)
        assertTrue(first!!.contains(""""type":"audio""""))
        assertTrue(first.contains(""""audio":"AQIDBA==""""))
        assertTrue(first.contains(""""sampleRate":16000"""))

        streamer.onPcm(byteArrayOf(5, 6))
        assertTrue(session.received.poll(5, TimeUnit.SECONDS)!!.contains(""""audio":"BQY=""""))

        streamer.end()
        assertEquals("""{"type":"end"}""", session.received.poll(5, TimeUnit.SECONDS))
        assertTrue(streamer.ended)
        // Audio after the end is ignored.
        streamer.onPcm(byteArrayOf(7))
        assertNull(session.received.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `a dropped session asks for a new one and the audio carries on there`() {
        val dropped = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.close(1011, "gone")
            }
        }
        val second = FakeSession(sendReadyOnOpen = true)
        server.enqueue(MockResponse().withWebSocketUpgrade(dropped))
        server.enqueue(MockResponse().withWebSocketUpgrade(second))
        val renewCalls = AtomicInteger()
        val url = wsUrl()
        val streamer = LiveTranscriptStreamer(
            url,
            renew = { renewCalls.incrementAndGet(); url },
            retryDelayMs = { 10L },
        )

        streamer.onPcm(byteArrayOf(9))
        val message = second.received.poll(5, TimeUnit.SECONDS)
        assertNotNull(message)
        assertTrue(message!!.contains(""""audio":"CQ==""""))
        assertEquals(1, renewCalls.get())
        streamer.end()
    }

    @Test
    fun `no new session means the stream just stops trying`() {
        val dropped = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.close(1011, "gone")
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(dropped))
        val renewed = CountDownLatch(1)
        val streamer = LiveTranscriptStreamer(
            wsUrl(),
            renew = { renewed.countDown(); null },
            retryDelayMs = { 10L },
        )
        assertTrue(renewed.await(5, TimeUnit.SECONDS))
        // Still safe to feed and end.
        streamer.onPcm(byteArrayOf(1))
        streamer.end()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `while connecting only the last 5 seconds of audio are kept`() {
        val session = FakeSession(sendReadyOnOpen = false)
        server.enqueue(MockResponse().withWebSocketUpgrade(session))
        val streamer = LiveTranscriptStreamer(wsUrl(), renew = { null })
        repeat(LiveTranscriptStreamer.MAX_PENDING_FRAMES + 10) { index ->
            streamer.onPcm(byteArrayOf(index.toByte()))
        }
        assertTrue(session.opened.await(5, TimeUnit.SECONDS))
        session.socket.get().send("""{"type":"ready"}""")
        var count = 0
        while (session.received.poll(500, TimeUnit.MILLISECONDS) != null) count++
        assertEquals(LiveTranscriptStreamer.MAX_PENDING_FRAMES, count)
        streamer.end()
    }
}
