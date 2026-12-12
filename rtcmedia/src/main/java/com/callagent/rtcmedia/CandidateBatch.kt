package com.callagent.rtcmedia

import org.json.JSONArray
import org.json.JSONObject

/**
 * The version 2 trickle-ICE batch frame (rtc_signal_batch_v1): queued local
 * candidates, and the end of them, in one POST instead of one round trip
 * each. Every item keeps the operation_id it was queued with, so a retry,
 * even regrouped, re-applies nothing on the node.
 */
object CandidateBatch {
    /** Nodes take up to 32; 16 keeps a frame far below their 96 KiB limit. */
    const val MAX_ITEMS = 16
    const val CAPABILITY = "rtc_signal_batch_v1"

    /** One queued item: a candidate's ice, or null for end_of_candidates. */
    data class Item(val operationId: String, val ice: JSONObject?)

    fun supported(base: String?) = base != null && NodeControlSocket.supports(base, CAPABILITY)

    /** The items a batch may carry from the head of [queue]: end_of_candidates only last. */
    fun take(queue: Collection<Item>): List<Item> {
        val items = ArrayList<Item>()
        for (item in queue) {
            if (items.size == MAX_ITEMS) break
            items.add(item)
            if (item.ice == null) break
        }
        return items
    }

    fun frame(callId: String, legId: String, attemptId: String, generation: Int, items: List<Item>): JSONObject {
        require(items.isNotEmpty() && items.size <= MAX_ITEMS && items.dropLast(1).all { it.ice != null })
        val array = JSONArray()
        for (item in items) array.put(JSONObject().put("operation_id", item.operationId)
            .put("kind", if (item.ice == null) "end_of_candidates" else "candidate")
            .apply { item.ice?.let { put("ice", it) } })
        return JSONObject().put("version", 2).put("call_id", callId).put("leg_id", legId)
            .put("attempt_id", attemptId).put("generation", generation).put("items", array)
    }
}
