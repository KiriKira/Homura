package com.callagent.gateway.net

import android.content.Context
import com.callagent.gateway.data.CredentialStore
import com.callagent.gateway.data.SessionSource
import com.callagent.gateway.rtc.mayHaveCommittedCreate
import com.callagent.rtcmedia.MediaApi
import com.callagent.rtcmedia.MediaApiException
import com.callagent.rtcmedia.RtcCallControl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ControlApiNetworkFailureTest {
    private fun client(server: MockWebServer): ControlApiClient {
        val base = server.url("/").toString().trimEnd('/')
        val session = CredentialStore.Session(gatewayId = "gateway", accessToken = "access", accessExpiresAt = "2099-01-01T00:00:00Z",
            refreshToken = "refresh", refreshExpiresAt = "2099-02-01T00:00:00Z", controlBaseUrl = base)
        return ControlApiClient(RuntimeEnvironment.getApplication(), base, object : SessionSource {
            override fun load(context: Context) = session
            override fun saveIfCurrent(context: Context, expected: CredentialStore.Session, replacement: CredentialStore.Session) = true
            override fun beginRefresh(context: Context, expected: CredentialStore.Session) = expected
            override fun clearIfCurrent(context: Context, expected: CredentialStore.Session) = true
        }, 3000)
    }

    @Test fun aRequestWithoutAnAnswerIsNotTakenForARefusal() {
        val server = MockWebServer().apply { start() }
        val client = client(server)
        server.shutdown()
        val failure = assertThrows(MediaApiException::class.java) { client.rtcRequest("GET", "/rtc/legs/leg-1", null) }
        assertEquals(503, failure.status); assertEquals("NETWORK_UNAVAILABLE", failure.code)
        assertTrue("the node may have taken the call", mayHaveCommittedCreate(failure))
    }

    @Test fun aRefusalKeepsItsOwnStatusAndCode() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":{"code":"RTC_CONFLICT"}}"""))
            val failure = assertThrows(MediaApiException::class.java) { client(server).rtcRequest("GET", "/rtc/legs/leg-1", null) }
            assertEquals(409, failure.status); assertEquals("RTC_CONFLICT", failure.code)
        }
    }

    @Test fun aCallOperationLostOnTheWayIsSentAgainUnchanged() {
        MockWebServer().use { server ->
            // Read, then cut: the platform may repeat a request once by itself, so cut that too.
            repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)) }
            server.enqueue(MockResponse().setBody("""{"call_id":"call-1","state":"active"}"""))
            val client = client(server)
            val control = RtcCallControl(MediaApi { method, path, body -> client.rtcRequest(method, path, body) })
            assertEquals("active", control.operation("call-1", "winner", "host", revision = 4).getString("state"))
            val operations = (1..3).map { JSONObject(server.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8()).getString("operation_id") }
            assertEquals(1, operations.toSet().size)
        }
    }

    @Test fun aChangeOfNetworkEndsTheLegRequestsStuckOnTheOldOneAndNothingElse() {
        MockWebServer().use { server ->
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                val seen = java.util.concurrent.ConcurrentHashMap<String, Int>()
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                    // The leg's first request hangs like one on a Wi-Fi that went silent; the control list is only slow.
                    if (request.path!!.contains("/legs/") && seen.merge(request.path!!, 1, Int::plus) == 1) MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    else MockResponse().setBody("{}").setHeadersDelay(if (request.path!!.contains("/legs/")) 0 else 700, TimeUnit.MILLISECONDS)
            }
            val client = client(server)
            fun timed(path: String) = CompletableFuture.supplyAsync {
                val began = System.nanoTime()
                runCatching { client.rtcRequest("GET", path, null) } to (System.nanoTime() - began) / 1_000_000
            }
            val leg = timed("/rtc/legs/leg-1"); val control = timed("/rtc/control/calls")
            repeat(2) { assertNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
            Thread.sleep(100)
            client.abandonLegRequests()
            val (outcome, took) = leg.get(5, TimeUnit.SECONDS)
            assertTrue("$took ms", took < 2000)
            outcome.exceptionOrNull()?.let { assertEquals(503, (it as MediaApiException).status) }
            assertTrue("a call operation is left to finish", control.get(5, TimeUnit.SECONDS).first.isSuccess)
        }
    }
}
