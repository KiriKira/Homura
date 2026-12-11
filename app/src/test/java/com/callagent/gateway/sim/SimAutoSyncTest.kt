package com.callagent.gateway.sim

import com.callagent.gateway.net.ServerMapping
import com.callagent.gateway.sim.SimRegistry.IdentityState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimAutoSyncTest {
    private fun sub(id: Int, slot: Int) = SimRegistry.SimSubscription(
        subscriptionId = id, slotIndex = slot, displayName = "SIM", carrierName = "Carrier",
        phoneNumber = null, isMapped = false, fingerprintPresent = true, voiceAvailable = true
    )

    private fun mapping(simId: String, subId: Int, slot: Int, state: IdentityState = IdentityState.FINGERPRINT_VERIFIED) =
        SimRegistry.SimMapping(
            simId = simId, subscriptionId = subId, slotIndex = slot, mappingRevision = 3,
            localRevisionBarrier = 0, identityState = state, phoneAccountHandle = null,
            smsAvailable = state != IdentityState.UNVERIFIED, voiceAvailable = false
        )

    private fun snapshot(
        mappings: List<SimRegistry.SimMapping>,
        subscriptions: List<SimRegistry.SimSubscription>,
        owner: String = "gw"
    ) = SimRegistry.SimRegistrySnapshot(3, 0, mappings, subscriptions, owner, "https://example.invalid")

    @Test
    fun boundCardsNeedNoSync() {
        assertFalse(SimAutoSync.needsSync(snapshot(listOf(mapping("a", 1, 0)), listOf(sub(1, 0)))))
    }

    @Test
    fun addedSwappedOrUnconfirmedCardsNeedSync() {
        // A second card in the tray.
        assertTrue(SimAutoSync.needsSync(snapshot(listOf(mapping("a", 1, 0)), listOf(sub(1, 0), sub(2, 1)))))
        // The tray was pulled: the old binding lost its confirmation.
        assertTrue(SimAutoSync.needsSync(snapshot(
            listOf(mapping("a", 1, 0, IdentityState.UNVERIFIED)), listOf(sub(1, 0), sub(2, 1)))))
        // Another card in the same slot.
        assertTrue(SimAutoSync.needsSync(snapshot(listOf(mapping("a", 1, 0)), listOf(sub(5, 0)))))
        // A card taken out.
        assertTrue(SimAutoSync.needsSync(snapshot(listOf(mapping("a", 1, 0), mapping("b", 2, 1)), listOf(sub(1, 0)))))
    }

    @Test
    fun nothingToSyncWithoutCardsOrPairing() {
        assertFalse(SimAutoSync.needsSync(snapshot(listOf(mapping("a", 1, 0)), emptyList())))
        assertFalse(SimAutoSync.needsSync(snapshot(emptyList(), listOf(sub(1, 0)), owner = "")))
    }

    @Test
    fun keyNamesTheCardsNotTheRevision() {
        val one = snapshot(emptyList(), listOf(sub(2, 1), sub(1, 0)))
        val later = SimRegistry.SimRegistrySnapshot(9, 4, emptyList(), listOf(sub(1, 0), sub(2, 1)), "gw", null)
        assertEquals("0:1,1:2", SimAutoSync.configurationKey(one))
        assertEquals(SimAutoSync.configurationKey(one), SimAutoSync.configurationKey(later))
    }

    @Test
    fun eachRowGetsTheOnlyCardInItsSlot() {
        val proposed = listOf(ServerMapping("s0", 0, "pending_local_confirmation", 4),
            ServerMapping("s1", 1, "pending_local_confirmation", 4))
        val chosen = SimAutoSync.autoSelections(proposed, listOf(sub(2, 1), sub(1, 0)))!!
        assertEquals(1, chosen.getValue("s0").subscriptionId)
        assertEquals(2, chosen.getValue("s1").subscriptionId)
    }

    @Test
    fun ambiguousOrMissingSlotsAreLeftToTheUser() {
        val proposed = listOf(ServerMapping("s0", 0, "pending_local_confirmation", 4),
            ServerMapping("s1", 1, "pending_local_confirmation", 4))
        assertNull(SimAutoSync.autoSelections(proposed, listOf(sub(1, 0))))
        assertNull(SimAutoSync.autoSelections(proposed.take(1), listOf(sub(1, 0), sub(3, 0))))
        assertNull(SimAutoSync.autoSelections(emptyList(), listOf(sub(1, 0))))
    }
}
