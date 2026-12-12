package com.callagent.rtcmedia

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CallTimelineTest {
    private var now = 0L
    private val lines = mutableListOf<String>()

    @Before fun setUp() {
        CallTimeline.clearForTests()
        CallTimeline.clock = { now }
        CallTimeline.onLine = { lines += it }
    }

    @After fun tearDown() = CallTimeline.clearForTests()

    @Test fun stagesAreMeasuredFromTheFirstStageAndThePreviousOne() {
        CallTimeline.mark("call-a", CallTimeline.ANSWER_TAPPED)
        now = 120_000_000L
        CallTimeline.mark("call-a", CallTimeline.ACCEPT_COMMITTED)
        now = 500_000_000L
        val line = CallTimeline.mark("call-a", CallTimeline.OFFER_SENT, "sources=2")

        assertEquals("media=webrtc call_id=call-a event=timeline stage=offer_sent t_ms=500 step_ms=380 sources=2", line)
        assertEquals(3, lines.size)
        assertTrue(lines[0].endsWith("stage=answer_tapped t_ms=0 step_ms=0"))
    }

    @Test fun aRepeatedStageIsRecordedOnce() {
        assertNotNull(CallTimeline.mark("call-a", CallTimeline.ICE_CONNECTED))
        now = 1_000_000_000L
        assertNull(CallTimeline.mark("call-a", CallTimeline.ICE_CONNECTED))
        assertEquals(1, lines.size)
    }

    @Test fun callsKeepSeparateClocks() {
        CallTimeline.mark("call-a", CallTimeline.RING_RECEIVED)
        now = 2_000_000_000L
        val line = CallTimeline.mark("call-b", CallTimeline.RING_RECEIVED)
        assertTrue(line!!.contains("t_ms=0 step_ms=0"))
    }

    @Test fun aForgottenCallStartsAgain() {
        CallTimeline.mark("call-a", CallTimeline.RING_RECEIVED)
        CallTimeline.forget("call-a")
        now = 3_000_000_000L
        assertTrue(CallTimeline.mark("call-a", CallTimeline.RING_RECEIVED)!!.contains("t_ms=0"))
    }

    @Test fun mediaEventsMapToStages() {
        assertEquals(CallTimeline.NATIVE_READY, CallTimeline.stageForEvent("native_ready elapsed_ms=40"))
        assertEquals(CallTimeline.OFFER_SENT, CallTimeline.stageForEvent("offer_committed"))
        assertEquals(CallTimeline.ANSWER_SENT, CallTimeline.stageForEvent("answer_committed"))
        assertEquals(CallTimeline.ANSWER_RECEIVED, CallTimeline.stageForEvent("answer_applied"))
        assertEquals(CallTimeline.ICE_CONNECTED, CallTimeline.stageForEvent("ice_connected"))
        assertEquals(CallTimeline.CELLULAR_ACTIVE, CallTimeline.stageForEvent("cellular_active_seen"))
        assertEquals(CallTimeline.AUDIO_READY, CallTimeline.stageForEvent("media_and_cellular_ready"))
        assertNull(CallTimeline.stageForEvent("candidate_committed"))
        assertNull(CallTimeline.stageForEvent("stats selected_pair=relay"))
    }

    @Test fun aFailingAppSinkDoesNotBreakMarking() {
        CallTimeline.onLine = { error("disk full") }
        assertNotNull(CallTimeline.mark("call-a", CallTimeline.RING_RECEIVED))
    }

    @Test fun onlyTheNewestCallsAreKept() {
        repeat(40) { CallTimeline.mark("call-$it", CallTimeline.RING_RECEIVED) }
        // The oldest call was evicted, so its stage counts as new again.
        assertNotNull(CallTimeline.mark("call-0", CallTimeline.RING_RECEIVED))
        assertNull(CallTimeline.mark("call-39", CallTimeline.RING_RECEIVED))
    }
}
