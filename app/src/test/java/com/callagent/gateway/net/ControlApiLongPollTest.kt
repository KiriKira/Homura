package com.callagent.gateway.net

import org.junit.Assert.assertEquals
import org.junit.Test

class ControlApiLongPollTest {
    @Test fun aLongPolledReadGetsItsWaitOnTopOfTheReadTimeout() {
        assertEquals(4000, ControlApiClient.longPollMillis("/v1/rtc/legs/l?after=3&wait_ms=4000&active=0"))
        assertEquals(2500, ControlApiClient.longPollMillis("/v1/calls/c/media?wait_ms=2500"))
        assertEquals(0, ControlApiClient.longPollMillis("/v1/rtc/legs/l"))
        assertEquals(10_000, ControlApiClient.longPollMillis("/v1/calls/c/media?wait_ms=99999"))
    }
}
