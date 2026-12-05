package com.callagent.gateway.mesh

import com.callagent.gateway.net.ControlApiException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NodePairingResponderTest {
    private val targets = listOf(
        "https://home.example/v1" to "aaaaaaaa-0000-4000-8000-000000000001",
        "http://192.168.1.20:8080/v1" to "bbbbbbbb-0000-4000-8000-000000000002",
        "https://edge.example" to null
    )

    @Test fun aNodeReachedUnderAnotherAddressIsFoundByItsId() {
        // The phone knows node B by its public name; Homura reaches it on the LAN.
        assertEquals(1, NodePairingResponder.chooseTarget("BBBBBBBB-0000-4000-8000-000000000002", "https://b.example.org/v1", targets))
    }

    @Test fun withoutAnIdTheAddressDecides() {
        assertEquals(0, NodePairingResponder.chooseTarget(null, "https://HOME.example/", targets))
        assertEquals(2, NodePairingResponder.chooseTarget(null, "https://edge.example/v1", targets))
        assertEquals("an id this gateway does not know falls back to an address without an id",
            2, NodePairingResponder.chooseTarget("cccccccc-0000-4000-8000-000000000003", "https://edge.example/v1", targets))
    }

    @Test fun anAddressNamingAnotherServerIsRefused() {
        assertNull("same address, different server", NodePairingResponder.chooseTarget(
            "cccccccc-0000-4000-8000-000000000003", "https://home.example/v1", targets))
        assertNull(NodePairingResponder.chooseTarget(null, "https://unknown.example/v1", targets))
    }

    @Test fun failuresAreReportedAsCodes() {
        fun code(status: Int, retryable: Boolean = false) =
            NodePairingResponder.failureFor(ControlApiException("X", "x", retryable, status))
        assertEquals("node_unsupported", code(404))
        assertEquals("rate_limited", code(429))
        assertEquals("node_refused", code(401))
        assertEquals("node_unreachable", code(503))
        assertEquals("node_unreachable", code(0))
    }
}
