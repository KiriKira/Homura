package com.callagent.gateway.sim

import com.callagent.gateway.net.ServerMapping

/**
 * When Homura syncs and confirms its SIM list without being asked.
 *
 * The proposal sent to the server is built from the cards in this phone, one
 * row per populated slot, so the server's answer can only be matched back to
 * the card in the same slot. Asking the user to pick that one card from a
 * list of one added a step without adding a check. The confirmation still
 * happens on the gateway itself, with its app in the foreground: a card that
 * was just inserted or swapped is synced when the user opens Homura, never by
 * the background service alone.
 */
object SimAutoSync {
    /**
     * True when the cards present are not exactly the ones bound and usable:
     * a card was added, removed, swapped or moved, or a binding lost its
     * local confirmation.
     */
    fun needsSync(snapshot: SimRegistry.SimRegistrySnapshot): Boolean {
        if (snapshot.ownerGatewayId.isEmpty() || snapshot.subscriptions.isEmpty()) return false
        val bound = snapshot.mappings
            .filter { it.identityState != SimRegistry.IdentityState.UNVERIFIED }
            .mapTo(HashSet()) { it.subscriptionId to it.slotIndex }
        val present = snapshot.subscriptions.mapTo(HashSet()) { it.subscriptionId to it.slotIndex }
        return bound != present
    }

    /**
     * Names the set of cards present, so each change is synced automatically
     * once. It leaves out the mapping revision on purpose: a sync that fails
     * after the server bumped the revision must not start another by itself.
     */
    fun configurationKey(snapshot: SimRegistry.SimRegistrySnapshot): String =
        snapshot.subscriptions.sortedBy { it.slotIndex }
            .joinToString(",") { "${it.slotIndex}:${it.subscriptionId}" }

    /**
     * The local card for each proposed SIM, when every row has exactly one
     * candidate in its slot and no card is used twice; null otherwise, and
     * the user then picks by hand.
     */
    fun autoSelections(
        proposed: List<ServerMapping>,
        subscriptions: List<SimRegistry.SimSubscription>
    ): Map<String, SimRegistry.SimSubscription>? {
        if (proposed.isEmpty()) return null
        val chosen = LinkedHashMap<String, SimRegistry.SimSubscription>()
        for (mapping in proposed) {
            val candidates = subscriptions.filter { it.slotIndex == mapping.slotIndex }
            if (candidates.size != 1 || mapping.simId in chosen) return null
            chosen[mapping.simId] = candidates.single()
        }
        if (chosen.values.map { it.subscriptionId }.distinct().size != chosen.size) return null
        return chosen
    }
}
