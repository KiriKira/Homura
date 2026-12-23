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

    /** The words are those the service, the boot receiver and the settings record. */
    @Test
    fun aServiceAndroidRefusedToStartIsNotSaidToBeStarting() {
        listOf("Android did not allow the foreground service to start; open the app and retry",
            "Android did not allow the background service to start; open the app and retry",
            "Android refused the foreground service start; open the app and retry").forEach { issue ->
            val state = GatewayHealth.of(sms.copy(backgroundRunning = false, trouble = GatewayHealth.troubleOf(false, issue)))
            assertEquals(Tone.ATTENTION, state.tone)
            assertEquals("后台服务未能启动", state.headline)
            assertEquals(Action.ENABLE_BACKGROUND, state.action)
            assertEquals("once it runs, that is over", GatewayHealth.Trouble.NONE, GatewayHealth.troubleOf(true, issue))
        }
    }

    @Test
    fun anUnreachableServerIsNotSaidToBeOnline() {
        val trouble = GatewayHealth.troubleOf(true, "Control sync failed (NETWORK_ERROR); retrying in 30s")
        listOf(sms, sms.copy(voiceRunning = true), sms.copy(voiceRunning = true, callControlReady = true), sms.copy(stepsLeft = 1)).forEach {
            val state = GatewayHealth.of(it.copy(trouble = trouble, connection = "正在重试 · 14:02 同步过"))
            assertEquals(Tone.ATTENTION, state.tone)
            assertEquals("无法连接服务器", state.headline)
            assertEquals(Action.RECONNECT, state.action)
            assertEquals("短信暂时送不到主手机，会自动重试。\n正在重试 · 14:02 同步过", state.detail)
        }
    }

    @Test
    fun whatDoesNotStopMessagesIsNoTrouble() {
        listOf(null, "", "Wake channel could not be opened; HTTPS polling will continue",
            "Wake channel disconnected; HTTPS polling remains active",
            "Control sync failed; primary retry in 30s while a secondary node is healthy").forEach {
            assertEquals(it, GatewayHealth.Trouble.NONE, GatewayHealth.troubleOf(true, it))
        }
    }

    @Test
    fun aPairingTheServerEndedAsksForANewOne() {
        val trouble = GatewayHealth.troubleOf(false, "Pair this device again to resume background sync")
        val state = GatewayHealth.of(sms.copy(backgroundRunning = false, trouble = trouble))
        assertEquals("需要重新配对", state.headline)
        assertEquals(Action.PAIR, state.action)
    }

    @Test
    fun aTapLeadsToWhatTheCardSpeaksOf() {
        assertEquals(GatewayHealth.Page.LOGS, GatewayHealth.of(sms.copy(readable = false)).opens)
        assertEquals(GatewayHealth.Page.SIMS, GatewayHealth.of(sms.copy(stepsLeft = 1)).opens)
        assertEquals(GatewayHealth.Page.BACKGROUND, GatewayHealth.of(sms).opens)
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
