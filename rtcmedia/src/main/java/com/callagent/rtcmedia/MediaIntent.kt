package com.callagent.rtcmedia

/**
 * The latest send (hold) and mute intent for one peer, and how it reaches the native peer.
 *
 * One lock covers both recording an intent with applying it, and publishing the peer with
 * replaying the latest intent. Before this, the signaling worker could publish the peer, read
 * a stale intent, lose the CPU to a hold or mute setter that applied the newer value to the
 * just-published peer, and then replay the stale value over it: a held call kept sending, a
 * muted microphone was reopened, or (on the gateway) enabled audio was switched off again.
 *
 * Constructing and closing the native peer stay outside this lock: WebRTC close can wait for
 * observer callbacks. The peer's lifecycle lock may be taken inside this one, never the reverse.
 *
 * Shared verbatim by Madoka and Homura `rtcmedia`; keep the copies identical.
 */
internal class MediaIntent<T : AutoCloseable>(
    /** Publishes the peer unless the session is closed; must not close a rejected peer. */
    private val tryPublish: (T) -> Boolean,
    /** The published peer, or null before publication and after close. */
    private val published: () -> T?,
    private val applyMute: (T, Boolean) -> Unit,
    private val applyAudio: (T, Boolean) -> Unit,
) {
    private val lock = Any()
    private var audio = false
    private var muted = false

    fun enableAudio(enabled: Boolean) = synchronized(lock) {
        audio = enabled
        published()?.let { applyAudio(it, enabled) }
        Unit
    }

    fun mute(value: Boolean) = synchronized(lock) {
        muted = value
        published()?.let { applyMute(it, value) }
        Unit
    }

    /** Publishes [resource] with the latest intent applied. A rejected resource is closed after
     * this lock is released. */
    fun install(resource: T): Boolean {
        val accepted = synchronized(lock) {
            tryPublish(resource).also { installed ->
                if (installed) {
                    applyMute(resource, muted)
                    applyAudio(resource, audio)
                }
            }
        }
        if (!accepted) resource.close()
        return accepted
    }
}
