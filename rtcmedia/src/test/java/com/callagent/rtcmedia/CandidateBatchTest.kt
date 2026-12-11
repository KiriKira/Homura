package com.callagent.rtcmedia

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CandidateBatchTest {
    @After fun clear() { NodeControlSocket.clearForTests() }
    private fun ice(port: Int) = JSONObject().put("candidate", "candidate:1 1 UDP 1 192.0.2.1 $port typ host").put("sdp_mid", "0").put("sdp_mline_index", 0)

    @Test fun onlyNodesThatAdvertiseBatchesGetThem() {
        assertFalse(CandidateBatch.supported(null))
        assertFalse(CandidateBatch.supported("https://old.example"))
        NodeControlSocket.observed("https://new.example", setOf("rtc_signal_batch_v1"))
        assertTrue(CandidateBatch.supported("https://new.example/v1"))
    }

    @Test fun aFrameCarriesEachItemWithTheOperationIdItWasQueuedWith() {
        val items = listOf(CandidateBatch.Item("a", ice(1)), CandidateBatch.Item("b", ice(2)), CandidateBatch.Item("c", null))
        val frame = CandidateBatch.frame("call", "leg", "attempt", 1, items)
        assertEquals(setOf("version", "call_id", "leg_id", "attempt_id", "generation", "items"), frame.keys().asSequence().toSet())
        assertEquals(2, frame.getInt("version"))
        val sent = frame.getJSONArray("items")
        assertEquals(listOf("a", "b", "c"), (0 until sent.length()).map { sent.getJSONObject(it).getString("operation_id") })
        assertEquals("candidate", sent.getJSONObject(0).getString("kind"))
        assertEquals(2, sent.getJSONObject(1).getJSONObject("ice").getString("candidate").substringAfter("192.0.2.1 ").substringBefore(" ").toInt())
        assertEquals(setOf("operation_id", "kind"), sent.getJSONObject(2).keys().asSequence().toSet())
        assertEquals("end_of_candidates", sent.getJSONObject(2).getString("kind"))
    }

    @Test fun aBatchTakesAtMostSixteenItemsAndStopsAtTheEnd() {
        val queue = (1..20).map { CandidateBatch.Item("c$it", ice(it)) }
        assertEquals(16, CandidateBatch.take(queue).size)
        val ended = (1..3).map { CandidateBatch.Item("c$it", ice(it)) } + CandidateBatch.Item("end", null)
        assertEquals(listOf("c1", "c2", "c3", "end"), CandidateBatch.take(ended).map { it.operationId })
        assertThrows(IllegalArgumentException::class.java) {
            CandidateBatch.frame("call", "leg", "attempt", 1, listOf(CandidateBatch.Item("end", null), CandidateBatch.Item("c", ice(1))))
        }
    }
}
