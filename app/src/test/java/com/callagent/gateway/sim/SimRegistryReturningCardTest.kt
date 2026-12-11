package com.callagent.gateway.sim

import android.Manifest
import android.app.Application
import android.content.Context
import android.provider.Settings
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder

/** A card taken out and put back asks the server for the id it had; a new card does not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [SimRegistryProposalRecoveryTest.Credentials::class])
class SimRegistryReturningCardTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val idA = "9d581e56-b6c5-451c-b5de-4b2aedd9fc77"
    private val idB = "2733e069-2333-4ee7-ba57-0dae83668828"
    private val idC = "5f0c4a5e-0b7e-4b0e-9a65-3c1b0f5d2e11"
    private val prefs get() = context.getSharedPreferences("sim_registry_v1", Context.MODE_PRIVATE)

    private val cardA = card(1, 0, "8901000000000000001")
    private val cardB = card(2, 1, "8901000000000000002")
    private val cardC = card(3, 0, "8901000000000000003")

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        shadowOf(context).grantPermissions(Manifest.permission.READ_PHONE_STATE)
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
    }

    @After
    fun tearDown() { prefs.edit().clear().commit() }

    @Test
    fun cardPulledAndPutBackWithANewCardKeepsItsId() {
        present(cardA)
        SimRegistry.confirmMappings(context, listOf(SimRegistry.SimBindingConfirmation(idA, 1)), 1)
        present() // tray out
        assertEquals(SimRegistry.IdentityState.UNVERIFIED, SimRegistry.snapshot(context).mappings.single().identityState)
        present(cardA, cardB)
        val subs = SimRegistry.snapshot(context).subscriptions.associateBy { it.subscriptionId }
        assertEquals(idA, subs.getValue(1).knownSimId)
        assertNull(subs.getValue(2).knownSimId)
        val adopted = SimRegistry.confirmMappings(context, listOf(
            SimRegistry.SimBindingConfirmation(idA, 1), SimRegistry.SimBindingConfirmation(idB, 2)), 2)
        assertEquals(listOf(idA, idB), adopted.map { it.simId })
    }

    @Test
    fun swappedOutCardIsRememberedAndGetsItsIdBack() {
        present(cardA)
        SimRegistry.confirmMappings(context, listOf(SimRegistry.SimBindingConfirmation(idA, 1)), 1)
        // Card C takes slot 0: a new id, and A no longer holds the slot.
        present(cardC)
        assertNull(SimRegistry.snapshot(context).subscriptions.single().knownSimId)
        SimRegistry.confirmMappings(context, listOf(SimRegistry.SimBindingConfirmation(idC, 3)), 2)
        assertEquals(listOf(idC), SimRegistry.snapshot(context).mappings.map { it.simId })
        // A comes back in place of C.
        present(cardA)
        assertEquals(idA, SimRegistry.snapshot(context).subscriptions.single().knownSimId)
        SimRegistry.confirmMappings(context, listOf(SimRegistry.SimBindingConfirmation(idA, 1)), 3)
        assertEquals(listOf(idA), SimRegistry.snapshot(context).mappings.map { it.simId })
        // And C, now swapped out, is remembered in turn.
        present(cardC)
        assertEquals(idC, SimRegistry.snapshot(context).subscriptions.single().knownSimId)
    }

    @Test
    fun anotherCardCannotTakeARememberedId() {
        present(cardA)
        SimRegistry.confirmMappings(context, listOf(SimRegistry.SimBindingConfirmation(idA, 1)), 1)
        present(cardC)
        SimRegistry.confirmMappings(context, listOf(SimRegistry.SimBindingConfirmation(idC, 3)), 2)
        present(card(4, 0, "8901000000000000004"))
        val error = assertThrows(SimRegistry.SimMappingException::class.java) {
            SimRegistry.confirmMappings(context, listOf(SimRegistry.SimBindingConfirmation(idA, 4)), 3)
        }
        assertEquals(SimRegistry.ErrorCode.SIM_MAPPING_CHANGED, error.code)
    }

    @Test
    fun withoutAnIccidTheSameSubscriptionRecordIsTheSameCard() {
        val unreadableA = card(1, 0, "")
        present(unreadableA)
        SimRegistry.confirmMappings(context, listOf(SimRegistry.SimBindingConfirmation(idA, 1)), 1)
        present(card(3, 0, ""))
        assertNull(SimRegistry.snapshot(context).subscriptions.single().knownSimId)
        SimRegistry.confirmMappings(context, listOf(SimRegistry.SimBindingConfirmation(idC, 3)), 2)
        present(unreadableA)
        assertEquals(idA, SimRegistry.snapshot(context).subscriptions.single().knownSimId)
    }

    private fun card(subId: Int, slot: Int, iccId: String): SubscriptionInfo =
        SubscriptionInfoBuilder.newBuilder().setId(subId).setSimSlotIndex(slot).setIccId(iccId)
            .setDisplayName("SIM ${slot + 1}").setCarrierName("Test").buildSubscriptionInfo()

    private fun present(vararg cards: SubscriptionInfo) {
        shadowOf(context.getSystemService(SubscriptionManager::class.java)).setActiveSubscriptionInfoList(cards.toList())
    }
}
