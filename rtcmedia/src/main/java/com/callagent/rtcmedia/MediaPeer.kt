package com.callagent.rtcmedia

import org.webrtc.IceCandidate
import org.webrtc.PeerConnection

/** What a media session needs of its WebRTC endpoint; [NativePeer] is the real one. */
internal interface MediaPeer : AutoCloseable {
    val isConnected: Boolean
    /** ICE and DTLS worked once: a later failure is the path's, and a new ICE generation can mend it. */
    val everConnected: Boolean
    val gatheredCandidates: Int
    val hasQueuedCandidates: Boolean
    fun takeCandidates(): LocalIceQueue.Batch<IceCandidate>
    fun offer(): String
    /** Answers [sdp]; with [servers] over those relays, for an offer that starts a new generation. */
    fun answer(sdp: String, servers: List<PeerConnection.IceServer>? = null): String
    fun remoteAnswer(sdp: String)
    fun remoteCandidate(mid: String, index: Int, candidate: String)
    /** Forgets the previous generation's local candidates; the next description names the new ones. */
    fun beginGeneration()
    /** An offer for a new ICE generation over the networks up now, with new relay credentials if given. */
    fun restartOffer(servers: List<PeerConnection.IceServer>?): String
    /** Ends this generation's trickle. A restart that never lost the path reports no new connection to do it. */
    fun sealCandidates()
    fun enableAudio(enabled: Boolean)
    fun mute(value: Boolean)
    fun sendDtmf(digits: String)
    fun stats()
}
