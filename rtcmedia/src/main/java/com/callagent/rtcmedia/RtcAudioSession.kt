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
 * A host whose network moved negotiates a new ICE generation on the same leg
 * (see [IceRecovery]): the call, its keys and its audio stay as they are.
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
    private val nodeServers = RelayRepository.servers(admission.getJSONArray("ice_servers"))
    private val nodeRelayPolicy=RelayRepository.nodePolicy(context,currentRelayNodeId)
    private val relaySelection:RelaySelection=RelaySources.selectForCall(if(nodeRelayPolicy.first)nodeServers else emptyList(),additionalRelaySources,RelayRepository.cachedRank(context,nodeServers),nodeRelayPolicy.second).let{TurnCredentials.resolve(it,onEvent=::event)}
    private val relayDiagnostics=RelayGatheringDiagnostics(nodeServers,nodeRelayPolicy.first,additionalRelaySources,relaySelection)
    private fun native(selection:RelaySelection):List<PeerConnection.IceServer> = selection.servers.map { item ->
        PeerConnection.IceServer.builder(item.urls).apply {
            item.username?.let(::setUsername)
            item.credential?.let(::setPassword)
        }.createIceServer()
    }
    private val servers:List<PeerConnection.IceServer> = native(relaySelection)
    /** When [servers]' credentials were issued: a node's last one hour. */
    internal var credentialsAt=System.nanoTime()
    private val worker=Executors.newSingleThreadScheduledExecutor { task -> Thread(task,"RTC-Signal-${callId.take(8)}") }
    private val lifecycle=PeerLifecycle<MediaPeer>()
    private val failed=AtomicBoolean()
    private val negotiationLatch=CountDownLatch(1)
    private val connectionLatch=CountDownLatch(1)
    private val peer:MediaPeer? get()=lifecycle.get()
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
    private var lastStats=0L
    private var lastPoll=0L
    /** Highest revision READ from the leg; ACKs of our own commands never raise it. */
    private val readRevision=java.util.concurrent.atomic.AtomicLong()
    /** Connected with nothing left to send: the timer's 2 s reads are enough and long-polls pause. */
    @Volatile private var steady=false
    private val wake=LegWake(signalBase,api,legId,readRevision::get,{ if(gateway) null else cellularActive },
        { lifecycle.isClosed || failed.get() },{ steady }) { result -> runCatching { worker.execute { poll(result,force=true) } }; Unit }
    /** Replaced by tests: the real endpoint needs a phone. */
    internal var createPeer:()->MediaPeer={
        NativePeer(context,callId,servers,pcm,::event,onDigit,::nativeFailed,
            forceRelay,relaySelection::sourcesForUrl,relaySelection.hasAdditionalSources,::kick)
    }
    private var generation=1
    private var generationAt=0L
    /** The leg's phase at the last read. */
    private var phase=""
    private val recovery=IceRecovery()
    /** A new ICE generation this host is negotiating, until its offer is committed. */
    private class Restart(var revision:Long) { var operationId:String=UUID.randomUUID().toString(); var offer:String?=null }
    private var restart:Restart?=null
    /** This gateway's answer until the node is known to have it. The offer is applied
     * only once, so what is repeated is this command and never the answering. */
    private var unconfirmedAnswer:JSONObject?=null
    /** Signaling runs: before [start] an incoming call only prepares, and nothing may be sent. */
    private var signaling=false
    private val kicked=AtomicBoolean()
    private val media=MediaIntent(lifecycle::tryInstall,{ if(lifecycle.isClosed) null else lifecycle.get() },MediaPeer::mute,MediaPeer::enableAudio)
    @Volatile private var everConnected=false
    /** The call was up at least once: outages are then waited out, see [IceRecovery.TOLERANCE_NS]. */
    val wasConnected:Boolean get()=everConnected

    companion object {
        fun isAvailable(context:Context)=NativePeer.isAvailable(context)
        /** Chooses WebRTC for the call. The node returns the same leg to the same host however often it asks. */
        fun select(api:MediaApi,callId:String):JSONObject {
            for(attempt in 1..3)try{return api.request("POST","/calls/$callId/media",JSONObject().put("media_transport","webrtc"))}
            catch(failure:MediaApiException){if(failure.status<500 || attempt==3)throw failure;Thread.sleep(200L*attempt)}
            error("unreachable")
        }
        /**
         * What the session may count as read once its offer is committed. The
         * offer needs the exact revision, so an ACK one past it means nothing
         * else committed since the state it started from (a fresh leg from the
         * admission, or a read): there is nothing to read up to the ACK, and the
         * first wait can ask for what comes after it instead of re-reading.
         */
        internal fun readAfterOffer(offeredAt:Long,ack:Long,admitted:Boolean,read:Long):Long =
            if(ack==offeredAt+1 && (admitted || read>=offeredAt))maxOf(read,ack) else read
        /** Commands that name the leg's current revision; trickle and close tolerate racing frames. */
        private val EXACT_REVISION=setOf("offer","answer","restart")
        private val PATH_FAILURES=setOf("ice_failed","dtls_connection_failed")
        private const val KICK_MS=20L
        /** How long a lost offer or answer is repeated; a leg's negotiation lasts 30 s in all. */
        private const val SDP_DELIVERY_NS=10_000_000_000L
        /** Relays on a slow link still answer within this; then a restart's trickle ends. */
        private const val RESTART_GATHER_NS=6_000_000_000L
        /** A node's relay credentials last an hour. */
        private const val CREDENTIALS_REUSE_NS=45*60_000_000_000L
        /** The gateway's bridge waits 5 s for the node to take the cellular state. */
        private const val ACTIVE_REPORT_NS=4_000_000_000L
        /** The leg's signaling revision from the admission, or 0 when an older node leaves it out. */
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
                val native=createPeer()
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
                    send("offer",RestartSupport.mark(offer))
                    readRevision.set(readAfterOffer(offeredAt,revision,admitted,readRevision.get()))
                }
                if(!lifecycle.isClosed){
                    signaling=true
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
        // The path as it is now, and before any request: those fail while the network
        // is gone, and neither they nor the pause below may hold up the path's clock.
        val up=peer?.isConnected==true
        if(!up)isConnected=false
        recovery.observe(up,everConnected || up,now)
        steady=up && isConnected && outgoingIce.isEmpty() && peer?.hasQueuedCandidates!=true && localEndQueued &&
            restart==null && unconfirmedAnswer==null && descriptionApplied && (gateway || recovery.due(now)==null)
        if(supplied==null && !force && steady && now-lastPoll<2_000_000_000L)return
        if(everConnected && recovery.giveUp(now)){fail("ice_recovery_timeout");return}
        try {
            val result=when{
                supplied!=null -> absorb(supplied)
                force || wake.readDue(now,lastSuccessfulRead) -> {lastPoll=now;refresh()}
                else -> null
            }
            if(result!=null && !applyRead(result))return
            if(!gateway)advanceRestart(now) else unconfirmedAnswer?.let(::deliverAnswer)
            if(lifecycle.isClosed)return
            // Apply remote SDP before a burst of local ICE POSTs can delay it.
            flushCandidates()
            val connected=peer?.isConnected==true
            isConnected=connected
            if(connected){
                everConnected=true;connectionLatch.countDown()
                // A restart that kept the old path working ends its trickle on time, not on a new connection.
                if(generation>1 && descriptionApplied && !localEndQueued && now-generationAt>RESTART_GATHER_NS)peer?.sealCandidates()
                if(!gateway && cellularActive && !readyReported){readyReported=true;event("media_and_cellular_ready");onReady()}
            }else if(!everConnected && now-startedAt>28_000_000_000L){fail("media_negotiation_timeout");return}
            if(now-lastStats>5_000_000_000L){lastStats=now;peer?.stats()}
        }catch(failure:MediaApiException){
            // The host opened a new generation while this end still sent for the old one.
            // A live call also outlasts an answer that keeps losing the race for the revision.
            val answering=everConnected && unconfirmedAnswer!=null
            if(failure.status==409 && gateway && recovery.supported && (generationMoved() || answering))return
            // Rate limiting says nothing about the call: once up, it waits it out like an outage.
            val refused=failure.status in listOf(400,401,403,404,409) || failure.status==429 && !everConnected
            // The other side hung up between two reads: the same news as reading a closed leg.
            if(failure.status==410)fail("server_authorization_closed")
            else if(refused){fail("signal_${failure.code}")}
            else if(System.nanoTime()-lastSuccessfulRead>signalTolerance())fail("signal_unavailable")
        }catch(_:Throwable){fail("media_signal_or_native_failure")}
    }
    /** A connected call outlives a signaling outage as long as a lost network; one being set up fails sooner. */
    private fun signalTolerance():Long=if(everConnected)IceRecovery.TOLERANCE_NS else 10_000_000_000L
    /** Runs the session's next step now rather than at the next 250 ms tick. Candidates
     * arrive in bursts, so a short pause still sends them together. */
    internal fun kick() {
        if(!kicked.compareAndSet(false,true))return
        runCatching { worker.schedule({ kicked.set(false);if(signaling)poll(null,force=false) },KICK_MS,TimeUnit.MILLISECONDS) }.onFailure { kicked.set(false) }
    }
    /** This phone's default network changed. The host renegotiates the path over
     * the new one at once; a gateway cannot (the node takes restarts from the
     * host only) and re-reads the leg, where the host's restart will show. */
    fun networkChanged() {
        runCatching { worker.execute { if(signaling && !lifecycle.isClosed){event("network_changed");recovery.networkChanged();poll(null,force=true)} } }
        // The read held open on the old network may hang; the timer reads until one succeeds again.
        wake.distrust()
    }
    internal fun nativeFailed(reason:String) { runCatching { worker.execute { nativeFailure(reason) } } }
    /** A native failure ends the call, unless it is the path's and both ends can renegotiate that. */
    private fun nativeFailure(reason:String) {
        if(reason in PATH_FAILURES && recovery.supported && peer?.everConnected==true){event("path_failed reason=$reason");recovery.pathFailed(System.nanoTime());poll(null,force=true)}
        else fail(reason)
    }
    private fun generationMoved():Boolean {
        val before=generation
        // The new generation's answer may fail to go out here; the next poll sends it.
        try{applyRead(refresh())}catch(_:MediaApiException){}catch(_:Throwable){return false}
        return generation>before
    }
    /** Everything queued or applied for the previous generation is void. */
    private fun beginGeneration(next:Int) {
        generation=next;generationAt=System.nanoTime()
        descriptionApplied=false;remoteEndSeen=false;localEndQueued=false;unconfirmedAnswer=null
        consumedSequences.clear();outgoingIce.clear()
        peer?.beginGeneration()
    }
    /**
     * Moves the host's restart along: the node first opens the next generation,
     * then takes its offer. Either POST may be lost with the old network, so
     * each is repeated unchanged (the node answers a repeat with the first ACK)
     * until it is known to have happened; an outage is thrown to [poll], which
     * bounds it.
     */
    private fun advanceRestart(now:Long) {
        val native=peer?:return
        val step=restart?:run {
            if(!descriptionApplied && phase!="negotiated")return
            val reason=recovery.due(now)?:return
            recovery.started(now)
            event("ice_restart reason=$reason generation=${generation+1}")
            Restart(revision).also{restart=it}
        }
        for(attempt in 0..8){
            try {
                if(step.offer==null){
                    val ack=post(command("restart",step.revision,step.operationId))
                    openedGeneration(native,step,ack.getInt("generation"))
                }
                post(command("offer",step.revision,step.operationId,sdp=RestartSupport.mark(checkNotNull(step.offer))))
                restart=null;event("restart_offer_committed generation=$generation")
                return
            }catch(failure:MediaApiException){
                if(failure.status!=409 || attempt==8)throw failure
                // Another command, or a lost ACK of this one, moved the revision.
                val snapshot=refresh().getJSONObject("state").getJSONObject("snapshot")
                phase=snapshot.getString("phase")
                if(phase=="closed"){fail("server_authorization_closed");return}
                if(step.offer==null && snapshot.getInt("generation")>generation)openedGeneration(native,step,snapshot.getInt("generation"))
                else if(step.offer!=null && phase!="waiting_offer"){restart=null;return}
                else{step.revision=revision;step.operationId=UUID.randomUUID().toString()}
            }
        }
    }
    private fun openedGeneration(native:MediaPeer,step:Restart,next:Int) {
        beginGeneration(next);phase="waiting_offer"
        step.offer=native.restartOffer(renewedServers())
        step.revision=revision;step.operationId=UUID.randomUUID().toString()
    }
    /** The node's relays with fresh credentials once the admission's near their one hour; null keeps what the peer has. */
    private fun renewedServers():List<PeerConnection.IceServer>? {
        if(System.nanoTime()-credentialsAt<CREDENTIALS_REUSE_NS)return null
        return runCatching {
            val fresh=RelayRepository.servers(api.request("GET","/rtc/ice-servers",null).getJSONArray("ice_servers"))
            val selected=RelaySources.selectForCall(if(nodeRelayPolicy.first)fresh else emptyList(),additionalRelaySources,RelayRepository.cachedRank(context,fresh),nodeRelayPolicy.second)
            credentialsAt=System.nanoTime()
            native(TurnCredentials.resolve(selected,onEvent=::event))
        }.getOrNull()
    }
    /** Applies one leg read; false once the session has failed or closed. */
    private fun applyRead(result:JSONObject):Boolean {
        val state=result.getJSONObject("state")
        val snapshot=state.getJSONObject("snapshot")
        if(snapshot.getString("phase")=="closed"){fail("server_authorization_closed");return false}
        check(snapshot.getJSONObject("binding").getString("leg_id")==legId)
        check(snapshot.getJSONObject("binding").getString("call_id")==callId)
        val current=snapshot.getInt("generation")
        // A long-poll answered before a restart can land after it.
        if(current<generation)return true
        if(current>generation){
            // Only the host opens a generation; its own shows here when the ACK was lost.
            val own=restart
            check(if(gateway)recovery.supported else own!=null && own.offer==null){"unsupported_remote_restart"}
            if(own==null){beginGeneration(current);event("ice_restart_received generation=$current")}
            else openedGeneration(checkNotNull(peer),own,current)
        }
        phase=snapshot.getString("phase")
        if(phase=="negotiated" && unconfirmedAnswer!=null)answerCommitted()
        // The durable relay intentionally expires SDP/ICE replay after 15s.
        // An already connected native peer retains the applied generation;
        // it only needs fresh authorization, not stale SDP replay. A new or
        // disconnected peer cannot reconstruct that generation from gaps.
        if (!state.getBoolean("replay_complete") && !(descriptionApplied && peer?.isConnected == true)) {
            check(recovery.supported && peer?.everConnected == true) { "remote_replay_expired_before_connection" }
            // This phone was away too long for this generation: only a new one brings the path back.
            if (!gateway && phase == "negotiated") recovery.pathFailed(System.nanoTime())
            return true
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
                    val offer=signal.getString("sdp")
                    recovery.supported=RestartSupport.marked(offer)
                    // The host's candidates move the revision the answer must name, so it is
                    // read once more, while the native answer is made rather than after it.
                    val renewed=renewWhileAnswering()
                    // A call older than its relay credentials needs new ones to allocate over a new network.
                    val answer=checkNotNull(peer).answer(RestartSupport.strip(offer),if(generation>1)renewedServers() else null)
                    // Without that read the answer goes out on the known revision, and a conflict re-reads it.
                    runCatching{absorb(renewed())}
                    // Applied: a failed delivery must not bring the same offer back on the next read.
                    consumedSequences.add(sequence)
                    deliverAnswer(command("answer",revision,UUID.randomUUID().toString(),RestartSupport.mark(answer)))
                }
                "answer" -> {
                    check(!gateway && !descriptionApplied)
                    val answer=signal.getString("sdp")
                    recovery.supported=RestartSupport.marked(answer)
                    descriptionApplied=true;checkNotNull(peer).remoteAnswer(RestartSupport.strip(answer));event("answer_applied")
                    recovery.answered(System.nanoTime())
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
    /** Sends the answer, or sends it again unchanged: the node answers a repeat with the first
     * ACK. A failure is thrown to [poll], which bounds it and comes back here. */
    private fun deliverAnswer(command:JSONObject) {
        unconfirmedAnswer=command
        deliver(command){unconfirmedAnswer=it}
    }
    private fun answerCommitted() {
        unconfirmedAnswer=null;event("answer_committed")
        // The server's winner authorization requires committed SDP,
        // not completion of ICE gathering or peer connectivity.
        negotiationLatch.countDown()
    }
    /** Starts a leg read beside the caller; the result waits for it and rethrows its failure. */
    private fun renewWhileAnswering():()->JSONObject {
        val read=java.util.concurrent.FutureTask { api.request("GET","/rtc/legs/$legId",null) }
        Thread(read,"RTC-Answer-${legId.take(8)}").apply{isDaemon=true}.start()
        return { try{read.get()}catch(failure:java.util.concurrent.ExecutionException){throw failure.cause?:failure} }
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
            check(System.nanoTime()-item.queuedAt<signalTolerance()){"candidate_delivery_timeout"}
            send(if(item.ice==null)"end_of_candidates" else "candidate",ice=item.ice,operationId=item.operationId)
            outgoingIce.remove()
        }
    }
    /** Sends the head of the ICE queue as one batch; false if the node refused the frame. */
    private fun sendBatch():Boolean{
        val items=CandidateBatch.take(outgoingIce.map{CandidateBatch.Item(it.operationId,it.ice)})
        for(item in outgoingIce.take(items.size))check(System.nanoTime()-item.queuedAt<signalTolerance()){"candidate_delivery_timeout"}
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
    private fun command(kind:String,revision:Long,operationId:String,sdp:String?=null,ice:JSONObject?=null):JSONObject =
        JSONObject().put("version",1).put("call_id",callId).put("leg_id",legId)
            .put("attempt_id",attemptId).put("operation_id",operationId)
            .put("generation",generation).put("revision",revision).put("kind",kind)
            .apply{if(sdp!=null)put("sdp",sdp);if(ice!=null)put("ice",ice)}
    /** Commits one command and returns its ACK. */
    private fun post(command:JSONObject):JSONObject {
        val ack=api.request("POST","/rtc/legs/$legId",command).getJSONObject("ack")
        // A repeated command gets its first ACK again, which may be older than the last read.
        revision=maxOf(revision,ack.getLong("revision"))
        return ack
    }
    private fun send(kind:String,sdp:String?=null,ice:JSONObject?=null,operationId:String=UUID.randomUUID().toString()){
        deliver(command(kind,if(kind in EXACT_REVISION)revision else 0,operationId,sdp,ice))
    }
    /** Commits [first]; [renamed] sees each form it takes when a conflict moves its revision. */
    private fun deliver(first:JSONObject,renamed:(JSONObject)->Unit={}){
        var command=first
        val kind=first.getString("kind")
        val exactRevision=kind in EXACT_REVISION
        val until=System.nanoTime()+SDP_DELIVERY_NS
        var conflicts=0
        while(true){
            try {
                post(command)
                if(kind=="answer")answerCommitted() else if(kind!="candidate")event("${kind}_committed")
                return
            }catch(failure:MediaApiException){
                // A description lost on a weak link is sent again as it was: the node
                // answers a repeated operation with its first ACK. Trickle and close
                // are repeated by their own callers.
                if(exactRevision && failure.status>=500 && System.nanoTime()<until && !lifecycle.isClosed){Thread.sleep(200);continue}
                if(failure.status!=409 || !exactRevision || ++conflicts>8)throw failure
                Thread.sleep(50)
                try{refresh()}catch(unread:MediaApiException){if(unread.status<500 || System.nanoTime()>=until)throw unread;continue}
                command=JSONObject(command.toString()).put("revision",revision).also(renamed)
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
            reportCellularActive(System.nanoTime()+ACTIVE_REPORT_NS)
        }
    }
    /** One lost request, or a leg that is just being renegotiated, must not end a call that was only now answered. */
    private fun reportCellularActive(until:Long){
        if(lifecycle.isClosed)return
        try {api.request("POST","/calls/$callId/media/active",JSONObject().put("leg_id",legId));cellularActive=true;event("cellular_active")}
        catch(failure:Throwable){
            val passing=failure is MediaApiException && (failure.status==409 || failure.status==429 || failure.status>=500)
            if(!passing || System.nanoTime()>=until)fail("cellular_authority_update_failed")
            else runCatching{worker.schedule({reportCellularActive(until)},300,TimeUnit.MILLISECONDS)}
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
