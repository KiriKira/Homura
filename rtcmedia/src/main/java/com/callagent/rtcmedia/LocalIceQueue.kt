package com.callagent.rtcmedia

/** Freeze trickle at successful ICE/DTLS connection, not a transient gathering
 * COMPLETE callback. Android can discover an interface and gather again after
 * reporting COMPLETE with no candidates. END is irreversible for a generation;
 * [restart] opens the next one. */
internal class LocalIceQueue<T> {
    data class Batch<T>(val candidates: List<T>, val complete: Boolean)
    private val candidates = ArrayDeque<T>()
    private var complete = false
    /** The peer's description of this generation is in place, or being applied. */
    private var negotiated = false
    /** Fragments of the current local description; null accepts any candidate. */
    private var fragments: Set<String>? = null

    /** [fragment] is the candidate's ICE username fragment, when it names one. */
    @Synchronized fun add(candidate: T, fragment: String? = null): Boolean {
        if (complete) return false
        // Gathered for an earlier generation: its peer no longer knows the fragment.
        fragments?.let { if (fragment !in it) return false }
        candidates.addLast(candidate)
        return true
    }
    @Synchronized fun seal() { complete = true }
    /** Call before the peer's description is applied: the path may come up while it is. */
    @Synchronized fun negotiated() { negotiated = true }
    /** The path came up: this generation needs no more candidates. While its description is
     * still awaited it can only be the last generation's path, back after a short gap, and
     * says nothing about the new one, whose relays may still be answering. */
    @Synchronized fun connected() { if (negotiated) complete = true }
    /** A new generation: drops what the last one left and takes nothing until [expect]. */
    @Synchronized fun restart() { candidates.clear(); complete = false; negotiated = false; fragments = emptySet() }
    /** Call before the description is applied: gathering starts with it. */
    @Synchronized fun expect(local: Set<String>) { if (fragments != null && local.isNotEmpty()) fragments = local }
    @Synchronized fun hasCandidates(): Boolean = candidates.isNotEmpty()
    @Synchronized fun drain(): Batch<T> {
        val batch = Batch(candidates.toList(), complete)
        candidates.clear()
        return batch
    }
}

/** The ICE username fragments of a description, and of one candidate. */
internal object IceFragments {
    private val candidateFragment = Regex(" ufrag (\\S+)")
    fun of(sdp: String): Set<String> = sdp.lineSequence().map { it.trimEnd('\r') }
        .filter { it.startsWith("a=ice-ufrag:") }.map { it.substringAfter(':') }.toSet()
    fun ofCandidate(sdp: String): String? = candidateFragment.find(sdp)?.groupValues?.get(1)
}
