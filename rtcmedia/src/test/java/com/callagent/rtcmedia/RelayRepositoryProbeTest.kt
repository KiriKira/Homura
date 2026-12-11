package com.callagent.rtcmedia

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayRepositoryProbeTest {
    private val node = listOf(RelayIceServer(listOf("turn:relay.node.example:3478?transport=udp"), "user", "secret"))

    @After fun clear() = RelayRepository.retainNodes(emptySet())

    @Test fun probingKeepsItsOwnBudgetAfterASlowCredentialFetch() {
        val now = 10_000_000_000L
        // Fetching ended early: probing runs to the shared deadline.
        assertEquals(now + 900_000_000L, RelayRepository.probeDeadline(now + 900_000_000L, now))
        // Fetching used the whole deadline: probing still gets its budget.
        assertEquals(now + RelayRepository.PROBE_BUDGET_NS, RelayRepository.probeDeadline(now - 1, now))
    }

    @Test fun aRingingPrefetchProbesTheNodeRelayFromItsLastAdmission() {
        // No admission yet and none seen: nothing to probe.
        assertTrue(RelayRepository.nodeServersForProbe("node-a", emptyList()).isEmpty())
        // An answer's admission names the node relay ...
        assertEquals(node, RelayRepository.nodeServersForProbe("node-a", node))
        // ... which the next call's prefetch probes before any admission.
        assertEquals(node, RelayRepository.nodeServersForProbe("node-a", emptyList()))
        // Another node's relay is not this node's.
        assertTrue(RelayRepository.nodeServersForProbe("node-b", emptyList()).isEmpty())
        // Without a current node, only the given servers count.
        assertTrue(RelayRepository.nodeServersForProbe(null, emptyList()).isEmpty())
    }

    @Test fun aRemovedNodeForgetsItsRelay() {
        RelayRepository.nodeServersForProbe("node-a", node)
        RelayRepository.retainNodes(setOf("node-b"))
        assertTrue(RelayRepository.nodeServersForProbe("node-a", emptyList()).isEmpty())
    }
}
