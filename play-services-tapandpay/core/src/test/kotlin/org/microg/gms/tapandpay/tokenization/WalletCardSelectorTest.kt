/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.tokenization

import java.io.IOException
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test
import org.microg.gms.tapandpay.backend.proto.CardEligibility
import org.microg.gms.tapandpay.backend.proto.ListUntokenizedCardsResponse
import org.microg.gms.tapandpay.backend.proto.UntokenizedCard

class WalletCardSelectorTest {
    private fun hex(value: String) = ByteString.of(*value.split(" ").map { it.toInt(16).toByte() }.toByteArray())
    private fun card(id: String, status: Int? = null, editToken: String = "edit-$id") = UntokenizedCard(
        instrument_id = id,
        label = "Same displayed label",
        edit_token = editToken.encodeUtf8(),
        eligibility = status?.let { CardEligibility(status = it) }
    )

    @Test fun eligibilityUsesRawWireValueRatherThanTranslatedEnumOrdinal() {
        // Stock iydo.a adds 2, and gohc compares against 3. Only raw wire 1 is disabled.
        assertFalse(WalletCardSelector.isSelectable(card("a", 1)))
        listOf(null, 0, 2, 3, 99).forEach { assertTrue(WalletCardSelector.isSelectable(card("a", it))) }
        assertFalse(WalletCardSelector.isSelectable(card("")))
    }

    @Test fun reloadPreservesIdentityAcrossReorderingAndUsesFreshOpaqueData() {
        val selected = WalletCardSelection.Saved("second")
        val response = ListUntokenizedCardsResponse(cards = listOf(card("second", editToken = "fresh"), card("first")))
        val restored = WalletCardSelector.restoreSelection(response, selected)
        assertEquals(selected, restored)
        val handoff = WalletCardSelector.handoff(response, restored) as WalletCardHandoff.VerifyCard
        assertEquals("second", handoff.card.instrument_id)
        assertEquals("fresh", handoff.initializationToken.utf8())
    }

    @Test fun invalidatedSelectionFallsBackToAnEligibleCardThenAddNewThenNone() {
        val selected = WalletCardSelection.Saved("a")
        assertEquals(WalletCardSelection.Saved("b"), WalletCardSelector.restoreSelection(
            ListUntokenizedCardsResponse(cards = listOf(card("a", 1), card("b"))), selected))
        assertEquals(WalletCardSelection.AddNew, WalletCardSelector.restoreSelection(
            ListUntokenizedCardsResponse(cards = listOf(card("a", 1)), add_card_token = "add".encodeUtf8()), selected))
        assertEquals(WalletCardSelection.None, WalletCardSelector.restoreSelection(
            ListUntokenizedCardsResponse(cards = listOf(card("a", 1))), selected))
    }

    @Test fun explicitAddNewChoiceSurvivesRefreshEvenWhenSavedCardsExist() {
        val response = ListUntokenizedCardsResponse(cards = listOf(card("a")), add_card_token = "add".encodeUtf8())
        assertEquals(WalletCardSelection.AddNew, WalletCardSelector.restoreSelection(response, WalletCardSelection.AddNew))
        val handoff = WalletCardSelector.handoff(response, WalletCardSelection.AddNew) as WalletCardHandoff.AddCard
        assertEquals("add", handoff.initializationToken.utf8())
    }

    @Test fun missingOrEmptyAddTokenCannotProduceAnAddCardHandoff() {
        listOf(null, ByteString.EMPTY).forEach { token ->
            val response = ListUntokenizedCardsResponse(cards = listOf(card("a")), add_card_token = token)
            assertFalse(WalletCardSelector.canAdd(response))
            assertNull(WalletCardSelector.handoff(response, WalletCardSelection.AddNew))
            assertEquals(WalletCardSelection.Saved("a"), WalletCardSelector.restoreSelection(response, WalletCardSelection.AddNew))
        }
    }

    @Test fun savedCardHandoffRetainsUnknownFieldsAndDoesNotUseTheAddToken() {
        // Unknown varint field 99, retained for future steps.
        val fullCard = card("a").copy(unknownFields = hex("98 06 01"))
        val response = ListUntokenizedCardsResponse(cards = listOf(fullCard), add_card_token = "add".encodeUtf8())
        val handoff = WalletCardSelector.handoff(response, WalletCardSelection.Saved("a")) as WalletCardHandoff.VerifyCard
        assertSame(fullCard, handoff.card)
        assertEquals(hex("98 06 01"), handoff.card.unknownFields)
        assertEquals("edit-a", handoff.initializationToken.utf8())
        assertNull(WalletCardSelector.handoff(response, WalletCardSelection.Saved("removed")))
        assertNull(WalletCardSelector.handoff(response, WalletCardSelection.None))
    }

    @Test fun disabledSavedCardCannotBeHandedOffEvenWithAStaleSelection() {
        assertNull(WalletCardSelector.handoff(ListUntokenizedCardsResponse(cards = listOf(card("a", 1))),
            WalletCardSelection.Saved("a")))
    }

    @Test fun initializationUsesStockActionResultContextAndFormTags() {
        // ifon.result2 -> ifod.form4 -> ifof.content2; response-context6; instruction10.
        val summary = WalletCardSelector.inspectInitialization(hex("12 08 22 02 12 00 32 00 50 01"))
        assertEquals(2, summary.formKind)
        assertEquals(1, summary.instruction)
        assertTrue(summary.hasForm)
    }

    @Test fun futureFormTypeIsNotMistakenForASupportedForm() {
        // Unknown form content field40, plus a present response context.
        val summary = WalletCardSelector.inspectInitialization(hex("12 07 22 03 c2 02 00 32 00"))
        assertNull(summary.formKind)
        assertTrue(summary.hasForm)
    }

    @Test fun missingInitializationContextAndTruncatedTokensAreRejected() {
        assertThrows(IOException::class.java) { WalletCardSelector.inspectInitialization(ByteString.EMPTY) }
        assertThrows(IOException::class.java) { WalletCardSelector.inspectInitialization(hex("12 00")) }
        assertThrows(IOException::class.java) { WalletCardSelector.inspectInitialization(hex("12 08 22")) }
    }
}
