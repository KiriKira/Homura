package com.callagent.rtcmedia

/**
 * Decides when a host moves a live call to a new ICE generation, and when a
 * lost path is given up. A phone that leaves Wi-Fi keeps its call only if both
 * ends gather candidates again: the first generation's addresses are gone for
 * good. The node has always accepted the restart (up to [MAX_RESTARTS] per
 * leg, by the host only); the audio, the keys and the call itself go on.
 *
 * Pure bookkeeping on one thread, except [networkChanged] and [pathFailed]
 * which any thread may call. Shared verbatim by Madoka and Homura `rtcmedia`.
 */
internal class IceRecovery {
    /** Both ends understand a new generation (see [RestartSupport]); until then a lost path only waits. */
    @Volatile var supported = false
    @Volatile private var changed = false
    /** When the path was last reported failed, or 0. */
    @Volatile private var failedAt = 0L
    private var restarts = 0
    /** Restarts since the path last worked: each waits longer for the one before it. */
    private var attempts = 0
    private var restartedAt = 0L
    private var answeredAt = 0L
    private var lostAt = 0L

    /** This phone's default network moved: the current path is dead or about to be. */
    fun networkChanged() { changed = true }

    /** ICE gave up on every pair, or part of this generation's signaling expired unread. */
    fun pathFailed(now: Long) { failedAt = now }

    /** The path's state now; [ever] once it has worked in this call. */
    fun observe(connected: Boolean, ever: Boolean, now: Long) {
        if (connected) {
            // ICE reports its failure before the connection's state follows: only a path that
            // came back, or that never went, has outlived the report.
            if (failedAt != 0L && (lostAt != 0L || now - failedAt >= FAILURE_SETTLES_NS)) failedAt = 0L
            lostAt = 0L; attempts = 0
        } else if (ever && lostAt == 0L) lostAt = now
    }

    /** Why the host should restart ICE now, or null. */
    fun due(now: Long): String? {
        if (!supported || restarts >= MAX_RESTARTS) return null
        // The path has its time from the answer on, which a weak link may have held up for long;
        // a restart then would only throw away the one about to work. A new network waits for neither.
        if (restarts > 0 && now - (if (changed) restartedAt else maxOf(restartedAt, answeredAt)) < spacing()) return null
        return when {
            changed -> "network_changed"
            failedAt != 0L -> "ice_failed"
            lostAt != 0L && now - lostAt >= LOST_BEFORE_RESTART_NS -> "ice_disconnected"
            else -> null
        }
    }

    fun started(now: Long) {
        restarts++; attempts++
        restartedAt = now
        changed = false; failedAt = 0L
    }

    /** The peer's answer is applied: the current generation can connect from now on. */
    fun answered(now: Long) { answeredAt = now }

    /** The path has been gone too long. Without restarts at both ends it rarely comes back at all. */
    fun giveUp(now: Long): Boolean =
        lostAt != 0L && now - lostAt > if (supported) TOLERANCE_NS else TOLERANCE_WITHOUT_RESTART_NS

    /** A network that flaps restarts once per settling, not once per callback. */
    private fun spacing(): Long = if (changed) SETTLE_NS else when (attempts) {
        0 -> SETTLE_NS
        1 -> 5_000_000_000L
        else -> 8_000_000_000L
    }

    companion object {
        /** The node numbers a leg's generations 1 to 8. */
        const val MAX_RESTARTS = 7
        /** ICE often mends a short gap itself; a restart then would only cost traffic. */
        const val LOST_BEFORE_RESTART_NS = 1_500_000_000L
        /** The connection's own state follows ICE's failure well within this. */
        const val FAILURE_SETTLES_NS = 1_000_000_000L
        const val SETTLE_NS = 2_000_000_000L
        /**
         * How long a connected call outlives its path or its signaling. The same
         * 30 s a host already grants a lost network, and well inside the node's
         * authorization, which every read renews to at least 30 s.
         */
        const val TOLERANCE_NS = 30_000_000_000L
        const val TOLERANCE_WITHOUT_RESTART_NS = 10_000_000_000L
    }
}

/**
 * How each end learns that the other can restart ICE. An app from before
 * restarts ends the call when it sees a second generation, so a host may only
 * send one after the answer said it is understood. The marker is an SDP
 * attribute: WebRTC ignores one it does not know, and so do older apps.
 */
internal object RestartSupport {
    private const val LINE = "a=x-gsm-ice-restart:1"

    fun mark(sdp: String): String = if (marked(sdp)) sdp else sdp.trimEnd('\r', '\n') + "\r\n$LINE\r\n"
    fun marked(sdp: String): Boolean = sdp.lineSequence().any { it.trimEnd('\r') == LINE }
    fun strip(sdp: String): String = if (!marked(sdp)) sdp else
        sdp.split("\n").filterNot { it.trimEnd('\r') == LINE }.joinToString("\n")
}
