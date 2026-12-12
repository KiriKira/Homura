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

    @Test fun anOfferCommittedOnTheStartingRevisionCountsAsRead() {
        // A fresh leg from the admission: nothing to read up to the ACK.
        assertEquals(2L, RtcAudioSession.readAfterOffer(offeredAt = 1, ack = 2, admitted = true, read = 0))
        // An older node: the offer followed a read of revision 4.
        assertEquals(5L, RtcAudioSession.readAfterOffer(offeredAt = 4, ack = 5, admitted = false, read = 4))
        // Something else committed in between (a retried offer): read it first.
        assertEquals(4L, RtcAudioSession.readAfterOffer(offeredAt = 4, ack = 7, admitted = false, read = 4))
        assertEquals(0L, RtcAudioSession.readAfterOffer(offeredAt = 3, ack = 4, admitted = false, read = 0))
    }
}
