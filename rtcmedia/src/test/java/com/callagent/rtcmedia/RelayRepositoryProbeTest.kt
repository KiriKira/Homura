package com.callagent.rtcmedia

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private class MemoryUrls : RelayRepository.NodeUrlStore {
        val nodes = mutableMapOf<String, List<String>>(); var writes = 0
        override fun get(nodeId: String) = nodes[nodeId].orEmpty()
        override fun put(nodeId: String, urls: List<String>) { writes++; nodes[nodeId] = urls }
        override fun remove(nodeId: String) { nodes.remove(nodeId) }
        override fun clear() = nodes.clear()
    }

    @Test fun theFirstCallAfterARestartStillProbesTheNodeRelayWithoutItsCredentials() {
        val stored = MemoryUrls()
        assertEquals(node, RelayRepository.nodeServersForProbe("node-a", node, stored))
        // Only the address is kept; the same admission again writes nothing.
        assertEquals(mapOf("node-a" to listOf("turn:relay.node.example:3478?transport=udp")), stored.nodes)
        RelayRepository.nodeServersForProbe("node-a", node, stored); assertEquals(1, stored.writes)
        // The process restarts: memory is gone, the stored address is probed.
        RelayRepository.retainNodes(emptySet())
        val probed = RelayRepository.nodeServersForProbe("node-a", emptyList(), stored).single()
        assertEquals(node.single().urls, probed.urls)
        assertEquals(null, probed.username); assertEquals(null, probed.credential)
        assertTrue(RelayRepository.nodeServersForProbe("node-b", emptyList(), stored).isEmpty())
        // A changed relay replaces the stored one.
        val moved = listOf(RelayIceServer(listOf("turns:relay2.node.example:5349"), "u", "p"))
        RelayRepository.nodeServersForProbe("node-a", moved, stored)
        assertEquals(listOf("turns:relay2.node.example:5349"), stored.nodes["node-a"])
    }

    @Test fun onlyPlainRelayAddressesAreProbeable() {
        assertTrue(RelayRepository.probeableUrl("turn:relay.example:3478?transport=tcp"))
        assertTrue(RelayRepository.probeableUrl("stun:relay.example"))
        assertFalse(RelayRepository.probeableUrl("https://relay.example"))
        assertFalse(RelayRepository.probeableUrl("turn:user@relay.example"))
        assertFalse(RelayRepository.probeableUrl("turn:relay.example x"))
    }
}
