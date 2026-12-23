package com.callagent.rtcmedia

import android.content.ContextWrapper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * A host and a gateway session negotiating through a node with the rules of
 * SoulGem's `internal/rtcsignal/leg.go`, over a simulated network where a path
 * works only between the addresses both phones have now. Shared verbatim by
 * Madoka and Homura `rtcmedia`: each app ships one end of this.
 */
class RtcSessionRestartTest {
    /** The leg reducer: exact revisions for SDP and restarts, one generation at a time, repeats by operation id. */
    private class Node {
        var phase = "waiting_offer"; var generation = 1; var revision = 1L; var cellularActive = false
        var signalLifetimeNs = 15_000_000_000L
        private class Signal(val sequence: Long, val from: String, val json: JSONObject, val expires: Long)
        private val signals = mutableListOf<Signal>()
        private val counts = mutableMapOf<String, Int>(); private val ended = mutableSetOf<String>()
        private val receipts = mutableMapOf<String, Pair<String, JSONObject>>()
        val committed = ConcurrentLinkedQueue<String>()
        val unreachable = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        /** Kinds whose next ACK is lost after the commit. */
        val loseAck = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        /** The next reports of cellular audio are answered with these statuses. */
        val activeFailures = ConcurrentLinkedQueue<Int>()

        fun api(side: String, rewrite: (JSONObject) -> JSONObject = { it }) = MediaApi { method, path, body ->
            if (side in unreachable) throw MediaApiException(503, "NETWORK_UNAVAILABLE")
            synchronized(this) {
                when {
                    path.startsWith("/rtc/legs/") && method == "GET" -> rewrite(read(side))
                    path.startsWith("/rtc/legs/") -> {
                        val ack = apply(side, JSONObject(body.toString()))
                        if (loseAck.remove(body!!.getString("kind"))) throw MediaApiException(503, "NETWORK_UNAVAILABLE")
                        JSONObject().put("ack", ack)
                    }
                    path.endsWith("/media/active") -> {
                        activeFailures.poll()?.let { throw MediaApiException(it, "UNAVAILABLE") }
                        if (phase != "negotiated") throw MediaApiException(409, "RTC_CONFLICT")
                        cellularActive = true; JSONObject()
                    }
                    else -> error(path)
                }
            }
        }
        private fun conflict(ok: Boolean) { if (!ok) throw MediaApiException(409, "RTC_CONFLICT") }
        private fun apply(side: String, c: JSONObject): JSONObject {
            val key = side + "/" + c.getString("operation_id"); val digest = c.toString()
            receipts[key]?.let { (before, ack) -> conflict(before == digest); return ack }
            if (phase == "closed") throw MediaApiException(410, "RTC_CLOSED")
            val kind = c.getString("kind")
            conflict(if (kind == "close") c.getInt("generation") <= generation else c.getInt("generation") == generation)
            if (kind in setOf("offer", "answer", "restart")) conflict(c.getLong("revision") == revision)
            when (kind) {
                "offer" -> { assertEquals("host", side); conflict(phase == "waiting_offer"); phase = "waiting_answer" }
                "answer" -> { assertEquals("gateway", side); conflict(phase == "waiting_answer"); phase = "negotiated" }
                "candidate" -> { conflict(side !in ended); counts.merge(side, 1, Int::plus) }
                "end_of_candidates" -> { conflict(side !in ended); ended.add(side) }
                "restart" -> {
                    assertEquals("host", side); conflict(phase == "negotiated")
                    if (generation >= 8) throw MediaApiException(429, "RTC_LIMIT")
                    generation++; phase = "waiting_offer"; signals.clear(); counts.clear(); ended.clear()
                }
                "close" -> { phase = "closed"; signals.clear() }
            }
            revision++
            committed.add("$kind:$side:${c.getInt("generation")}")
            if (kind != "close" && kind != "restart") signals.add(Signal(revision, side, JSONObject()
                .put("sequence", revision).put("sender_id", side).put("recipient_id", other(side))
                .put("generation", c.getInt("generation")).put("kind", kind)
                .apply { if (c.has("sdp")) put("sdp", c.getString("sdp")); if (c.has("ice")) put("ice", c.getJSONObject("ice")) },
                System.nanoTime() + signalLifetimeNs))
            return JSONObject().put("operation_id", c.getString("operation_id")).put("revision", revision).put("generation", generation)
                .also { receipts[key] = digest to it }
        }
        private fun read(side: String): JSONObject {
            val now = System.nanoTime(); val live = signals.filter { it.from != side && it.expires > now }
            val description = live.any { it.json.getString("kind") in setOf("offer", "answer") }
            val wanted = if (side == "gateway") phase != "waiting_offer" else phase == "negotiated"
            val complete = phase == "closed" || live.count { it.json.getString("kind") == "candidate" } == (counts[other(side)] ?: 0) &&
                live.any { it.json.getString("kind") == "end_of_candidates" } == (other(side) in ended) && (!wanted || description)
            val ordered = if (complete) live.sortedBy { if (it.json.getString("kind") in setOf("offer", "answer")) 0 else 1 } else emptyList()
            return JSONObject().put("cellular_active", cellularActive).put("state", JSONObject().put("replay_complete", complete)
                .put("signals", JSONArray(ordered.map { JSONObject(it.json.toString()) }))
                .put("snapshot", JSONObject().put("phase", phase).put("revision", revision).put("generation", generation).put("binding", binding())))
        }
        companion object {
            fun other(side: String) = if (side == "host") "gateway" else "host"
            fun binding() = JSONObject().put("call_id", "call-1").put("leg_id", "leg-1").put("attempt_id", "attempt-1")
                .put("client_id", "host").put("gateway_id", "gateway")
        }
    }

    /** Each phone's address now; a path needs both ends to know the other's current one. */
    private class World { val address = java.util.concurrent.ConcurrentHashMap(mapOf("host" to "wifi", "gateway" to "home")); val peers = java.util.concurrent.ConcurrentHashMap<String, FakePeer>() }

    private class FakePeer(private val world: World, private val side: String, private val session: () -> RtcAudioSession) : MediaPeer {
        private val queue = LocalIceQueue<IceCandidate>()
        @Volatile private var generation = 0
        @Volatile var local = ""; @Volatile var remote = ""
        val known = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        @Volatile override var everConnected = false; private set
        @Volatile var closed = false
        private fun path(): Boolean {
            val peer = world.peers[Node.other(side)] ?: return false
            fun reaches(a: FakePeer, b: FakePeer) = a.remote == b.local && b.local.isNotEmpty() && "${b.local}@${world.address[b.side]}" in a.known
            return !closed && !peer.closed && reaches(this, peer) && reaches(peer, this) && world.address.values.none { it == "none" }
        }
        override val isConnected: Boolean get() = path().also { if (it && !everConnected) { everConnected = true; queue.seal() } }
        override val gatheredCandidates = 1
        override val hasQueuedCandidates get() = queue.hasCandidates()
        override fun takeCandidates() = queue.drain()
        private fun describe(): String {
            generation++; local = "$side$generation"
            val sdp = "v=0\r\na=ice-ufrag:$local\r\n"
            queue.expect(IceFragments.of(sdp))
            queue.add(IceCandidate("0", 0, "candidate:1 1 udp 1 ${world.address[side]} 9 typ host generation 0 ufrag $local"), local)
            session().kick()
            return sdp
        }
        private fun accept(sdp: String) { assertFalse("WebRTC never sees the marker", RestartSupport.marked(sdp)); remote = IceFragments.of(sdp).single(); known.clear() }
        override fun offer() = describe()
        override fun answer(sdp: String): String { accept(sdp); return describe() }
        override fun remoteAnswer(sdp: String) = accept(sdp)
        override fun remoteCandidate(mid: String, index: Int, candidate: String) {
            known.add("${IceFragments.ofCandidate(candidate)}@${candidate.split(' ')[4]}")
        }
        override fun beginGeneration() = queue.restart()
        override fun restartOffer(servers: List<PeerConnection.IceServer>?) = describe()
        override fun sealCandidates() = queue.seal()
        override fun enableAudio(enabled: Boolean) = Unit
        override fun mute(value: Boolean) = Unit
        override fun sendDtmf(digits: String) = Unit
        override fun stats() = Unit
        override fun close() { closed = true }
    }

    private val node = Node(); private val world = World()
    private val failures = ConcurrentLinkedQueue<String>()
    private val events = ConcurrentLinkedQueue<String>()
    private val sessions = mutableListOf<RtcAudioSession>()

    private fun session(side: String, api: MediaApi = node.api(side)): RtcAudioSession {
        val admission = JSONObject().put("call_control", "rtc").put("binding", Node.binding()).put("ice_servers", JSONArray()).put("revision", 1)
        lateinit var session: RtcAudioSession
        session = RtcAudioSession(ContextWrapper(null), admission, api, side == "gateway",
            onFailure = { failures.add("$side:$it") }, onLog = { events.add("$side " + it.substringAfter(" event=")) })
        session.createPeer = { FakePeer(world, side) { session }.also { world.peers[side] = it } }
        sessions += session
        return session
    }
    private fun waitFor(what: String, seconds: Double = 5.0, condition: () -> Boolean) {
        val end = System.nanoTime() + (seconds * 1e9).toLong()
        while (!condition()) {
            if (System.nanoTime() > end) fail("$what; failures=$failures committed=${node.committed} events=$events")
            Thread.sleep(5)
        }
    }
    /** The path itself, not a session's last look at it. */
    private fun up(generation: Int) = node.generation == generation && node.phase == "negotiated" &&
        sessions.all { it.isConnected } && world.peers.values.all { it.isConnected }
    private fun connected(): Pair<RtcAudioSession, RtcAudioSession> {
        val gateway = session("gateway"); val host = session("host")
        gateway.start(); host.start()
        assertTrue("$failures $events", host.awaitConnected(5000)); assertTrue(gateway.awaitConnected(5000))
        gateway.markCellularActive()
        waitFor("cellular audio") { host.cellularActive }
        return host to gateway
    }

    @After fun close() { sessions.forEach { it.close() } }

    @Test fun anOfferOrAnswerLostOnAWeakLinkIsRepeatedAndTheCallStillConnects() {
        node.loseAck.addAll(listOf("offer", "answer"))
        connected()
        assertTrue(node.loseAck.isEmpty())
        assertEquals(1, node.committed.count { it == "offer:host:1" }); assertEquals(1, node.committed.count { it == "answer:gateway:1" })
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test fun leavingWifiMovesTheCallToTheNewNetwork() {
        val (host, _) = connected()
        world.address["host"] = "mobile"
        host.networkChanged()
        waitFor("media over the new network") { up(2) }
        assertTrue(failures.toString(), failures.isEmpty())
        assertEquals(1, node.committed.count { it.startsWith("restart") })
        // The next move works the same way.
        world.address["host"] = "wifi-2"
        host.networkChanged()
        waitFor("a third generation") { up(3) }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test fun theHostAlsoRestartsWhenTheGatewaysNetworkMoved() {
        val (host, _) = connected()
        world.address["gateway"] = "home-2"
        waitFor("the path is seen lost") { !host.isConnected }
        waitFor("media again", 6.0) { up(2) }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test fun anIceFailureOfALiveCallIsRenegotiatedInsteadOfEndingIt() {
        val (host, gateway) = connected()
        world.address["host"] = "mobile"
        host.nativeFailed("ice_failed"); gateway.nativeFailed("ice_failed")
        waitFor("media again") { up(2) }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test fun acknowledgementsLostWithTheOldNetworkRepeatTheSameSteps() {
        val (host, _) = connected()
        node.loseAck.addAll(listOf("restart", "offer"))
        world.address["host"] = "mobile"
        host.networkChanged()
        waitFor("media over the new network") { up(2) }
        assertTrue(node.loseAck.isEmpty())
        assertEquals("one restart, not one per try", 1, node.committed.count { it.startsWith("restart") })
        assertEquals(1, node.committed.count { it == "offer:host:2" })
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test fun aHostOfflineForAWhileRestartsOnceItIsBack() {
        val (host, gateway) = connected()
        node.unreachable.add("host"); world.address["host"] = "none"
        Thread.sleep(3000)
        node.unreachable.clear(); world.address["host"] = "mobile"
        host.networkChanged()
        waitFor("media again", 8.0) { world.peers.values.all { it.isConnected } && host.isConnected && gateway.isConnected }
        assertTrue(failures.toString(), failures.isEmpty())
    }

    @Test fun aGatewayFromBeforeRestartsIsNeverSentOne() {
        // Its answer carries no marker.
        val gateway = session("gateway")
        val host = session("host", node.api("host") { read ->
            val signals = read.getJSONObject("state").getJSONArray("signals")
            for (i in 0 until signals.length()) signals.getJSONObject(i).let { if (it.has("sdp")) it.put("sdp", RestartSupport.strip(it.getString("sdp"))) }
            read
        })
        gateway.start(); host.start()
        assertTrue(host.awaitConnected(5000)); assertTrue(gateway.awaitConnected(5000))
        host.networkChanged()
        Thread.sleep(2500)
        assertEquals(1, node.generation)
        assertEquals(0, node.committed.count { it.startsWith("restart") })
        host.nativeFailed("ice_failed")
        waitFor("the failure is reported as before") { "host:ice_failed" in failures }
    }

    @Test fun aSignalingOutageShorterThanThirtySecondsKeepsAConnectedCall() {
        val (host, gateway) = connected()
        node.unreachable.addAll(listOf("host", "gateway"))
        Thread.sleep(12_000)
        assertTrue(failures.toString(), failures.isEmpty())
        node.unreachable.clear()
        Thread.sleep(500)
        assertTrue(failures.toString(), failures.isEmpty()); assertTrue(host.isConnected && gateway.isConnected)
    }

    @Test fun oneLostReportOfCellularAudioDoesNotEndTheAnsweredCall() {
        val gateway = session("gateway"); val host = session("host")
        gateway.start(); host.start()
        assertTrue(gateway.awaitConnected(5000))
        node.activeFailures.addAll(listOf(503, 409))
        gateway.markCellularActive()
        waitFor("the report gets through") { host.cellularActive && gateway.cellularActive }
        assertTrue(failures.toString(), failures.isEmpty())
    }
}
