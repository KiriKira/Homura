package com.callagent.rtcmedia

import okhttp3.*
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

class LegWakeTest {
    @After fun clear() { NodeControlSocket.clearForTests() }
    private fun leg(revision: Long, active: Boolean = false) = JSONObject()
        .put("state", JSONObject().put("snapshot", JSONObject().put("revision", revision))).put("cellular_active", active)
    private val noApi = MediaApi { _, _, _ -> error("no request expected") }

    @Test fun usesWhatTheNodeOffersAndPollsOtherwise() {
        fun mode(base: String?) = LegWake(base, noApi, "l", { 0 }, { null }, { false }) {}.mode
        assertEquals(LegWake.Mode.POLL, mode(null))
        assertEquals(LegWake.Mode.POLL, mode("https://old.example"))
        NodeControlSocket.observed("https://wait.example", setOf("rtc_leg_wait_v1", "rtc_leg_events_v1"))
        assertEquals(LegWake.Mode.LONG_POLL, mode("https://wait.example/v1"))
        NodeControlSocket.observed("https://push.example", setOf("rtc_control_ws_v1", "rtc_leg_events_v1"))
        assertEquals(LegWake.Mode.PUSH, mode("https://push.example"))
        // An ordinary node keeps the 250 ms timer reading every time.
        assertTrue(LegWake("https://old.example", noApi, "l", { 0 }, { null }, { false }) {}.readDue(System.nanoTime(), System.nanoTime()))
    }

    @Test fun longPollWaitsPastTheLastReadRevisionAndHandsEachReadOver() {
        NodeControlSocket.observed("https://wait.example", setOf("rtc_leg_wait_v1"))
        val paths = LinkedBlockingQueue<String>(); val answers = LinkedBlockingQueue<JSONObject>()
        val delivered = LinkedBlockingQueue<JSONObject>()
        val activeFlag = java.util.concurrent.atomic.AtomicBoolean()
        val wake = LegWake("https://wait.example", { _, path, _ -> paths.add(path); answers.take() }, "leg-1",
            { 0 }, { activeFlag.get() }, { false }) { delivered.add(it!!) }
        wake.start()
        try {
            assertEquals("/rtc/legs/leg-1?after=0&wait_ms=4000&active=0", paths.poll(2, TimeUnit.SECONDS))
            // The first long-poll is already out: the timer does not read beside it.
            assertFalse(wake.readDue(System.nanoTime(), 0))
            answers.add(leg(3))
            assertEquals(3L, delivered.poll(2, TimeUnit.SECONDS)!!.getJSONObject("state").getJSONObject("snapshot").getLong("revision"))
            // It waits past what it read, even before the session takes the read in.
            assertEquals("/rtc/legs/leg-1?after=3&wait_ms=4000&active=0", paths.poll(2, TimeUnit.SECONDS))
            assertFalse(wake.readDue(System.nanoTime(), 0))
            activeFlag.set(true)
            answers.add(leg(3, true))
            assertTrue(delivered.poll(2, TimeUnit.SECONDS)!!.getBoolean("cellular_active"))
            assertEquals("/rtc/legs/leg-1?after=3&wait_ms=4000&active=1", paths.poll(2, TimeUnit.SECONDS))
        } finally { wake.close() }
        // Closing ends the held read: nothing more is asked or delivered.
        assertNull(paths.poll(300, TimeUnit.MILLISECONDS)); assertNull(delivered.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test fun aGatewayDoesNotWaitOnCellularActiveAndAFailedWaitHandsReadsBack() {
        NodeControlSocket.observed("https://wait.example", setOf("rtc_leg_wait_v1"))
        val paths = LinkedBlockingQueue<String>(); val failures = LinkedBlockingQueue<Boolean>()
        val wake = LegWake("https://wait.example", { _, path, _ ->
            paths.add(path); if (failures.take()) throw MediaApiException(503, "UNAVAILABLE"); leg(1)
        }, "leg-1", { 0 }, { null }, { false }) {}
        wake.start()
        try {
            assertEquals("/rtc/legs/leg-1?after=0&wait_ms=4000", paths.poll(2, TimeUnit.SECONDS))
            failures.add(false)
            assertNotNull(paths.poll(2, TimeUnit.SECONDS)); assertFalse(wake.readDue(System.nanoTime(), 0))
            failures.add(true)
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!wake.readDue(System.nanoTime(), 0) && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue("the session's timer reads again", wake.readDue(System.nanoTime(), 0))
        } finally { wake.close() }
    }

    @Test fun aSettledCallHoldsNoLongPollAndResumesWhenBusyAgain() {
        NodeControlSocket.observed("https://wait.example", setOf("rtc_leg_wait_v1"))
        val paths = LinkedBlockingQueue<String>(); val answers = LinkedBlockingQueue<JSONObject>()
        val settled = java.util.concurrent.atomic.AtomicBoolean(true)
        val wake = LegWake("https://wait.example", { _, path, _ -> paths.add(path); answers.take() }, "leg-1",
            { 7 }, { null }, { false }, { settled.get() }) {}
        wake.start()
        try {
            // Connected and quiet: no wait is held, the session's throttled timer reads.
            assertNull(paths.poll(700, TimeUnit.MILLISECONDS))
            assertTrue(wake.readDue(System.nanoTime(), 0))
            settled.set(false)
            assertEquals("/rtc/legs/leg-1?after=7&wait_ms=4000", paths.poll(2, TimeUnit.SECONDS))
            assertFalse(wake.readDue(System.nanoTime(), 0))
            // Settling again ends long-polling once the held read returns.
            settled.set(true); answers.add(leg(7))
            assertNull(paths.poll(1200, TimeUnit.MILLISECONDS))
            assertTrue(wake.readDue(System.nanoTime(), 0))
        } finally { wake.close() }
    }

    @Test fun aStalledLongPollHandsReadsBackToTheTimer() {
        NodeControlSocket.observed("https://wait.example", setOf("rtc_leg_wait_v1"))
        val second = CountDownLatch(1); val calls = java.util.concurrent.atomic.AtomicInteger()
        val wake = LegWake("https://wait.example", { _, _, _ ->
            if (calls.incrementAndGet() == 1) leg(1) else { second.countDown(); Thread.sleep(60_000); leg(1) }
        }, "leg-1", { 0 }, { null }, { false }) {}
        wake.start()
        try {
            assertTrue(second.await(2, TimeUnit.SECONDS))
            val now = System.nanoTime()
            assertFalse(wake.readDue(now, 0))
            assertTrue(wake.readDue(now + (LegWake.WAIT_MS + 2_500) * 1_000_000L, 0))
        } finally { wake.close() }
    }

    @Test fun awaitMediaLongPollsAnOfferingNodeAndPollsAnOrdinaryOne() {
        val paths = mutableListOf<String>(); var reads = 0
        val api = MediaApi { _, path, _ ->
            paths.add(path); if (++reads < 3) JSONObject().put("media_transport", "pending") else JSONObject().put("media_transport", "webrtc")
        }
        val until = System.nanoTime() + 8_000_000_000L
        assertEquals("webrtc", LegWake.awaitMedia(api, "https://old.example", "c", until, pollMs = 1) { true }!!.getString("media_transport"))
        assertEquals(List(3) { "/calls/c/media" }, paths)
        NodeControlSocket.observed("https://wait.example", setOf("rtc_leg_wait_v1"))
        paths.clear(); reads = 0
        assertNotNull(LegWake.awaitMedia(api, "https://wait.example", "c", until, pollMs = 1) { true })
        assertTrue(paths.all { it.startsWith("/calls/c/media?wait_ms=") }); assertEquals(3, paths.size)
        // It never asks for longer than the time left.
        paths.clear(); reads = 0
        assertNotNull(LegWake.awaitMedia(api, "https://wait.example", "c", System.nanoTime() + 1_500_000_000L, pollMs = 1) { true })
        assertTrue(paths.first(), paths.first().removePrefix("/calls/c/media?wait_ms=").toLong() <= 1500)
        // Stops once the call is no longer current.
        assertNull(LegWake.awaitMedia(MediaApi { _, _, _ -> JSONObject().put("media_transport", "pending") }, null, "c", until, pollMs = 1) { false })
    }

    @Test fun awaitMediaWakesOnTheNodesMediaNotice() {
        MockWebServer().use { server ->
            val remote = AtomicReference<WebSocket>(); val opened = CountDownLatch(1)
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) { remote.set(ws); opened.countDown() }
                override fun onMessage(ws: WebSocket, text: String) { val r = JSONObject(text); ws.send(JSONObject().put("version", 1).put("request_id", r.getString("request_id")).put("status", 200).put("body", JSONObject()).toString()) }
            }))
            val base = server.url("/").toString().trimEnd('/')
            NodeControlSocket.observed(base, setOf("rtc_control_ws_v1", "rtc_leg_events_v1"))
            assertNotNull(NodeControlSocket.request(base, "token", "POST", "/rtc/control/capability", JSONObject()))
            assertTrue(opened.await(2, TimeUnit.SECONDS))
            val selected = java.util.concurrent.atomic.AtomicBoolean()
            val api = MediaApi { _, _, _ -> JSONObject().put("media_transport", if (selected.get()) "webrtc" else "pending") }
            Thread { Thread.sleep(300); selected.set(true); remote.get().send("""{"version":1,"event":"media","call_id":"c"}""") }.start()
            val began = System.nanoTime()
            // Without the notice this node's reads would be a second apart.
            assertNotNull(LegWake.awaitMedia(api, base, "c", began + 8_000_000_000L, pollMs = 5_000) { true })
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 900)
        }
    }

    @Test fun aLegNoticeAsksForAReadOnlyWhenItIsNewer() {
        MockWebServer().use { server ->
            val remote = AtomicReference<WebSocket>(); val opened = CountDownLatch(1)
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) { remote.set(ws); opened.countDown() }
                override fun onMessage(ws: WebSocket, text: String) { val r = JSONObject(text); ws.send(JSONObject().put("version", 1).put("request_id", r.getString("request_id")).put("status", 200).put("body", JSONObject()).toString()) }
            }))
            val base = server.url("/").toString().trimEnd('/')
            NodeControlSocket.observed(base, setOf("rtc_control_ws_v1", "rtc_leg_events_v1"))
            val asked = LinkedBlockingQueue<Any>()
            val wake = LegWake(base, noApi, "leg-1", { 5 }, { false }, { false }) { asked.add(it ?: "read") }
            wake.start()
            try {
                assertEquals(LegWake.Mode.PUSH, wake.mode)
                // Until the socket is up the timer keeps reading every tick.
                assertTrue(wake.readDue(System.nanoTime(), System.nanoTime()))
                assertNotNull(NodeControlSocket.request(base, "token", "POST", "/rtc/control/capability", JSONObject()))
                assertTrue(opened.await(2, TimeUnit.SECONDS))
                val now = System.nanoTime()
                assertFalse(wake.readDue(now, now - 500_000_000L)); assertTrue(wake.readDue(now, now - 1_000_000_000L))
                remote.get().send("""{"version":1,"event":"leg","call_id":"c","leg_id":"other","revision":9}""")
                remote.get().send("""{"version":1,"event":"leg","call_id":"c","leg_id":"leg-1","revision":5}""")
                remote.get().send("""{"version":1,"event":"leg","call_id":"c","leg_id":"leg-1","revision":6}""")
                assertEquals("read", asked.poll(2, TimeUnit.SECONDS)); assertNull(asked.poll(300, TimeUnit.MILLISECONDS))
            } finally { wake.close() }
        }
    }
}
