package com.callagent.rtcmedia

/**
 * Where the time between ringing (or the tap) and two-way audio goes on this
 * phone: one line per setup stage of a call, each measured on the monotonic
 * clock from the call's first stage here and from the previous one. A stage is
 * recorded once per call; a repeat is ignored. Host and gateway each keep their
 * own timeline: their clocks are never compared.
 *
 * Lines go to logcat (tag GsmRtc) and to [onLine], which an app may set to
 * keep them in its own run log. Only ids and durations are logged.
 */
object CallTimeline {
    /** Ringing reached this phone: an incoming call was offered to it. */
    const val RING_RECEIVED = "ring_received"
    /** The user answered an incoming call. */
    const val ANSWER_TAPPED = "answer_tapped"
    /** The user placed an outgoing call. */
    const val DIAL_REQUESTED = "dial_requested"
    /** The call control server committed the host's accept. */
    const val ACCEPT_COMMITTED = "accept_committed"
    /** Gateway: control showed a host's accept, or an outgoing call to place. */
    const val CONTROL_SEEN = "control_seen"
    /** The media admission (leg binding and ICE servers) is in hand. */
    const val MEDIA_SELECTED = "media_selected"
    /** Relay sources for the call are ranked. */
    const val RELAY_RESOLVED = "relay_resolved"
    /** The native peer exists. */
    const val NATIVE_READY = "native_ready"
    const val OFFER_CREATED = "offer_created"
    const val OFFER_SENT = "offer_sent"
    const val OFFER_RECEIVED = "offer_received"
    const val ANSWER_SENT = "answer_sent"
    const val ANSWER_RECEIVED = "answer_received"
    const val ICE_CONNECTED = "ice_connected"
    /** Gateway: the server committed the answering host as the winner. */
    const val WINNER_COMMITTED = "winner_committed"
    /** Gateway: Telecom was asked to answer the cellular call. */
    const val CELLULAR_ANSWER_REQUESTED = "cellular_answer_requested"
    /** The gateway reported (or, on the host, was seen to report) cellular audio. */
    const val CELLULAR_ACTIVE = "cellular_active"
    /** The call counts as up: media connected and cellular audio active. */
    const val AUDIO_READY = "audio_ready"

    private const val MAX_CALLS = 32

    internal var clock: () -> Long = System::nanoTime
    /** Set by an app to keep timeline lines in its own log. */
    @Volatile var onLine: ((String) -> Unit)? = null

    private class Entry(val startedAt: Long, var lastAt: Long) { val stages = HashSet<String>() }
    private val calls = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > MAX_CALLS
    }

    /**
     * Records [stage] for [callId]; the first stage of a call starts its clock.
     * Returns the line logged, or null when this stage was already recorded.
     */
    fun mark(callId: String, stage: String, detail: String = ""): String? {
        val line = synchronized(calls) {
            val now = clock()
            val entry = calls.getOrPut(callId) { Entry(now, now) }
            if (!entry.stages.add(stage)) return null
            val text = "media=webrtc call_id=$callId event=timeline stage=$stage t_ms=${millis(now - entry.startedAt)} " +
                "step_ms=${millis(now - entry.lastAt)}" + if (detail.isBlank()) "" else " $detail"
            entry.lastAt = now
            text
        }
        runCatching { android.util.Log.i("GsmRtc", line) }
        runCatching { onLine?.invoke(line) }
        return line
    }

    /** The timeline stage a media session event marks, if any. */
    fun stageForEvent(event: String): String? = when (event.substringBefore(' ')) {
        "native_ready" -> NATIVE_READY
        "offer_created" -> OFFER_CREATED
        "offer_committed" -> OFFER_SENT
        "offer_received" -> OFFER_RECEIVED
        "answer_committed" -> ANSWER_SENT
        "answer_applied" -> ANSWER_RECEIVED
        "ice_connected", "ice_completed" -> ICE_CONNECTED
        "cellular_active", "cellular_active_seen" -> CELLULAR_ACTIVE
        "media_and_cellular_ready" -> AUDIO_READY
        else -> null
    }

    /** Drops a finished call's timeline. */
    fun forget(callId: String) { synchronized(calls) { calls.remove(callId) } }

    internal fun clearForTests() { synchronized(calls) { calls.clear() }; clock = System::nanoTime; onLine = null }

    private fun millis(nanos: Long) = nanos / 1_000_000
}
