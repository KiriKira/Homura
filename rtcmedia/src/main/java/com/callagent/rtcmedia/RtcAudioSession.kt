package com.callagent.rtcmedia

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

fun interface MediaApi {
    /** Paths are relative to the existing authenticated /v1 API. Implementations
     * retain the same bound session and refresh/revocation rules as other calls. */
    fun request(method: String, path: String, body: JSONObject?): JSONObject
}
class MediaApiException(val status: Int, val code: String) : Exception(code)

/** One immutable, server-authorized WebRTC audio leg. All SDP stays out of logs.
 * Signaling uses authenticated HTTPS; existing SIP controls the business call.
 * No method here can dial, answer a cellular call, or switch back to RTP audio. */
class RtcAudioSession(
    private val context: Context,
    admission: JSONObject,
    private val api: MediaApi,
    private val gateway: Boolean,
    private val pcm: PcmBridge? = null,
    private val onReady: () -> Unit = {},
    private val onDigit: (Char) -> Unit = {},
    private val onFailure: (String) -> Unit,
    private val onLog: (String) -> Unit = {},
    private val forceRelay: Boolean = false,
    private val additionalRelaySources: List<RelaySource> = emptyList(),
    currentRelayNodeId:String?=null,
    /** The node's API base, to wait on its leg changes (long-poll or notices) when it offers that. */
    signalBase:String?=null
) : AutoCloseable {
    /** The node takes queued ICE in one batch (rtc_signal_batch_v1); off once it refuses one. */
    private var batchCandidates=CandidateBatch.supported(signalBase)
    private val callControl = admission.optString("call_control", "sip")
    private val binding = admission.getJSONObject("binding")
    val callId: String = binding.getString("call_id")
    val legId: String = binding.getString("leg_id")
    private val attemptId = binding.getString("attempt_id")
    private val selfId = binding.getString(if (gateway) "gateway_id" else "client_id")
    private val remoteId = binding.getString(if (gateway) "client_id" else "gateway_id")
    private val nodeServers = buildList {
        val items = admission.getJSONArray("ice_servers")
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val urls = item.getJSONArray("urls")
            add(RelayIceServer((0 until urls.length()).map(urls::getString),
                if (item.has("username")) item.getString("username") else null,
                if (item.has("credential")) item.getString("credential") else null))
        }
    }
    private val nodeRelayPolicy=RelayRepository.nodePolicy(context,currentRelayNodeId)
    private val relaySelection=RelaySources.selectForCall(if(nodeRelayPolicy.first)nodeServers else emptyList(),additionalRelaySources,RelayRepository.cachedRank(context,nodeServers),nodeRelayPolicy.second).let{TurnCredentials.resolve(it,onEvent=::event)}
    private val relayDiagnostics=RelayGatheringDiagnostics(nodeServers,nodeRelayPolicy.first,additionalRelaySources,relaySelection)
    private val servers = relaySelection.servers.map { item ->
        PeerConnection.IceServer.builder(item.urls).apply {
            item.username?.let(::setUsername)
            item.credential?.let(::setPassword)
        }.createIceServer()
    }
    private val worker=Executors.newSingleThreadScheduledExecutor { task -> Thread(task,"RTC-Signal-${callId.take(8)}") }
    private val lifecycle=PeerLifecycle<NativePeer>()
    private val failed=AtomicBoolean()
    private val negotiationLatch=CountDownLatch(1)
    private val connectionLatch=CountDownLatch(1)
    private val peer:NativePeer? get()=lifecycle.get()
    @Volatile var isConnected=false;private set
    @Volatile var cellularActive=false;private set
    val isClosed: Boolean get() = lifecycle.isClosed
    private var descriptionApplied=false
    private var readyReported=false
    /** Known before the first read when the node's admission names it: the offer then needs no read. */
    private var revision=initialRevision(admission)
    private var highestSequence=0L
    private val consumedSequences=hashSetOf<Long>()
    private data class PendingIce(val ice:JSONObject?,val operationId:String=UUID.randomUUID().toString(),val queuedAt:Long=System.nanoTime())
    private val outgoingIce=java.util.ArrayDeque<PendingIce>()
    private var localEndQueued=false
    private var remoteEndSeen=false
    private var startedAt=0L
    private var disconnectedAt=0L
    private var lastStats=0L
    private var lastPoll=0L
    /** Highest revision READ from the leg; ACKs of our own commands never raise it. */
    private val readRevision=java.util.concurrent.atomic.AtomicLong()
    /** Connected with nothing left to send: the timer's 2 s reads are enough and long-polls pause. */
    @Volatile private var steady=false
    private val wake=LegWake(signalBase,api,legId,readRevision::get,{ if(gateway) null else cellularActive },
        { lifecycle.isClosed || failed.get() },{ steady }) { result -> runCatching { worker.execute { poll(result,force=true) } }; Unit }
    private var generation=1
    private val media=MediaIntent(lifecycle::tryInstall,{ if(lifecycle.isClosed) null else lifecycle.get() },NativePeer::mute,NativePeer::enableAudio)
    private var everConnected=false

    companion object {
        fun isAvailable(context:Context)=NativePeer.isAvailable(context)
        fun select(api:MediaApi,callId:String):JSONObject = api.request("POST","/calls/$callId/media",JSONObject().put("media_transport","webrtc"))
        /** The leg's signaling revision from the admission, or 0 when an older node leaves it out. */
        /**
         * What the session may count as read once its offer is committed. The
         * offer needs the exact revision, so an ACK one past it means nothing
         * else committed since the state it started from (a fresh leg from the
         * admission, or a read): there is nothing to read up to the ACK, and the
         * first wait can ask for what comes after it instead of re-reading.
         */
        internal fun readAfterOffer(offeredAt:Long,ack:Long,admitted:Boolean,read:Long):Long =
            if(ack==offeredAt+1 && (admitted || read>=offeredAt))maxOf(read,ack) else read
        internal fun initialRevision(admission:JSONObject):Long=admission.optLong("revision",0L).takeIf{it>0}?:0L
    }
    fun start() {
        if(!lifecycle.start())return
        startedAt=System.nanoTime()
        event("selected")
        if(relaySelection.truncated)event("relay_sources_truncated")
        relaySelection.fallbackReason?.let{event("relay_sources_fallback reason=$it")}
        try { worker.execute {
            try {
                if(lifecycle.isClosed)return@execute
                val native=NativePeer(context,callId,servers,pcm,::event,onDigit,{ reason -> runCatching { worker.execute { fail(reason) } }; Unit },forceRelay,relaySelection::sourcesForUrl,relaySelection.hasAdditionalSources)
                // Publication and replay of the latest send/mute intent are one step: a setter
                // racing this install can no longer be overwritten by a stale replay.
                if(!media.install(native))return@execute
                event("native_ready elapsed_ms=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-startedAt)}")
                if(!gateway){
                    // An older node's admission has no revision: read it first.
                    val admitted=revision>=1
                    if(!admitted)refresh()
                    val offer=native.offer()
                    event("offer_created elapsed_ms=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-startedAt)}")
                    val offeredAt=revision
                    send("offer",offer)
                    readRevision.set(readAfterOffer(offeredAt,revision,admitted,readRevision.get()))
                }
                if(!lifecycle.isClosed){
                    worker.scheduleWithFixedDelay({poll(null,force=false)},0,250,TimeUnit.MILLISECONDS)
                    if(wake.mode!=LegWake.Mode.POLL)event("leg_wake mode=${wake.mode.name.lowercase()}")
                    wake.start()
                }
            }catch(_:Throwable){fail("native_or_offer_setup_failed")}
        } } catch(_:java.util.concurrent.RejectedExecutionException) {
            // close() may win after start is marked but before task submission.
            if(!lifecycle.isClosed)fail("native_or_offer_setup_failed")
        }
    }
    /**
     * Applies a leg read and moves local signaling along. The 250 ms timer
     * calls it with nothing supplied and reads only when [LegWake] says a read
     * is due; a long-polled read arrives as [supplied]; a notice forces a read.
     * Reads may land out of order: signals are applied once each by sequence,
     * and revision and cellular_active never step back.
     */
    private fun poll(supplied:JSONObject?,force:Boolean) {
        if(lifecycle.isClosed)return
        val now=System.nanoTime()
        steady=isConnected && outgoingIce.isEmpty() && peer?.hasQueuedCandidates!=true && localEndQueued
        if(supplied==null && !force && steady && now-lastPoll<2_000_000_000L)return
        try {
            val result=when{
                supplied!=null -> absorb(supplied)
                force || wake.readDue(now,lastSuccessfulRead) -> {lastPoll=now;refresh()}
                else -> null
            }
            if(result!=null && !applyRead(result))return
            // Apply remote SDP before a burst of local ICE POSTs can delay it.
            flushCandidates()
            val connected=peer?.isConnected==true
            isConnected=connected
            if(connected){
                everConnected=true;connectionLatch.countDown();disconnectedAt=0
                if(!gateway && cellularActive && !readyReported){readyReported=true;event("media_and_cellular_ready");onReady()}
            }else if(everConnected){
                if(disconnectedAt==0L)disconnectedAt=now
                if(now-disconnectedAt>10_000_000_000L){fail("ice_recovery_timeout");return}
            }else if(now-startedAt>28_000_000_000L){fail("media_negotiation_timeout");return}
            if(now-lastStats>5_000_000_000L){lastStats=now;peer?.stats()}
        }catch(failure:MediaApiException){
            if(failure.status in listOf(400,401,403,404,409,410,429)){fail("signal_${failure.code}")}
            else if(System.nanoTime()-lastSuccessfulRead>10_000_000_000L)fail("signal_unavailable")
        }catch(_:Throwable){fail("media_signal_or_native_failure")}
    }
    /** Applies one leg read; false once the session has failed or closed. */
    private fun applyRead(result:JSONObject):Boolean {
        val state=result.getJSONObject("state")
        val snapshot=state.getJSONObject("snapshot")
        if(snapshot.getString("phase")=="closed"){fail("server_authorization_closed");return false}
        check(snapshot.getJSONObject("binding").getString("leg_id")==legId)
        check(snapshot.getJSONObject("binding").getString("call_id")==callId)
        generation=snapshot.getInt("generation")
        check(generation==1){"unsupported_remote_restart"}
        // The durable relay intentionally expires SDP/ICE replay after 15s.
        // An already connected native peer retains the applied generation;
        // it only needs fresh authorization, not stale SDP replay. A new or
        // disconnected peer cannot reconstruct that generation from gaps.
        if (!state.getBoolean("replay_complete")) {
            check(descriptionApplied && peer?.isConnected == true) { "remote_replay_expired_before_connection" }
        }
        val signals=state.optJSONArray("signals") ?: org.json.JSONArray()
        for(i in 0 until signals.length()){
            val signal=signals.getJSONObject(i);val sequence=signal.getLong("sequence")
            if(sequence in consumedSequences)continue
            check(signal.getString("sender_id")==remoteId && signal.getString("recipient_id")==selfId && signal.getInt("generation")==generation)
            when(signal.getString("kind")){
                "offer" -> {
                    check(gateway && !descriptionApplied)
                    descriptionApplied=true
                    event("offer_received")
                    val answer=checkNotNull(peer).answer(signal.getString("sdp"))
                    // Gathering may run while the other endpoint renews authority.
                    refresh();send("answer",answer)
                }
                "answer" -> {
                    check(!gateway && !descriptionApplied)
                    descriptionApplied=true;checkNotNull(peer).remoteAnswer(signal.getString("sdp"));event("answer_applied")
                }
                "candidate" -> {
                    check(descriptionApplied && !remoteEndSeen)
                    val ice=signal.getJSONObject("ice")
                    checkNotNull(peer).remoteCandidate(ice.getString("sdp_mid"),ice.getInt("sdp_mline_index"),ice.getString("candidate"))
                }
                "end_of_candidates" -> { check(descriptionApplied); remoteEndSeen=true }
                "close" -> {fail("remote_closed");return false}
                else -> error("unsupported_signal")
            }
            highestSequence=sequence
            consumedSequences.add(sequence)
            check(consumedSequences.size<=132)
        }
        return true
    }
    private var lastSuccessfulRead=System.nanoTime()
    private fun refresh():JSONObject = absorb(api.request("GET","/rtc/legs/$legId",null))
    /** Takes a read's revision and cellular_active. A long-polled read can land
     * after a newer one, so neither steps back. */
    private fun absorb(result:JSONObject):JSONObject {
        val snapshot=result.getJSONObject("state").getJSONObject("snapshot")
        val read=snapshot.getLong("revision")
        readRevision.accumulateAndGet(read,::maxOf)
        if(read>revision)revision=read
        val active=result.getBoolean("cellular_active")
        if(active&&!cellularActive&&!gateway)event("cellular_active_seen")
        if(active)cellularActive=true
        lastSuccessfulRead=System.nanoTime()
        return result
    }
    private fun flushCandidates(){
        val native=peer?:return
        val batch=native.takeCandidates()
        for(candidate in batch.candidates)outgoingIce.add(PendingIce(JSONObject()
            .put("candidate",candidate.sdp).put("sdp_mid",candidate.sdpMid).put("sdp_mline_index",candidate.sdpMLineIndex)))
        if(batch.complete && !localEndQueued){localEndQueued=true;outgoingIce.add(PendingIce(null))}
        if(batchCandidates && outgoingIce.size>1 && sendBatch())return
        repeat(8){
            val item=outgoingIce.peek()?:return
            check(System.nanoTime()-item.queuedAt<10_000_000_000L){"candidate_delivery_timeout"}
            send(if(item.ice==null)"end_of_candidates" else "candidate",ice=item.ice,operationId=item.operationId)
            outgoingIce.remove()
        }
    }
    /** Sends the head of the ICE queue as one batch; false if the node refused the frame. */
    private fun sendBatch():Boolean{
        val items=CandidateBatch.take(outgoingIce.map{CandidateBatch.Item(it.operationId,it.ice)})
        for(item in outgoingIce.take(items.size))check(System.nanoTime()-item.queuedAt<10_000_000_000L){"candidate_delivery_timeout"}
        try{
            val response=api.request("POST","/rtc/legs/$legId",CandidateBatch.frame(callId,legId,attemptId,generation,items))
            revision=maxOf(revision,response.getJSONObject("ack").getLong("revision"))
        }catch(failure:MediaApiException){
            // The node advertised batches but refuses this frame: trickle one by one from now on.
            if(failure.status!=400)throw failure
            batchCandidates=false;event("candidate_batch_refused");return false
        }
        repeat(items.size){outgoingIce.remove()}
        if(items.last().ice==null)event("end_of_candidates_committed")
        return true
    }
    private fun send(kind:String,sdp:String?=null,ice:JSONObject?=null,operationId:String=UUID.randomUUID().toString()){
        val exactRevision=kind in setOf("offer","answer","restart")
        var command=JSONObject().put("version",1).put("call_id",callId).put("leg_id",legId)
            .put("attempt_id",attemptId).put("operation_id",operationId)
            .put("generation",generation).put("revision",if(exactRevision)revision else 0).put("kind",kind)
        if(sdp!=null)command.put("sdp",sdp)
        if(ice!=null)command.put("ice",ice)
        for(attempt in 0..8){
            try {
                val response=api.request("POST","/rtc/legs/$legId",command)
                revision=response.getJSONObject("ack").getLong("revision")
                // The server's winner authorization requires committed SDP,
                // not completion of ICE gathering or peer connectivity.
                if(kind=="answer")negotiationLatch.countDown()
                if(kind!="candidate")event("${kind}_committed")
                return
            }catch(failure:MediaApiException){
                if(failure.status!=409 || !exactRevision || attempt==8)throw failure
                Thread.sleep(50)
                refresh();command=JSONObject(command.toString()).put("revision",revision)
            }
        }
    }
    /** Gateway answer SDP is durably acknowledged; cellular winner CAS may now run. */
    fun awaitNegotiated(timeoutMillis:Long):Boolean = negotiationLatch.await(timeoutMillis,TimeUnit.MILLISECONDS) && !lifecycle.isClosed
    fun awaitConnected(timeoutMillis:Long):Boolean = connectionLatch.await(timeoutMillis,TimeUnit.MILLISECONDS) && peer?.isConnected==true && !lifecycle.isClosed
    fun enableAudio(enabled:Boolean)=media.enableAudio(enabled)
    fun mute(muted:Boolean)=media.mute(muted)
    fun sendDtmf(digits:String){check(!lifecycle.isClosed);checkNotNull(peer).sendDtmf(digits)}
    fun markCellularActive(){
        worker.execute {
            if(lifecycle.isClosed)return@execute
            try {api.request("POST","/calls/$callId/media/active",JSONObject().put("leg_id",legId));cellularActive=true;event("cellular_active")}
            catch(_:Throwable){fail("cellular_authority_update_failed")}
        }
    }
    private fun event(event:String){
        if(event.startsWith("stats "))Regex("relay_sources=([^ ]+)").find(event)?.groupValues?.get(1)?.let{RelayStatus.record(context,callId,it)}
        val line="media=webrtc call_control=$callControl call_id=$callId leg_id=$legId role=${if(gateway)"gateway" else "host"} event=$event"
        Log.i("GsmRtc",line);onLog(line)
        CallTimeline.stageForEvent(event)?.let{CallTimeline.mark(callId,it)}
    }
    /** Explains a failed forced-relay call that never produced a local candidate.
     * Reported on failure only: during setup, TURN candidates may still be arriving. */
    private fun relayDiagnosis(){runCatching{peer?.let{relayDiagnostics.completed(forceRelay,it.gatheredCandidates)}?.let(::event)}}
    private fun fail(reason:String){
        if(lifecycle.isClosed || !failed.compareAndSet(false,true))return
        connectionLatch.countDown()
        // Fail closed even if the app callback itself throws.
        try{event("failed reason=$reason");relayDiagnosis();onFailure(reason)}finally{close()}
    }
    fun awaitShutdown(timeoutMillis:Long):Boolean = worker.awaitTermination(timeoutMillis,TimeUnit.MILLISECONDS)
    /** Close local media after the durable call-control terminal has been queued.
     * The control record owns remote authorization teardown; sending a parallel
     * signaling close could make the peer observe media closure first. */
    fun closeAfterControlEnd() = close(notifyPeer = false)

    // A prepared-but-never-started session has no signaling peer to notify.
    override fun close() = close(notifyPeer = lifecycle.isStarted)

    private fun close(notifyPeer:Boolean){
        val retired=lifecycle.closeAndDetach(notifyPeer)?:return
        wake.close()
        connectionLatch.countDown();runCatching{retired.peer?.close()};RelayStatus.clear(callId)
        if(retired.notifyPeer)runCatching{worker.execute {runCatching{send("close")}}}
        worker.shutdown()
        event("closed")
    }
}
