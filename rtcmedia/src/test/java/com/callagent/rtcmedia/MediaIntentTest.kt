package com.callagent.rtcmedia

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Shared verbatim by Madoka and Homura `rtcmedia`; keep the copies identical. */
class MediaIntentTest {
    private class Peer : AutoCloseable {
        @Volatile var audio: Boolean? = null
        @Volatile var muted: Boolean? = null
        val closes = AtomicInteger()
        override fun close() { closes.incrementAndGet() }
    }

    /** Minimal stand-in for the session's peer slot. */
    private class Slot {
        @Volatile var closed = false
        @Volatile var peer: Peer? = null
        @Synchronized fun publish(p: Peer): Boolean = if (closed) false else { peer = p; true }
        fun current(): Peer? = if (closed) null else peer
    }

    private fun intent(slot: Slot, mute: (Peer, Boolean) -> Unit = { p, v -> p.muted = v },
                       audio: (Peer, Boolean) -> Unit = { p, v -> p.audio = v }) =
        MediaIntent(slot::publish, slot::current, mute, audio)

    @Test fun intentSetBeforeInstallIsReplayedOnInstall() {
        val slot = Slot()
        val intent = intent(slot)
        intent.mute(true)
        intent.enableAudio(true)
        val peer = Peer()
        assertTrue(intent.install(peer))
        assertEquals(true, peer.muted)
        assertEquals(true, peer.audio)
    }

    /** A send-state change arriving while the worker replays the intent it read at install
     * must win over the stale replay. */
    @Test fun audioChangeRacingTheInstallReplayIsNeverOverwritten() {
        val slot = Slot()
        val replaying = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val intent = intent(slot, audio = { p, v ->
            if (p.audio == null) { replaying.countDown(); check(resume.await(5, TimeUnit.SECONDS)) }
            p.audio = v
        })
        val peer = Peer()
        val installer = Thread { intent.install(peer) }.apply { start() }
        assertTrue(replaying.await(5, TimeUnit.SECONDS))
        // The peer is already published; the replay of "not sending" is paused mid-flight.
        assertSame(peer, slot.peer)
        val change = Thread { intent.enableAudio(true) }.apply { start() }
        assertTrue("the change must wait for the replay instead of interleaving with it", waitBlocked(change))
        resume.countDown()
        installer.join(5000); change.join(5000)
        assertFalse(installer.isAlive || change.isAlive)
        assertEquals(true, peer.audio)
    }

    @Test fun holdRacingTheInstallReplayIsNeverOverwritten() {
        val slot = Slot()
        val replaying = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val intent = intent(slot, audio = { p, v ->
            if (p.audio == null) { replaying.countDown(); check(resume.await(5, TimeUnit.SECONDS)) }
            p.audio = v
        })
        intent.enableAudio(true)
        val peer = Peer()
        val installer = Thread { intent.install(peer) }.apply { start() }
        assertTrue(replaying.await(5, TimeUnit.SECONDS))
        val hold = Thread { intent.enableAudio(false) }.apply { start() }
        assertTrue(waitBlocked(hold))
        resume.countDown()
        installer.join(5000); hold.join(5000)
        assertEquals(false, peer.audio)
    }

    @Test fun muteRacingTheInstallReplayIsNeverOverwritten() {
        val slot = Slot()
        val replaying = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val intent = intent(slot, mute = { p, v ->
            if (p.muted == null) { replaying.countDown(); check(resume.await(5, TimeUnit.SECONDS)) }
            p.muted = v
        })
        val peer = Peer()
        val installer = Thread { intent.install(peer) }.apply { start() }
        assertTrue(replaying.await(5, TimeUnit.SECONDS))
        val mute = Thread { intent.mute(true) }.apply { start() }
        assertTrue(waitBlocked(mute))
        resume.countDown()
        installer.join(5000); mute.join(5000)
        assertEquals(true, peer.muted)
    }

    @Test fun closedSessionRejectsAndClosesThePeerWithoutApplyingIntent() {
        val slot = Slot().apply { closed = true }
        val intent = intent(slot)
        intent.enableAudio(true)
        val peer = Peer()
        assertFalse(intent.install(peer))
        assertEquals(1, peer.closes.get())
        assertNull(peer.audio)
        intent.enableAudio(false)
        assertNull("a closed session must not touch any peer", peer.audio)
    }

    private fun waitBlocked(thread: Thread): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.BLOCKED) return true
            if (!thread.isAlive) return false
            Thread.sleep(5)
        }
        return false
    }
}
