package com.callagent.gateway.ui

import com.callagent.gateway.ui.GatewayHealth.Action
import com.callagent.gateway.ui.GatewayHealth.Input
import com.callagent.gateway.ui.GatewayHealth.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GatewayHealthTest {
    private val sms = Input(paired = true, readable = true, backgroundEnabled = true, backgroundRunning = true,
        voiceRunning = false, callControlReady = false, stepsLeft = 0, connection = "实时连接正常 · 14:02 同步过")

    @Test
    fun pairingComesBeforeEverythingElse() {
        val state = GatewayHealth.of(sms.copy(paired = false, readable = false, backgroundEnabled = false, stepsLeft = 3))
        assertEquals(Tone.SETUP, state.tone)
        assertEquals(Action.PAIR, state.action)
        assertEquals("去配对", state.actionLabel)
    }

    @Test
    fun aStoppedGatewaySaysSoAndOffersToStart() {
        val state = GatewayHealth.of(sms.copy(backgroundEnabled = false, backgroundRunning = false, stepsLeft = 1))
        assertEquals(Tone.ATTENTION, state.tone)
        assertEquals(Action.ENABLE_BACKGROUND, state.action)
        // The connection label still reads "paused" until the service is up; the card must not contradict itself.
        val starting = GatewayHealth.of(sms.copy(backgroundRunning = false, connection = "已暂停"))
        assertEquals("正在启动", starting.headline)
        assertEquals("通常几秒内就会连上。", starting.detail)
    }

    @Test
    fun stepsLeftAreCounted() {
        assertEquals("还差一步", GatewayHealth.of(sms.copy(stepsLeft = 1)).headline)
        assertEquals("还差 2 步", GatewayHealth.of(sms.copy(stepsLeft = 2)).headline)
    }

    @Test
    fun smsOnlyIsAFinishedStateAndCallsAreReportedOnlyWhenReady() {
        val smsOnly = GatewayHealth.of(sms)
        assertEquals(Tone.GOOD, smsOnly.tone)
        assertEquals("短信在线", smsOnly.headline)
        assertEquals(sms.connection, smsOnly.detail)
        assertNull(smsOnly.actionLabel)
        val connecting = GatewayHealth.of(sms.copy(voiceRunning = true))
        assertEquals(Tone.WORKING, connecting.tone)
        assertEquals(Action.RECONNECT, connecting.action)
        assertEquals("通话和短信都在线", GatewayHealth.of(sms.copy(voiceRunning = true, callControlReady = true)).headline)
    }

    @Test
    fun anUnreadableStateIsNotReportedAsWorking() {
        assertEquals(Tone.ATTENTION, GatewayHealth.of(sms.copy(readable = false)).tone)
    }
}
