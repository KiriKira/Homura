package com.callagent.rtcmedia

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class LocalIceQueueTest {
    @Test fun completionDuringSerializationCannotOvertakeFinalCandidate() {
        val queue = LocalIceQueue<String>()
        queue.add("first")
        val firstBatch = queue.drain()
        // Native callbacks run while the signal worker serializes this batch.
        queue.add("last")
        queue.seal()
        assertFalse(firstBatch.complete)
        val finalBatch = queue.drain()
        assertEquals(listOf("first", "last"), firstBatch.candidates + finalBatch.candidates)
        assertTrue(finalBatch.complete)
        assertFalse(queue.hasCandidates())
    }

    @Test fun concurrentDrainObservesEveryCandidateBeforeCompletion() {
        repeat(40) {
            val queue = LocalIceQueue<Int>()
            val start = CountDownLatch(1)
            val producer = thread {
                start.await()
                repeat(512) { queue.add(it); if (it % 7 == 0) Thread.yield() }
                queue.seal()
            }
            start.countDown()
            val received = mutableListOf<Int>()
            while (true) {
                val batch = queue.drain()
                received.addAll(batch.candidates)
                if (batch.complete) break
                Thread.yield()
            }
            producer.join()
            assertEquals((0 until 512).toList(), received)
            assertFalse(queue.hasCandidates())
        }
    }

    @Test fun emptyGatheringCanBeFollowedByCandidatesUntilConnected() {
        val queue = LocalIceQueue<String>()
        // An empty COMPLETE from the platform is not ICE nomination.
        assertFalse(queue.drain().complete)
        assertTrue(queue.add("late-interface-host"))
        assertFalse(queue.drain().complete)
        assertTrue(queue.add("turn-relay"))
        queue.seal()
        val finalBatch = queue.drain()
        assertEquals(listOf("turn-relay"), finalBatch.candidates)
        assertTrue(finalBatch.complete)
    }

    @Test fun callbacksAfterNominationCannotTricklePastEnd() {
        val queue = LocalIceQueue<String>()
        queue.add("selected-relay")
        queue.seal()
        assertFalse(queue.add("later-network"))
        val finalBatch = queue.drain()
        assertEquals(listOf("selected-relay"), finalBatch.candidates)
        assertTrue(finalBatch.complete)
        assertFalse(queue.hasCandidates())
        assertTrue(queue.drain().complete)
    }

    @Test fun aNewGenerationTakesOnlyItsOwnCandidates() {
        val queue = LocalIceQueue<String>()
        assertTrue(queue.add("first", "old"))
        queue.seal()
        queue.restart()
        assertFalse("nothing of the old generation is left", queue.hasCandidates())
        assertFalse("gathered before the new description", queue.add("late", "old"))
        queue.expect(setOf("new"))
        assertFalse(queue.add("later", "old")); assertFalse(queue.add("unnamed"))
        assertTrue(queue.add("fresh", "new"))
        val batch = queue.drain()
        assertEquals(listOf("fresh"), batch.candidates)
        assertFalse(batch.complete)
    }

    @Test fun theOldPathComingBackDoesNotEndTheNewGenerationsCandidates() {
        val queue = LocalIceQueue<String>()
        queue.negotiated(); queue.connected()
        assertTrue(queue.drain().complete)
        queue.restart(); queue.expect(setOf("new"))
        assertTrue(queue.add("host", "new"))
        // The offer is out, its answer is not here yet, and the last generation's path flickers.
        queue.connected()
        assertTrue("a slow relay still answers", queue.add("relay", "new"))
        assertFalse(queue.drain().complete)
        queue.negotiated(); queue.connected()
        assertTrue(queue.drain().complete)
        assertFalse(queue.add("later", "new"))
    }

    @Test fun fragmentsAreReadFromDescriptionsAndCandidates() {
        assertEquals(setOf("abcd", "x/y+"), IceFragments.of("v=0\r\na=ice-ufrag:abcd\r\nm=application 9\r\na=ice-ufrag:x/y+\r\n"))
        assertEquals("ksIE", IceFragments.ofCandidate("candidate:1 1 udp 2113937151 192.0.2.2 50432 typ host generation 1 ufrag ksIE network-cost 999"))
        assertNull(IceFragments.ofCandidate("candidate:1 1 udp 1 192.0.2.2 1 typ host"))
    }
}
