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

class BillingAddressTest {
    private val metadata = """{"id":"data/GB","fmt":"%N%n%O%n%A%n%C%n%Z","require":"ACZ","lang":"en"}"""
    private fun form() = BillingAddressForm(country_metadata_json = metadata, allowed_countries = listOf("GB"),
        identity = BillingAddressIdentity(id = "address-form", token = "address-token".encodeUtf8(), numeric_id = 7),
        defaults = BillingAddressResult(address = BillingPostalAddress(country_code = "GB", recipient = "Original Name",
            address_lines = listOf("Old Street"), locality = "Old Town", postal_code = "OLD"), field6 = "receipt".encodeUtf8()))
    private fun values() = mapOf(BillingAddressField.RECIPIENT to "Example Name", BillingAddressField.LINE1 to "1 Test Street",
        BillingAddressField.LINE2 to "Flat 2", BillingAddressField.LOCALITY to "London",
        BillingAddressField.POSTAL_CODE to "sw1a 1aa", BillingAddressField.ORGANIZATION to "")

    @Test fun metadataDrivesFieldOrderAndRequirementsInsteadOfAssumingAUsAddress() {
        val spec = BillingAddressPage(form()).requirements()
        assertNull(spec.unsupported)
        assertEquals("GB", spec.countryCode)
        assertEquals(listOf(BillingAddressField.RECIPIENT, BillingAddressField.ORGANIZATION, BillingAddressField.LINE1,
            BillingAddressField.LINE2, BillingAddressField.LOCALITY, BillingAddressField.POSTAL_CODE), spec.fields.map { it.field })
        assertTrue(spec.fields.first { it.field == BillingAddressField.POSTAL_CODE }.required)
        assertFalse(spec.fields.first { it.field == BillingAddressField.LINE2 }.required)
        assertFalse(spec.fields.any { it.field == BillingAddressField.ADMIN_AREA })
    }

    @Test fun submissionContainsPostalAddressAndOriginalFormIdentityAtStockTags() {
        val result = BillingAddressPage(form()).result(BillingAddressInput(values()))
        assertEquals("address-form", result.form_id)
        assertEquals("address-token", result.form_token!!.utf8())
        assertEquals(7L, result.numeric_id)
        assertEquals("receipt", result.field6!!.utf8())
        assertEquals(listOf("1 Test Street", "Flat 2"), result.address!!.address_lines)
        assertEquals("SW1A 1AA", result.address!!.postal_code)
        assertEquals("Example Name", result.address!!.recipient)
        assertEquals("en", result.address!!.language_code)
        assertNull(result.omitted)
    }

    @Test fun goldenAddressResultDecodesNonConsecutivePostalAndIdentityTags() {
        // jbll country1=GB, locality5=L, postal12=Z, line14=A, recipient28=N.
        // iexn address1; form-id5=I, token7=T, numeric-id8=7.
        val raw = "0a 11 0a 02 47 42 2a 01 4c 62 01 5a 72 01 41 e2 01 01 4e 2a 01 49 3a 01 54 40 07"
            .split(" ").map { it.toInt(16).toByte() }.toByteArray()
        val result = BillingAddressResult.ADAPTER.decode(raw)
        assertEquals("GB", result.address!!.country_code)
        assertEquals("L", result.address!!.locality)
        assertEquals("Z", result.address!!.postal_code)
        assertEquals(listOf("A"), result.address!!.address_lines)
        assertEquals("N", result.address!!.recipient)
        assertEquals("I", result.form_id)
        assertEquals("T", result.form_token!!.utf8())
        assertEquals(7L, result.numeric_id)
    }

    @Test fun readonlyAndHiddenValuesCannotBeOverriddenByInput() {
        val page = BillingAddressPage(form().copy(readonly_fields = listOf(2), hidden_fields = listOf(7)))
        val result = page.result(BillingAddressInput(values()))
        assertEquals("Original Name", result.address!!.recipient)
        assertEquals("OLD", result.address!!.postal_code)
        assertFalse(page.requirements().fields.any { it.field == BillingAddressField.POSTAL_CODE })
    }

    @Test fun absentRequiredValuesFailButOptionalFieldsMayBeBlank() {
        listOf(BillingAddressField.RECIPIENT, BillingAddressField.LINE1, BillingAddressField.LOCALITY, BillingAddressField.POSTAL_CODE).forEach { missing ->
            val failure = assertThrows(BillingAddressInputException::class.java) {
                BillingAddressPage(form()).result(BillingAddressInput(values() - missing))
            }
            assertEquals(missing, failure.field)
        }
        BillingAddressPage(form()).result(BillingAddressInput(values() - BillingAddressField.ORGANIZATION - BillingAddressField.LINE2))
    }

    @Test fun unsupportedCountryMetadataOrCustomControlsAreNotSilentlyIgnored() {
        listOf(form().copy(country_metadata_json = "{}"), form().copy(country_metadata_json = "bad-json"),
            form().copy(allowed_countries = listOf("US")), form().copy(additional_fields = listOf(ByteString.EMPTY)),
            form().copy(optional_address_label = "No address"), form().copy(mode = 3),
            form().copy(country_metadata_json = """{"id":"data/GB","fmt":"%N%n%Q","require":""}"""),
            form().copy(defaults = BillingAddressResult(address = BillingPostalAddress(country_code = "US")))).forEach { descriptor ->
            val page = BillingAddressPage(descriptor)
            assertNotNull(page.requirements().unsupported)
            assertThrows(IOException::class.java) { page.result(BillingAddressInput(values())) }
        }
    }

    @Test fun chosenAddressOptionProvidesDefaultsAndPreservesUnknownPostalFields() {
        val unknown = byteArrayOf(0x98.toByte(), 0x06, 0x01).toByteString()
        val selected = BillingAddressResult(address = BillingPostalAddress(country_code = "GB", recipient = "Selected Name",
            unknownFields = unknown), field6 = "selected-receipt".encodeUtf8())
        val page = BillingAddressPage(form().copy(options = listOf(BillingAddressOption(result = selected)), selected_option = 0))
        assertEquals("Selected Name", page.requirements().fields.first().initial)
        val result = page.result(BillingAddressInput(values()))
        assertEquals("selected-receipt", result.field6!!.utf8())
        assertEquals(unknown, result.address!!.unknownFields)
    }

    @Test fun legacyIdentityAndPhoneAreSubmittedWithoutPromotingThemToCardholderName() {
        val page = BillingAddressPage(form().copy(identity = null, id = "legacy-id", token = "legacy-token".encodeUtf8(),
            numeric_id = 9, show_phone = true))
        val result = page.result(BillingAddressInput(values() + (BillingAddressField.PHONE to "+44 123")))
        assertEquals("legacy-id", result.form_id)
        assertEquals("legacy-token", result.form_token!!.utf8())
        assertEquals(9L, result.numeric_id)
        assertEquals("+44 123", result.phone)
    }

    @Test fun verificationSubmissionCarriesAddressAsIfdvField5AndRedactsDebugStrings() {
        val descriptor = CreditCardUpdateForm(cvc_length = 3, hidden_fields = listOf(2, 3, 4), address_form = form().encode().toByteString())
        val action = InstrumentActionToken(result = InstrumentActionResult(response_context = PaymentsResponseContext(),
            form = InstrumentForm(form3 = descriptor.encode().toByteString())))
        val page = PaymentsVerification.page(action)!!
        assertNull(page.requirements().unsupported)
        val request = page.submission(CardVerificationInput("123", "", "", BillingAddressInput(values())), PaymentsContext())
        val address = BillingAddressResult.ADAPTER.decode(request.result!!.card_update!!.address!!)
        assertEquals("GB", address.address!!.country_code)
        assertEquals("1 Test Street", address.address!!.address_lines.first())
        assertFalse(request.toString().contains("Test Street"))
        assertFalse(address.toString().contains("Example Name"))
        assertFalse(page.requirements().toString().contains("Original Name"))
        assertFalse(BillingAddressPage(form()).requirements().toString().contains("Old Street"))
    }
}
