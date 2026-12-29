/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.tokenization

import okio.ByteString
import org.microg.gms.tapandpay.backend.proto.InstrumentActionToken
import org.microg.gms.tapandpay.backend.proto.ListUntokenizedCardsResponse
import org.microg.gms.tapandpay.backend.proto.UntokenizedCard
import java.io.IOException

/** Selection identity is independent of row position and display label. */
sealed class WalletCardSelection {
    object None : WalletCardSelection()
    object AddNew : WalletCardSelection()
    data class Saved(val instrumentId: String) : WalletCardSelection()
}

enum class WalletSelectorStep { SELECT_CARD, VERIFY_CARD, ADD_CARD, VERIFIED_CARD }

/** The full card, its unknown fields and opaque tokens stay in memory for the next flow step. */
sealed class WalletCardHandoff {
    abstract val initializationToken: ByteString

    class VerifyCard(val card: UntokenizedCard) : WalletCardHandoff() {
        override val initializationToken: ByteString = card.edit_token ?: ByteString.EMPTY
    }

    class AddCard(override val initializationToken: ByteString) : WalletCardHandoff()
}

/** Structural information only; no server IDs, input values or token contents are exposed to UI/logs. */
data class InstrumentInitializationSummary(val formKind: Int?, val instruction: Int?, val hasForm: Boolean)

object WalletCardSelector {
    // gohc and SelectUntokenizedCardChimeraActivity test iydo.a(status) == 3.
    // iydo.a maps wire 0..3 to 2..5: the disabled wire value is therefore 1, NOT 3.
    fun isSelectable(card: UntokenizedCard): Boolean =
        !card.instrument_id.isNullOrBlank() && card.eligibility?.status != 1

    fun canAdd(response: ListUntokenizedCardsResponse): Boolean =
        response.add_card_token?.size?.let { it > 0 } == true

    fun restoreSelection(response: ListUntokenizedCardsResponse, previous: WalletCardSelection): WalletCardSelection {
        if (previous is WalletCardSelection.Saved && response.cards.any {
                it.instrument_id == previous.instrumentId && isSelectable(it)
            }) return previous
        if (previous == WalletCardSelection.AddNew && canAdd(response)) return previous
        return response.cards.firstOrNull(::isSelectable)?.instrument_id?.let(WalletCardSelection::Saved)
            ?: if (canAdd(response)) WalletCardSelection.AddNew else WalletCardSelection.None
    }

    fun handoff(response: ListUntokenizedCardsResponse, selection: WalletCardSelection): WalletCardHandoff? = when (selection) {
        is WalletCardSelection.Saved -> response.cards.firstOrNull {
            it.instrument_id == selection.instrumentId && isSelectable(it)
        }?.let(WalletCardHandoff::VerifyCard)
        WalletCardSelection.AddNew -> response.add_card_token?.takeIf { it.size > 0 }?.let(WalletCardHandoff::AddCard)
        WalletCardSelection.None -> null
    }

    fun inspectInitialization(token: ByteString): InstrumentInitializationSummary {
        if (token.size == 0) throw IOException("Missing Payments initialization token")
        val action = try {
            InstrumentActionToken.ADAPTER.decode(token)
        } catch (e: IllegalArgumentException) {
            throw IOException("Malformed Payments initialization token", e)
        }
        val result = action.result ?: throw IOException("Payments initialization token is missing its action result")
        if (result.response_context == null) throw IOException("Payments initialization token is missing its response context")
        val form = result.form
        val kind = when {
            form?.form1 != null -> 1
            form?.form2 != null -> 2
            form?.form3 != null -> 3
            form?.form21 != null -> 21
            form?.form31 != null -> 31
            else -> null
        }
        return InstrumentInitializationSummary(kind, result.instruction, form != null)
    }
}
