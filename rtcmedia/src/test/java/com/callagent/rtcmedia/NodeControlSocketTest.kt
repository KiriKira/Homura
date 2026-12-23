package com.callagent.rtcmedia

import okhttp3.*
import okhttp3.mockwebserver.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class NodeControlSocketTest {
    @After fun close(){NodeControlSocket.clearForTests()}
    @Test fun ordinaryNodesAndUnnegotiatedPathsRetainHttpFallback() {
        assertNull(NodeControlSocket.request("https://example.org","opaque","GET","/rtc/control/calls",null))
        NodeControlSocket.observed("https://example.org",setOf("rtc_control_ws_v1"))
        assertNull(NodeControlSocket.request("https://example.org","opaque","POST","/admin/tokens",JSONObject()))
    }
    @Test fun idleSnapshotsAndEmptyCommandPollsReuseSocketAndRefreshRotatesInPlace() {
        MockWebServer().use { server->
            val messages=AtomicInteger();val sockets=AtomicInteger();var remote:WebSocket?=null
            val opened=CountDownLatch(1)
            server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener(){
                override fun onOpen(ws:WebSocket,response:Response){sockets.incrementAndGet();remote=ws;opened.countDown();ws.send("""{"version":1,"event":"snapshot","calls":[]}""")}
                override fun onMessage(ws:WebSocket,text:String){
                    messages.incrementAndGet();val r=JSONObject(text)
                    val body=when(r.getString("path")){
                        "/auth/refresh"->JSONObject().put("access_token","next-token")
                        "/rtc/control/calls"->JSONObject().put("version",1).put("calls",JSONArray())
                        else->JSONObject().put("commands",JSONArray())
                    }
                    ws.send(JSONObject().put("version",1).put("request_id",r.getString("request_id")).put("status",200).put("body",body).toString())
                }
            }))
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1"))
            assertNotNull(NodeControlSocket.request(base,"first-token","GET","/gateways/g/commands?limit=100",null))
            assertTrue(opened.await(2,TimeUnit.SECONDS));NodeControlSocket.request(base,"first-token","GET","/gateways/g/commands?limit=100",null);val before=messages.get()
            repeat(24*60*2){assertNotNull(NodeControlSocket.request(base,"first-token","GET","/gateways/g/commands?limit=100",null))}
            assertEquals(before,messages.get())
            assertNotNull(NodeControlSocket.request(base,"first-token","POST","/auth/refresh",JSONObject().put("refresh_token","opaque"),idempotencyKey="same-retry-key"))
            assertNotNull(NodeControlSocket.request(base,"next-token","GET","/gateways/g/commands?limit=100",null))
            assertEquals(1,sockets.get());assertEquals(1,server.requestCount)
            remote!!.close(1008,"revoked")
            Thread.sleep(100)
            assertNull(NodeControlSocket.request(base,"next-token","GET","/gateways/g/commands?limit=100",null,100))
        }
    }
    @Test fun rateLimitDoesNotTriggerHttpOrReconnectStorm() {
        MockWebServer().use { server->
            val requests=AtomicInteger()
            server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener(){
                override fun onMessage(ws:WebSocket,text:String){requests.incrementAndGet();val r=JSONObject(text);ws.send(JSONObject().put("version",1).put("request_id",r.getString("request_id")).put("status",429).put("retry_after",60).put("body",JSONObject().put("error",JSONObject().put("code","RATE_LIMITED"))).toString())}
            }))
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1"))
            repeat(5){try{NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject());fail()}catch(e:MediaApiException){assertEquals(429,e.status)}}
            assertEquals(1,requests.get());assertEquals(1,server.requestCount)
        }
    }
    @Test fun serverSnapshotsNeverSubstituteForBusinessLeaseRenewals() {
        var time=100_000_000_000L;NodeControlSocket.clock={time}
        MockWebServer().use{server->
            val messages=AtomicInteger();var remote:WebSocket?=null
            val calls=JSONArray().put(JSONObject().put("state","connecting"))
            server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener(){
                override fun onOpen(ws:WebSocket,response:Response){remote=ws}
                override fun onMessage(ws:WebSocket,text:String){messages.incrementAndGet();val request=JSONObject(text);ws.send(JSONObject().put("version",1).put("request_id",request.getString("request_id")).put("status",200).put("body",JSONObject().put("version",1).put("calls",calls)).toString())}
            }))
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1"))
            assertNotNull(NodeControlSocket.request(base,"token","GET","/rtc/control/calls",null));assertEquals(1,messages.get())
            time+=6_000_000_000L
            val pushed=CountDownLatch(1);NodeControlSocket.listen(base,"lease-test"){pushed.countDown()}
            remote!!.send(JSONObject().put("version",1).put("event","snapshot").put("calls",calls).toString())
            assertTrue(pushed.await(2,TimeUnit.SECONDS))
            assertNotNull(NodeControlSocket.request(base,"token","GET","/rtc/control/calls",null));assertEquals(2,messages.get())
        }
    }

    @Test fun unlistenedSocketsCloseWhenIdleWhileWakeChannelsStay() {
        var time=100_000_000_000L;NodeControlSocket.clock={time}
        MockWebServer().use{server->
            repeat(2){server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener(){
                override fun onMessage(ws:WebSocket,text:String){val r=JSONObject(text);ws.send(JSONObject().put("version",1).put("request_id",r.getString("request_id")).put("status",200).put("body",JSONObject()).toString())}
            }))}
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1"))
            assertNotNull(NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject()))
            assertEquals(1,NodeControlSocket.openLinks())
            time+=NodeControlSocket.IDLE_CLOSE_NS-1;NodeControlSocket.sweepIdle()
            assertEquals("still in use",1,NodeControlSocket.openLinks())
            // The active node's wake channel is kept however long it is quiet.
            NodeControlSocket.listen(base,"wake"){}
            time+=NodeControlSocket.IDLE_CLOSE_NS;NodeControlSocket.sweepIdle()
            assertEquals(1,NodeControlSocket.openLinks())
            // A standby node probed now and then does not keep one between probes.
            NodeControlSocket.unlisten("wake");NodeControlSocket.sweepIdle()
            assertEquals(0,NodeControlSocket.openLinks())
            // An idle close is not a failure: the next request reconnects at once.
            assertNotNull(NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject()))
            assertEquals(2,server.requestCount)
        }
    }

    @Test fun aSleepingNodeUsesHttpsAndClosesItsIdleSocketButKeepsAWakeChannel() {
        var time=100_000_000_000L;NodeControlSocket.clock={time}
        MockWebServer().use{server->
            repeat(3){server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener(){
                override fun onMessage(ws:WebSocket,text:String){val r=JSONObject(text);ws.send(JSONObject().put("version",1).put("request_id",r.getString("request_id")).put("status",200).put("body",JSONObject()).toString())}
            }))}
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1"))
            assertNotNull(NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject()))
            assertEquals(1,NodeControlSocket.openLinks())
            time+=1_000_000_000L
            // Going to sleep closes the idle socket at once, not after the idle sweep.
            NodeControlSocket.sleep(base+"/v1",true)
            assertTrue(NodeControlSocket.asleep(base))
            assertEquals(0,NodeControlSocket.openLinks())
            // Beats and syncs while asleep fall back to HTTPS without opening a socket.
            assertNull(NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject()))
            assertEquals(0,NodeControlSocket.openLinks());assertEquals(1,server.requestCount)
            // A wake channel stays in use while asleep.
            NodeControlSocket.listen(base,"wake"){}
            assertNotNull(NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject()))
            time+=1_000_000_000L;NodeControlSocket.sleep(base,true)
            assertEquals(1,NodeControlSocket.openLinks())
            NodeControlSocket.unlisten("wake")
            // Waking (a call) uses the socket again at once.
            NodeControlSocket.sleep(base,false);assertFalse(NodeControlSocket.asleep(base))
            assertNotNull(NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject()))
            assertEquals(2,server.requestCount)
        }
    }

    @Test fun connectionAdmissionLimitAllowsHttpLeaseFallback() {
        MockWebServer().use{server->
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After","30").setBody("""{"error":{"code":"CONTROL_CONNECTION_LIMIT"}}"""))
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1"))
            assertNull(NodeControlSocket.request(base,"token","GET","/rtc/control/calls",null))
            assertFalse(NodeControlSocket.limited(base,"/rtc/control/calls",null))
            assertNull(NodeControlSocket.request(base,"next-token","GET","/rtc/control/calls",null))
            assertEquals(1,server.requestCount)
        }
    }


    private fun echoing(opened:CountDownLatch,remote:java.util.concurrent.atomic.AtomicReference<WebSocket>)=MockResponse().withWebSocketUpgrade(object:WebSocketListener(){
        override fun onOpen(ws:WebSocket,response:Response){remote.set(ws);opened.countDown()}
        override fun onMessage(ws:WebSocket,text:String){val r=JSONObject(text);ws.send(JSONObject().put("version",1).put("request_id",r.getString("request_id")).put("status",200).put("body",JSONObject()).toString())}
    })
    @Test fun legNoticesReachTheirHandlersOnlyOnASocketThatAskedAndNeverCloseIt() {
        MockWebServer().use{server->
            val opened=CountDownLatch(1);val remote=java.util.concurrent.atomic.AtomicReference<WebSocket>()
            server.enqueue(echoing(opened,remote))
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1","rtc_leg_events_v1"))
            val got=LinkedBlockingQueue<JSONObject>();val elsewhere=AtomicInteger()
            NodeControlSocket.onRtcEvent(base,"mine"){got.add(it)}
            NodeControlSocket.onRtcEvent("https://other.example","theirs"){elsewhere.incrementAndGet()}
            assertNotNull(NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject()))
            assertEquals("/v1/rtc/control/ws?events=leg_v1",server.takeRequest().path)
            assertTrue(opened.await(2,TimeUnit.SECONDS));assertTrue(NodeControlSocket.rtcEventsLive(base))
            remote.get().send("""{"version":1,"event":"leg","call_id":"c","leg_id":"l","revision":4}""")
            remote.get().send("""{"version":1,"event":"media","call_id":"c"}""")
            assertEquals("l",got.poll(2,TimeUnit.SECONDS)!!.getString("leg_id"))
            assertEquals("media",got.poll(2,TimeUnit.SECONDS)!!.getString("event"))
            assertEquals(0,elsewhere.get())
            // The socket stays open and keeps serving requests.
            assertNotNull(NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject()))
            assertTrue(NodeControlSocket.rtcEventsLive(base));assertEquals(1,server.requestCount)
            NodeControlSocket.offRtcEvent("mine")
            remote.get().send("""{"version":1,"event":"leg","call_id":"c","leg_id":"l","revision":5}""")
            assertNull(got.poll(300,TimeUnit.MILLISECONDS))
        }
    }
    @Test fun aNodeWithoutNoticesIsNeverAskedForThem() {
        MockWebServer().use{server->
            val opened=CountDownLatch(1);val remote=java.util.concurrent.atomic.AtomicReference<WebSocket>()
            server.enqueue(echoing(opened,remote))
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1"))
            assertNotNull(NodeControlSocket.request(base,"token","POST","/rtc/control/capability",JSONObject()))
            assertEquals("/v1/rtc/control/ws",server.takeRequest().path)
            assertFalse(NodeControlSocket.rtcEventsLive(base))
        }
    }
    @Test fun longPolledReadsStayOnHttpsBecauseTheSocketCapsRequestsAtSixSeconds() {
        MockWebServer().use{server->
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1","rtc_leg_wait_v1"))
            assertNull(NodeControlSocket.request(base,"token","GET","/rtc/legs/l?after=3&wait_ms=4000",null))
            assertNull(NodeControlSocket.request(base,"token","GET","/calls/c/media?wait_ms=4000",null))
            assertEquals(0,server.requestCount)
        }
    }
    @Test fun aNetworkChangeFailsWhatWaitsOnTheOldSocketAndForgetsItsBackoff() {
        MockWebServer().use{server->
            val received=CountDownLatch(1);val sockets=AtomicInteger()
            // The first socket takes a request and never answers, like one bound to a Wi-Fi that went silent.
            server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener(){
                override fun onOpen(ws:WebSocket,response:Response){sockets.incrementAndGet()}
                override fun onMessage(ws:WebSocket,text:String){received.countDown()}
            }))
            server.enqueue(MockResponse().withWebSocketUpgrade(object:WebSocketListener(){
                override fun onOpen(ws:WebSocket,response:Response){sockets.incrementAndGet()}
                override fun onMessage(ws:WebSocket,text:String){ws.send(JSONObject().put("version",1).put("request_id",JSONObject(text).getString("request_id")).put("status",200).put("body",JSONObject().put("state","new")).toString())}
            }))
            val base=server.url("/").toString().trimEnd('/');NodeControlSocket.observed(base,setOf("rtc_control_ws_v1"))
            val stuck=CompletableFuture.supplyAsync{val began=System.nanoTime();NodeControlSocket.request(base,"token","GET","/rtc/legs/leg-1",null) to System.nanoTime()-began}
            assertTrue(received.await(2,TimeUnit.SECONDS))
            NodeControlSocket.networkChanged()
            val (answer,took)=stuck.get(3,TimeUnit.SECONDS)
            assertNull("falls back to HTTPS",answer);assertTrue("without waiting out its 6 s",took<3_000_000_000L)
            // A failure leaves a backoff; the next change of network drops it.
            NodeControlSocket.networkChanged()
            assertEquals("new",NodeControlSocket.request(base,"token","GET","/rtc/legs/leg-1",null)!!.getString("state"))
            assertEquals(2,sockets.get())
        }
    }
}
