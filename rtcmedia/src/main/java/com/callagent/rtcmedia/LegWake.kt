package com.callagent.rtcmedia

import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Lets a media session learn that its leg changed without waiting for its next
 * 250 ms poll. On a node that advertises rtc_leg_wait_v1 a thread holds one
 * long-polled read at a time; on a node that advertises rtc_leg_events_v1 a
 * control-socket notice triggers a read. Neither carries anything the session
 * applies unchecked, and the session's own polling stays the fallback: [readDue]
 * says when it must still read for itself.
 *
 * [readRevision] is the highest revision the session has READ (never one from
 * its own command's ACK: a peer command committed in between would be skipped).
 *
 * Long-polling is for getting a call up. While [settled] holds (connected, no
 * local signaling left to send) the thread holds no read at all and the
 * session's throttled timer reads alone, as before long-polling existed; it
 * resumes when the session is busy again.
 */
class LegWake(
    private val base: String?,
    private val api: MediaApi,
    private val legId: String,
    /** Highest leg revision this session has read. */
    private val readRevision: () -> Long,
    /** The host's view of cellular_active, to wake when it differs; null for a gateway. */
    private val cellularActive: () -> Boolean?,
    private val closed: () -> Boolean,
    /** True while the call needs no prompt wake-up; read from the wait thread. */
    private val settled: () -> Boolean = { false },
    /** A long-polled read to apply, or null: read now. Called off the session's thread. */
    private val deliver: (JSONObject?) -> Unit,
) : AutoCloseable {
    val mode: Mode = when {
        base == null -> Mode.POLL
        NodeControlSocket.supports(base, "rtc_leg_wait_v1") -> Mode.LONG_POLL
        NodeControlSocket.supports(base, "rtc_leg_events_v1") -> Mode.PUSH
        else -> Mode.POLL
    }
    enum class Mode { POLL, LONG_POLL, PUSH }

    private val owner = "leg-wake-" + UUID.randomUUID()
    @Volatile private var stopped = false
    /** A long-poll is outstanding (or about to be) and the last one did not fail. */
    @Volatile private var healthy = false
    @Volatile private var waitingSince = 0L
    /** False after a failed long-poll until one succeeds: the timer then reads on its own. */
    @Volatile private var trusted = true
    private var thread: Thread? = null

    fun start() {
        when (mode) {
            Mode.LONG_POLL -> {
                // The first long-poll is sent at once: the timer must not read
                // beside it, so it counts as outstanding from here on.
                waitingSince = System.nanoTime()
                healthy = !settled()
                thread = Thread(::loop, "RTC-Wait-${legId.take(8)}").apply { isDaemon = true; start() }
            }
            Mode.PUSH -> NodeControlSocket.onRtcEvent(base!!, owner) { frame ->
                if (frame.optString("event") == "leg" && frame.optString("leg_id") == legId &&
                    frame.optLong("revision", Long.MAX_VALUE) > readRevision()) deliver(null)
            }
            Mode.POLL -> Unit
        }
    }

    /** Whether the session's own timer must read the leg now, given its last read. */
    fun readDue(now: Long, lastRead: Long): Boolean = when (mode) {
        Mode.LONG_POLL -> !(healthy && now - waitingSince < WAIT_MS * 1_000_000L + STALL_GRACE_NS)
        Mode.PUSH -> !NodeControlSocket.rtcEventsLive(base!!) || now - lastRead >= PUSH_FALLBACK_NS
        Mode.POLL -> true
    }

    /** The network under an outstanding long-poll changed: the timer reads on its own until one succeeds. */
    fun distrust() { trusted = false; healthy = false }

    private fun loop() {
        var seen = 0L
        while (!stopped && !closed()) {
            if (settled()) {
                healthy = false
                try { Thread.sleep(SETTLED_CHECK_MS) } catch (_: InterruptedException) { return }
                continue
            }
            val after = maxOf(seen, readRevision())
            val active = cellularActive()
            val began = System.nanoTime()
            waitingSince = began
            healthy = trusted
            try {
                val query = "?after=$after&wait_ms=$WAIT_MS" + (active?.let { "&active=" + if (it) 1 else 0 } ?: "")
                val result = api.request("GET", "/rtc/legs/$legId$query", null)
                val revision = result.getJSONObject("state").getJSONObject("snapshot").getLong("revision")
                seen = maxOf(seen, revision)
                trusted = true
                healthy = true
                if (stopped) return
                deliver(result)
                val changed = revision > after || (active != null && result.optBoolean("cellular_active") != active)
                // A node answering at once with nothing new must not be read in a tight loop.
                if (!changed && System.nanoTime() - began < 100_000_000L) Thread.sleep(250)
            } catch (_: InterruptedException) {
                return
            } catch (_: Throwable) {
                // The session's own polling takes over and reports a lasting failure.
                trusted = false
                healthy = false
                try { Thread.sleep(1000) } catch (_: InterruptedException) { return }
            }
        }
    }

    override fun close() {
        stopped = true
        healthy = false
        thread?.interrupt()
        NodeControlSocket.offRtcEvent(owner)
    }

    companion object {
        /** Clients extend their read timeout by the wait they ask for; servers
         * cap it at 5 s. Each long-polled read also renews the leg's authorization. */
        const val WAIT_MS = 4000L
        /** A long-poll may run this much past its wait before the timer reads again. */
        private const val STALL_GRACE_NS = 2_000_000_000L
        /** With notices, the timer still reads this often in case one is lost. */
        private const val PUSH_FALLBACK_NS = 1_000_000_000L
        /** How often a paused wait thread looks whether the call needs it again. */
        private const val SETTLED_CHECK_MS = 500L

        /**
         * Reads a call's media choice until it is WebRTC, [current] turns false
         * or [untilNanos] passes. Waits on the node when it can (long-poll or a
         * media notice) and otherwise re-reads every [pollMs]. Null if none came.
         */
        fun awaitMedia(api: MediaApi, base: String?, callId: String, untilNanos: Long,
                       pollMs: Long = 150, current: () -> Boolean): JSONObject? {
            val longPoll = base != null && NodeControlSocket.supports(base, "rtc_leg_wait_v1")
            val push = !longPoll && base != null && NodeControlSocket.supports(base, "rtc_leg_events_v1")
            val wake = Semaphore(0)
            val owner = "media-wait-" + UUID.randomUUID()
            if (push) NodeControlSocket.onRtcEvent(base!!, owner) { frame ->
                if (frame.optString("event") == "media" && frame.optString("call_id") == callId) wake.release()
            }
            try {
                while (current()) {
                    val remaining = TimeUnit.NANOSECONDS.toMillis(untilNanos - System.nanoTime())
                    if (remaining <= 0) return null
                    val began = System.nanoTime()
                    val wait = minOf(remaining, WAIT_MS)
                    val next = api.request("GET", "/calls/$callId/media" + if (longPoll) "?wait_ms=$wait" else "", null)
                    if (next.optString("media_transport") == "webrtc") return next
                    if (longPoll && System.nanoTime() - began >= 100_000_000L) continue
                    val pause = if (push && NodeControlSocket.rtcEventsLive(base!!)) 1000L else pollMs
                    wake.tryAcquire(minOf(pause, maxOf(1L, remaining)), TimeUnit.MILLISECONDS)
                    wake.drainPermits()
                }
                return null
            } finally {
                if (push) NodeControlSocket.offRtcEvent(owner)
            }
        }
    }
}
