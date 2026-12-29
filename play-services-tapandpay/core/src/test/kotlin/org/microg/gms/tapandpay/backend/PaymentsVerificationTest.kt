/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.backend

import java.io.IOException
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test
import org.microg.gms.tapandpay.backend.proto.*

class PaymentsVerificationTest {
    private fun hex(value: String) = value.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun form(hidden: List<Int> = listOf(2, 3, 4)) = CreditCardUpdateForm(
        cvc_length = 3, hidden_fields = hidden,
        identity = PaymentsFormIdentity(id = "i", token = "t".encodeUtf8())
    )
    private fun action(form: CreditCardUpdateForm) = InstrumentActionToken(
        extras = "e".encodeUtf8(),
        result = InstrumentActionResult(form = InstrumentForm(form3 = form.encode().toByteString()),
            response_context = PaymentsResponseContext(session_data = "s".encodeUtf8()), instruction = 1)
    )
    private fun page(form: CreditCardUpdateForm = form()) = PaymentsVerification.page(action(form))!!

    @Test fun decodesStockForm3RequirementsAndIdentityAtRecoveredTags() {
        val raw = hex("18 03 50 02 50 03 50 04 8a 01 06 0a 01 69 12 01 74")
        val page = page(CreditCardUpdateForm.ADAPTER.decode(raw))
        val spec = page.requirements()
        assertTrue(spec.showCvc)
        assertEquals(3, spec.cvcLength)
        assertFalse(spec.showExpiry)
        assertFalse(spec.showName)
        assertNull(spec.unsupported)
    }

    @Test fun submissionUsesRawIfojAndIfogCardUpdateTagsWithSessionAndIdentity() {
        val request = page().submission(CardVerificationInput("123", "ignored", "ignored"), PaymentsContext())
        assertArrayEquals(hex("0a 05 12 01 73 68 00 12 01 65 22 0d 1a 0b 1a 03 31 32 33 42 01 69 4a 01 74"), request.encode())
        assertEquals("s", request.context!!.session_data!!.utf8())
        assertNull(request.result!!.card_update!!.expiration_month)
        assertNull(request.result!!.card_update!!.cardholder_name)
    }

    @Test fun cvcMustMatchServerLengthAndAsciiDigits() {
        listOf("", "12", "1234", "1a3", "１２３").forEach { cvc ->
            val failure = assertThrows(VerificationInputException::class.java) {
                page().submission(CardVerificationInput(cvc, "", ""), PaymentsContext())
            }
            assertEquals(VerificationInputField.CVC, failure.field)
        }
    }

    @Test fun visibleExpiryAndNameAreValidatedAndHiddenCvcIsOmitted() {
        val form = form(listOf(1)).copy(minimum_month = 2, minimum_year = 2028, maximum_month = 1, maximum_year = 2030)
        val request = page(form).submission(CardVerificationInput("must-not-send", "3/29", " Example Name "), PaymentsContext())
        val result = request.result!!.card_update!!
        assertEquals(3, result.expiration_month)
        assertEquals(2029, result.expiration_year)
        assertEquals("Example Name", result.cardholder_name)
        assertNull(result.cvc)
        listOf("13/29", "0/29", "02/2027", "02/2030", "0329").forEach { expiry ->
            assertThrows(VerificationInputException::class.java) {
                page(form).submission(CardVerificationInput("", expiry, "Name"), PaymentsContext())
            }
        }
        assertThrows(VerificationInputException::class.java) {
            page(form).submission(CardVerificationInput("", "3/29", " "), PaymentsContext())
        }
    }

    @Test fun legalMessageUsesStockTagsAndCopiesDefaultTokenIntoIfdvField6() {
        // ifdu.legal16 -> ifex.default1 -> ifev{token3 "L", message5 ifju{text1 "T"}}.
        val raw = hex("18 03 50 02 50 03 50 04 82 01 0a 0a 08 1a 01 4c 2a 03 0a 01 54")
        val page = page(CreditCardUpdateForm.ADAPTER.decode(raw))
        val spec = page.requirements()
        assertNull(spec.unsupported)
        assertEquals(LegalMessageSpec("T", null), spec.legalMessage)
        val result = page.submission(CardVerificationInput("123", "", ""), PaymentsContext()).result!!.card_update!!
        assertEquals("L", result.legal_token)
        assertTrue(result.encode().toByteString().hex().contains("32014c"))
    }

    @Test fun regionalLegalMessagesAreIgnoredLikeStockCardUpdateAndBlankTextStillSubmits() {
        val form = form().copy(legal_message_set = PaymentsLegalMessageSet(
            default_message = PaymentsLegalMessage(token = "default", message = PaymentsInfoMessage()),
            regional = listOf(PaymentsRegionalLegalMessage("GB", PaymentsLegalMessage(token = "gb",
                message = PaymentsInfoMessage(text = "regional"))))))
        assertEquals(LegalMessageSpec("", null), page(form).requirements().legalMessage)
        assertEquals("default", page(form).submission(CardVerificationInput("123", "", ""), PaymentsContext())
            .result!!.card_update!!.legal_token)
        assertNull(page().submission(CardVerificationInput("123", "", ""), PaymentsContext()).result!!.card_update!!.legal_token)
    }

    @Test fun partialExpiryAndUnsupportedSubformsCannotBeSilentlySubmitted() {
        listOf(form(listOf(2)), form().copy(address_form = ByteString.EMPTY),
            form().copy(legal_message_set = PaymentsLegalMessageSet()),
            form().copy(legal_message_set = PaymentsLegalMessageSet(default_message = PaymentsLegalMessage(
                message = PaymentsInfoMessage(text = "T", template = ByteString.EMPTY)))), form().copy(cvc_length = 0)).forEach { form ->
            assertNotNull(page(form).requirements().unsupported)
            assertThrows(IOException::class.java) {
                page(form).submission(CardVerificationInput("123", "03/29", "Name"), PaymentsContext())
            }
        }
    }

    @Test fun generatedDebugStringsRedactCardInputsAndOpaqueTokens() {
        val request = page(form(emptyList())).submission(CardVerificationInput("789", "03/29", "SECRET-NAME"), PaymentsContext())
        val debug = request.toString()
        assertFalse(debug.contains("789"))
        assertFalse(debug.contains("SECRET-NAME"))
        assertFalse(debug.contains("expiration_year=2029"))
        assertNull(CreditCardUpdateResult.ADAPTER.redact(request.result!!.card_update!!).cvc)
        assertFalse(CardVerificationInput("789", "03/29", "SECRET-NAME").toString().contains("789"))
        assertFalse(PaymentsContext(session_data = "SESSION-SECRET".encodeUtf8()).toString().contains("SESSION-SECRET"))
    }

    @Test fun validationResponseUpdatesSessionAndRetainsCurrentPageAndExtras() {
        val old = action(form())
        val error = PaymentsFormError(message = "Check the security code")
        val next = PaymentsVerification.nextAction(old, InstrumentSubmitResponse(error = error,
            keep_current_page = true, response_context = PaymentsResponseContext(session_data = "new".encodeUtf8())))
        assertEquals(old.extras, next.extras)
        assertEquals(old.result!!.form, next.result!!.form)
        assertEquals(error, next.result!!.error)
        assertEquals("new", next.result!!.response_context!!.session_data!!.utf8())
        assertEquals(2, next.result!!.instruction)
    }

    @Test fun newPageIsAppliedAndMissingReplacementIsRejected() {
        val replacement = InstrumentForm(form2 = ByteString.EMPTY)
        val next = PaymentsVerification.nextAction(action(form()), InstrumentSubmitResponse(form = replacement, instruction = 1))
        assertEquals(replacement, next.result!!.form)
        assertNull(PaymentsVerification.page(next))
        assertThrows(IOException::class.java) {
            PaymentsVerification.nextAction(action(form()), InstrumentSubmitResponse(instruction = 1))
        }
    }

    @Test fun completionFollowsInstructionWhileF1InstrumentIdIsOptional() {
        assertEquals("42", PaymentsVerification.completedInstrumentId(InstrumentSubmitResponse(complete = true, instrument_id = 42)))
        assertNull(PaymentsVerification.completedInstrumentId(InstrumentSubmitResponse(instrument_id = 42)))
        assertNull(PaymentsVerification.completedInstrumentId(InstrumentSubmitResponse(instruction = 3)))
        assertNull(PaymentsVerification.completedInstrumentId(InstrumentSubmitResponse(instruction = 3, instrument_id_string = "generic")))
        assertNull(PaymentsVerification.completedInstrumentId(InstrumentSubmitResponse(instruction = 99, complete = true, instrument_id = 42)))
        assertNull(PaymentsVerification.completedInstrumentId(InstrumentSubmitResponse(instruction = 3, instrument_id = 42, error = PaymentsFormError())))
        // Saved-card updates complete without returning a new F1 ID, as accepted live.
        assertTrue(PaymentsVerification.isComplete(InstrumentSubmitResponse(instruction = 3)))
        assertTrue(PaymentsVerification.isComplete(InstrumentSubmitResponse(complete = true)))
        assertFalse(PaymentsVerification.isComplete(InstrumentSubmitResponse(instruction = 3, error = PaymentsFormError())))
        assertFalse(PaymentsVerification.isComplete(InstrumentSubmitResponse(instruction = 5)))
        assertFalse(PaymentsVerification.isComplete(InstrumentSubmitResponse(instruction = 4)))
    }

    @Test fun callbackDataAndInstrumentTokenRemainSeparate() {
        // ifok: instrument-token10="T", callback container12 -> ievx.callback2="C".
        val result = InstrumentSubmitResponse.ADAPTER.decode(hex("52 01 54 62 03 12 01 43"))
        assertEquals("T", result.instrument_token!!.utf8())
        assertEquals("C", result.integrator_result!!.callback_data!!.utf8())
    }

    @Test fun fieldErrorsUseActualMessageAndReferenceTags() {
        // iewk.message3="bad", reference5 -> ievw.form_id1="f", field_id2=1.
        val error = PaymentsFieldError.ADAPTER.decode(hex("1a 03 62 61 64 2a 05 0a 01 66 10 01"))
        assertEquals("bad", error.message)
        assertEquals("f", error.reference!!.form_id)
        assertEquals(1, error.reference!!.field_id)
    }

    @Test fun exitOrResolutionErrorsDoNotLeaveTheFormRetryable() {
        assertTrue(PaymentsVerification.canRetryCurrentPage(InstrumentSubmitResponse(error = PaymentsFormError())))
        assertTrue(PaymentsVerification.canRetryCurrentPage(InstrumentSubmitResponse(error = PaymentsFormError(action = 1))))
        listOf(2, 100, 101, 102, 103, 104, 105, 999).forEach { action ->
            assertFalse(PaymentsVerification.canRetryCurrentPage(InstrumentSubmitResponse(error = PaymentsFormError(action = action))))
        }
    }
}
