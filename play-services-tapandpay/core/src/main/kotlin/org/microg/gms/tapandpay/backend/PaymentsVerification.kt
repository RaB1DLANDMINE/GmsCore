/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.backend

import java.io.IOException
import java.util.Locale
import okio.ByteString.Companion.toByteString
import org.microg.gms.tapandpay.backend.proto.*

/** UI-facing requirements only. Opaque tokens never go into view hierarchy state. */
data class CardVerificationForm(
    val label: String,
    val showCvc: Boolean,
    val cvcLength: Int,
    val showExpiry: Boolean,
    val showName: Boolean,
    val defaultMonth: Int?,
    val defaultYear: Int?,
    val defaultName: String?,
    val unsupported: String?,
    val billingAddress: BillingAddressSpec? = null,
    val legalMessage: LegalMessageSpec? = null
) {
    override fun toString() = "CardVerificationForm(cvc=$showCvc, expiry=$showExpiry, name=$showName, legal=${legalMessage != null}, supported=${unsupported == null})"
}

/** Server-supplied legal text; [html] may contain links and is rendered as display-only text. */
data class LegalMessageSpec(val html: String, val detailHtml: String?)

/** Deliberately not a data class: toString must never expose the CVC or cardholder name. */
class CardVerificationInput(val cvc: String, val expiry: String, val name: String,
                            val billingAddress: BillingAddressInput? = null) {
    override fun toString() = "CardVerificationInput(redacted)"
}

enum class VerificationInputField { CVC, EXPIRY, NAME }
class VerificationInputException(val field: VerificationInputField) : IOException("Invalid ${field.name} input")

class PaymentsVerificationPage(
    val action: InstrumentActionToken,
    val card: CreditCardUpdateForm
) {
    private fun addressPage(): BillingAddressPage? = card.address_form?.let {
        BillingAddressPage(BillingAddressForm.ADAPTER.decode(it))
    }

    // gwjt.w with no region selected: the default message, as on every stock card-update page.
    private fun legalMessage(): PaymentsLegalMessage? = card.legal_message_set?.default_message

    fun requirements(): CardVerificationForm {
        val hidden = card.hidden_fields
        val cvc = 1 !in hidden
        val month = 2 !in hidden
        val year = 3 !in hidden
        val billingAddress = addressPage()?.requirements()
        val legal = legalMessage()?.message
        val legalText = legal?.text.orEmpty()
        val unsupported = when {
            month != year -> "The server requested an unsupported partial expiration date."
            cvc && (card.cvc_length ?: 0) !in 1..8 -> "The server did not supply a supported security-code length."
            billingAddress?.unsupported != null -> billingAddress.unsupported
            card.legal_message_set != null && legalMessage() == null -> "Google did not supply the legal message for this page."
            legal?.template != null -> "This page uses a templated Payments legal message, which is not implemented yet."
            else -> null
        }
        return CardVerificationForm(card.card_label.orEmpty(), cvc, card.cvc_length ?: 0, month, 4 !in hidden,
            card.defaults?.expiration_month, card.defaults?.expiration_year, card.defaults?.cardholder_name, unsupported, billingAddress,
            if (card.legal_message_set != null) LegalMessageSpec(legalText, legal?.detail?.takeIf(String::isNotBlank)) else null)
    }

    fun submission(input: CardVerificationInput, context: PaymentsContext): InstrumentSubmitRequest {
        val spec = requirements()
        if (spec.unsupported != null) throw IOException(spec.unsupported)
        val expiry = if (spec.showExpiry) PaymentsVerification.parseExpiry(input.expiry) else null
        if (spec.showCvc && (input.cvc.length != spec.cvcLength || input.cvc.any { it !in '0'..'9' })) {
            throw VerificationInputException(VerificationInputField.CVC)
        }
        if (expiry != null) {
            val (month, year) = expiry
            val minimum = (card.minimum_year ?: 0) * 12L + ((card.minimum_month ?: 1).coerceIn(1, 12) - 1)
            val maximum = (card.maximum_year ?: 0) * 12L + ((card.maximum_month ?: 12).coerceIn(1, 12) - 1)
            val value = year * 12L + month - 1
            if ((card.minimum_year ?: 0) > 0 && value < minimum || (card.maximum_year ?: 0) > 0 && value > maximum) {
                throw VerificationInputException(VerificationInputField.EXPIRY)
            }
        }
        if (spec.showName && input.name.isBlank()) throw VerificationInputException(VerificationInputField.NAME)
        val result = CreditCardUpdateResult(
            expiration_month = expiry?.first,
            expiration_year = expiry?.second,
            cvc = if (spec.showCvc) input.cvc else null,
            cardholder_name = if (spec.showName) input.name.trim() else null,
            address = addressPage()?.result(input.billingAddress)?.encode()?.toByteString(),
            // gwjg.v copies gwjt.b.i unconditionally once the legal fragment exists.
            legal_token = if (card.legal_message_set != null) legalMessage()?.token.orEmpty() else null,
            form_id = card.identity?.id?.takeIf(String::isNotEmpty),
            form_token = card.identity?.token?.takeIf { it.size > 0 }
        )
        return InstrumentSubmitRequest(
            context = context.copy(session_data = action.result?.response_context?.session_data?.takeIf { it.size > 0 }, field13 = false),
            extras = action.extras,
            result = InstrumentFormResult(card_update = result)
        )
    }
}

object PaymentsVerification {
    fun page(action: InstrumentActionToken): PaymentsVerificationPage? {
        val raw = action.result?.form?.form3 ?: return null
        if (action.result?.response_context == null) throw IOException("Payments page has no response context")
        return PaymentsVerificationPage(action, CreditCardUpdateForm.ADAPTER.decode(raw))
    }

    fun parseExpiry(value: String): Pair<Int, Int> {
        val match = Regex("^\\s*(\\d{1,2})\\s*/\\s*(\\d{2}|\\d{4})\\s*$").matchEntire(value)
            ?: throw VerificationInputException(VerificationInputField.EXPIRY)
        val month = match.groupValues[1].toInt()
        val rawYear = match.groupValues[2]
        val year = rawYear.toInt() + if (rawYear.length == 2) 2000 else 0
        if (month !in 1..12 || year !in 2000..9999) throw VerificationInputException(VerificationInputField.EXPIRY)
        return month to year
    }

    fun secureHeaders(values: List<String>): List<Pair<String, String>> {
        if (values.size % 2 != 0) throw IOException("Payments secure-data headers are malformed")
        return values.chunked(2).map { (name, value) ->
            // gwcm forwards every non-empty pair. Still don't let server metadata replace the
            // destination, authentication, cookies, framing or our own client headers.
            val lower = name.lowercase(Locale.ROOT)
            if (name.isEmpty() || name.any { it !in HEADER_NAME_CHARS } || value.any { it != '\t' && it !in ' '..'~' } ||
                lower in BLOCKED_HEADERS || lower.startsWith("proxy-") || lower.startsWith("sec-")) {
                throw IOException("Payments supplied an unsupported secure-data header")
            }
            name to value
        }
    }

    /** Header names only, for diagnostics; values may carry opaque server data. */
    fun secureHeaderNames(values: List<String>): List<String> = values.filterIndexed { index, _ -> index % 2 == 0 }

    private val HEADER_NAME_CHARS = ('a'..'z') + ('A'..'Z') + ('0'..'9') + "!#$%&'*+-.^_`|~".toList()
    private val BLOCKED_HEADERS = setOf("authorization", "cookie", "cookie2", "host", "content-length", "content-type",
        "content-encoding", "transfer-encoding", "connection", "keep-alive", "te", "trailer", "upgrade",
        "x-modality", "x-version")

    fun instruction(response: InstrumentSubmitResponse): Int = response.instruction?.takeIf { it != 0 }
        ?: when {
            response.complete == true -> 3
            response.keep_current_page == true -> 2
            else -> 0
        }

    fun canRetryCurrentPage(response: InstrumentSubmitResponse): Boolean =
        response.error == null || response.error.action == null || response.error.action == 1

    fun nextAction(previous: InstrumentActionToken, response: InstrumentSubmitResponse): InstrumentActionToken {
        val old = previous.result ?: throw IOException("Payments page has no action result")
        if (instruction(response) == 1 && response.form == null) {
            throw IOException("Payments returned a new-page instruction without a page")
        }
        return previous.copy(result = old.copy(
            form = response.form ?: old.form,
            response_context = response.response_context ?: old.response_context,
            secure_headers = response.secure_headers ?: old.secure_headers,
            error = response.error,
            instruction = instruction(response)
        ))
    }

    /** gvrj.B: raw 3 is COMPLETE_FLOW_IMMEDIATELY; stock finishes even when no new IDs are returned. */
    fun isComplete(response: InstrumentSubmitResponse): Boolean = response.error == null && instruction(response) == 3

    /** Present only for flows that create an instrument; saved-card updates may omit it. */
    fun completedInstrumentId(response: InstrumentSubmitResponse): String? {
        if (!isComplete(response)) return null
        // goxh.b consumes f1InstrumentId (long field7), not the separate generic instrumentId string.
        return response.instrument_id?.takeIf { it > 0 }?.toString()
    }
}
