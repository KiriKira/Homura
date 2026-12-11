package com.callagent.rtcmedia

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class RtcCallControlTest {
    private class FakeNode(var revision: Long) : MediaApi {
        val requests = mutableListOf<String>()
        val postedRevisions = mutableListOf<Long>()
        override fun request(method: String, path: String, body: JSONObject?): JSONObject {
            requests += "$method $path"
            if (method == "GET") return JSONObject().put("call_id", "c").put("state_revision", revision)
            val sent = body!!.getLong("revision")
            postedRevisions += sent
            if (sent != revision) throw MediaApiException(409, "CALL_STATE_CONFLICT")
            revision++
            return JSONObject().put("call_id", "c").put("state_revision", revision)
        }
    }

    @Test fun aKnownRevisionSkipsTheReadBeforeTheOperation() {
        val node = FakeNode(revision = 4)
        val answer = RtcCallControl(node).operation("c", "accept", revision = 4)
        assertEquals(listOf("POST /rtc/control/calls/c/operations"), node.requests)
        assertEquals(5, answer.getLong("state_revision"))
    }

    @Test fun aStaleRevisionReadsTheAuthoritativeStateBeforeRetrying() {
        val node = FakeNode(revision = 7)
        RtcCallControl(node).operation("c", "active", revision = 5)
        assertEquals(listOf("POST /rtc/control/calls/c/operations", "GET /rtc/control/calls/c",
            "POST /rtc/control/calls/c/operations"), node.requests)
        assertEquals(listOf(5L, 7L), node.postedRevisions)
    }

    @Test fun withoutARevisionTheOperationReadsFirstAsBefore() {
        val node = FakeNode(revision = 2)
        RtcCallControl(node).operation("c", "hangup")
        assertEquals(listOf("GET /rtc/control/calls/c", "POST /rtc/control/calls/c/operations"), node.requests)
        // A revision of 0 (a snapshot without one) is no revision.
        node.requests.clear()
        RtcCallControl(node).operation("c", "hangup", revision = 0)
        assertEquals("GET /rtc/control/calls/c", node.requests.first())
    }

    @Test fun conflictsStopAfterThreeAuthoritativeAttempts() {
        val node = object : MediaApi {
            var posts = 0
            override fun request(method: String, path: String, body: JSONObject?): JSONObject {
                if (method == "GET") return JSONObject().put("state_revision", 1L)
                posts++; throw MediaApiException(409, "CALL_STATE_CONFLICT")
            }
        }
        try { RtcCallControl(node).operation("c", "accept", revision = 1); fail() }
        catch (error: MediaApiException) { assertEquals(409, error.status) }
        assertEquals(3, node.posts)
    }
}
