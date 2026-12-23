package com.callagent.rtcmedia

import org.junit.Assert.*
import org.junit.Test

class IceRecoveryTest {
    private fun s(seconds: Double) = (seconds * 1e9).toLong()
    private fun live(supported: Boolean = true) = IceRecovery().apply { this.supported = supported; observe(true, true, s(1.0)) }

    @Test fun aNewDefaultNetworkRestartsAtOnceEvenWhileTheOldPathWorks() {
        val recovery = live()
        assertNull(recovery.due(s(2.0)))
        recovery.networkChanged()
        assertEquals("network_changed", recovery.due(s(2.0)))
        recovery.started(s(2.0))
        assertNull("one restart per change", recovery.due(s(20.0)))
    }

    @Test fun aShortGapIsLeftToIceAndALongerOneRestarts() {
        val recovery = live()
        recovery.observe(false, true, s(10.0))
        assertNull(recovery.due(s(11.4)))
        assertEquals("ice_disconnected", recovery.due(s(11.5)))
        recovery.observe(true, true, s(11.4))
        assertNull(recovery.due(s(30.0)))
    }

    @Test fun anIceFailureOutlivesTheMomentTheConnectionStillSaysConnected() {
        val recovery = live()
        recovery.pathFailed(s(10.0))
        recovery.observe(true, true, s(10.0))
        assertEquals("ice_failed", recovery.due(s(10.0)))
        // A path that is still there a second later did not fail after all.
        recovery.observe(true, true, s(11.0))
        assertNull(recovery.due(s(11.0)))
        // One that went and came back is mended, however soon.
        recovery.pathFailed(s(20.0)); recovery.observe(false, true, s(20.1))
        assertEquals("ice_failed", recovery.due(s(20.1)))
        recovery.observe(true, true, s(20.2))
        assertNull(recovery.due(s(20.2)))
    }

    @Test fun repeatedRestartsWaitForTheOneBeforeAndStopAtTheNodesLimit() {
        val recovery = live()
        recovery.observe(false, true, s(10.0))
        recovery.started(s(12.0))
        assertNull(recovery.due(s(16.9)))
        assertNotNull(recovery.due(s(17.0)))
        recovery.started(s(17.0))
        assertNull(recovery.due(s(24.9)))
        assertNotNull(recovery.due(s(25.0)))
        // A new network does not wait out the backoff of the old one.
        recovery.started(s(25.0)); recovery.networkChanged()
        assertEquals("network_changed", recovery.due(s(27.0)))
        repeat(IceRecovery.MAX_RESTARTS - 3) { recovery.started(s(27.0)) }
        recovery.networkChanged()
        assertNull(recovery.due(s(100.0)))
    }

    @Test fun aLateAnswerGivesItsGenerationTimeToConnect() {
        val recovery = live()
        recovery.observe(false, true, s(10.0)); recovery.started(s(12.0))
        recovery.answered(s(24.0))
        assertNull(recovery.due(s(28.9)))
        assertNotNull(recovery.due(s(29.0)))
        recovery.networkChanged()
        assertEquals("a new network does not wait for it", "network_changed", recovery.due(s(24.1)))
    }

    @Test fun aLostPathIsGivenUpAfterThirtySecondsOrTenWithoutRestartsAtBothEnds() {
        for ((supported, limit) in listOf(true to 30.0, false to 10.0)) {
            val recovery = live(supported)
            recovery.observe(false, true, s(10.0)); recovery.observe(false, true, s(12.0))
            assertFalse(recovery.giveUp(s(10.0 + limit)))
            assertTrue(recovery.giveUp(s(10.1 + limit)))
        }
    }

    @Test fun nothingRestartsWithoutThePeersSupport() {
        val recovery = live(supported = false)
        recovery.networkChanged(); recovery.pathFailed(s(1.5)); recovery.observe(false, true, s(2.0))
        assertNull(recovery.due(s(60.0)))
    }

    @Test fun theMarkerSurvivesTheWireAndIsRemovedBeforeWebRtcSeesIt() {
        val sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:0\r\n"
        val marked = RestartSupport.mark(sdp)
        assertTrue(marked.endsWith("a=x-gsm-ice-restart:1\r\n"))
        assertTrue(RestartSupport.marked(marked)); assertFalse(RestartSupport.marked(sdp))
        assertEquals(marked, RestartSupport.mark(marked))
        assertEquals(sdp, RestartSupport.strip(marked)); assertEquals(sdp.replace("\r\n", "\n"), RestartSupport.strip(marked.replace("\r\n", "\n")))
        assertEquals(sdp, RestartSupport.strip(sdp))
    }

    @Test fun redIsPreferredOnlyAroundOpus() {
        assertEquals(listOf("red", "opus"), AudioProfile.preferred(listOf("opus", "red", "PCMU")) { it })
        assertEquals(listOf("opus"), AudioProfile.preferred(listOf("PCMU", "opus")) { it })
        assertEquals(emptyList<String>(), AudioProfile.preferred(listOf("red", "PCMU")) { it })
    }
}
