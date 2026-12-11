package com.callagent.rtcmedia

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class RtcAudioSessionRevisionTest {
    @Test fun theAdmissionRevisionLetsTheOfferSkipItsRead() {
        assertEquals(3L, RtcAudioSession.initialRevision(JSONObject().put("revision", 3L)))
    }

    @Test fun anOlderNodeWithoutARevisionStillReadsTheLegFirst() {
        assertEquals(0L, RtcAudioSession.initialRevision(JSONObject()))
        assertEquals(0L, RtcAudioSession.initialRevision(JSONObject().put("revision", 0L)))
        assertEquals(0L, RtcAudioSession.initialRevision(JSONObject().put("revision", -2L)))
    }
}
