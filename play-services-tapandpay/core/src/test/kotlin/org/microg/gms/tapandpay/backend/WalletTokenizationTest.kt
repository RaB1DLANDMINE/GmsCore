/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.backend

import org.junit.Assert.*
import org.junit.Test
import org.microg.gms.tapandpay.backend.proto.CardReference
import org.microg.gms.tapandpay.backend.proto.CheckEligibilityRequest
import org.microg.gms.tapandpay.backend.proto.CheckEligibilityResponse
import org.microg.gms.tapandpay.backend.proto.SaveToPlatformRequest
import org.microg.gms.tapandpay.backend.proto.SaveToPlatformResponse
import org.microg.gms.tapandpay.backend.proto.TokenizeCardRequest
import org.microg.gms.tapandpay.backend.proto.TokenizeCardResponse

class WalletTokenizationTest {
    private fun hex(value: String) = value.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test fun stockSavedCardFieldsDecodeWithPlainCallingPackage() {
        // iyhp: card1(instrument_id1), verdict3, session7, name8, package9,
        // attestation12(type1), HCE method16. gowy uses null-to-empty btrw.c, not Base64.
        val fixture = hex("0a 03 0a 01 69 1a 01 76 3a 01 73 42 01 6e 4a 03 61 2e 62 62 02 08 02 80 01 01")
        val request = TokenizeCardRequest.ADAPTER.decode(fixture)
        assertEquals("i", request.card?.instrument_id)
        assertEquals("v", request.verdict)
        assertEquals("s", request.session_id)
        assertEquals("n", request.cardholder_name)
        assertEquals("a.b", request.calling_package)
        assertEquals(2, request.attestation?.type)
        assertEquals(1, request.entry_point)
        assertArrayEquals(fixture, request.encode())
    }

    @Test fun responseDecodesStockIyhrTagsAndRetainsUnknownFields() {
        // iyhr: bundle_handle3, state5 (gotg.S), IDV status11, int64 field13, unknown field20.
        val fixture = hex("1a 01 7a 2a 02 01 02 58 03 68 2a a0 01 07")
        val response = TokenizeCardResponse.ADAPTER.decode(fixture)
        assertEquals(3, response.status)
        assertEquals("7a", response.bundle_handle?.hex())
        assertEquals("0102", response.tokenization_state?.hex())
        assertEquals(42L, response.field13)
        val encoded = TokenizeCardResponse.ADAPTER.decode(response.encode())
        assertEquals(response, encoded)
        assertEquals(hex("a0 01 07").toList(), encoded.unknownFields.toByteArray().toList())
    }

    @Test fun checkEligibilityUsesStockIyejTagsWithPackedEnumLists() {
        // iyej: new_card3, session4, client_type5, tsps6 packed, package7, callback9, bundles10 packed,
        // capabilities13 packed, entry_point15, method19.
        val request = CheckEligibilityRequest(new_card = false, session_id = "s", client_type = 1, supported_tsps = listOf(5),
            calling_package = "p", callback_data = okio.ByteString.of(7), supported_bundles = listOf(2, 9),
            capabilities = listOf(2, 3), entry_point = 0, tokenization_method = 1)
        assertArrayEquals(hex("18 00 22 01 73 28 01 32 01 05 3a 01 70 4a 01 07 52 02 02 09 6a 02 02 03 78 00 98 01 01"),
            request.encode())
    }

    @Test fun checkEligibilityResponseDecodesStockIyeoTags() {
        // iyeo: receipt1, tsp2 MASTERCARD_TSP5, card9 {instrument_id1}, bundle10 MASTERCARD_BUNDLE2.
        val response = CheckEligibilityResponse.ADAPTER.decode(hex("0a 01 72 10 05 4a 03 0a 01 69 50 02"))
        assertEquals("72", response.eligibility_receipt?.hex())
        assertEquals(5, response.tsp)
        assertEquals("i", response.card?.instrument_id)
        assertEquals(2, response.bundle_type)
    }

    @Test fun mcbpTokenizeSendsReceiptAndEmptyPresentCryptoParameters() {
        // gniy: CryptoParameters.a carries the iyfu default instance, so field6 is present and empty.
        val request = TokenizeCardRequest(eligibility_receipt = okio.ByteString.of(1), crypto_parameters = okio.ByteString.EMPTY)
        assertArrayEquals(hex("12 01 01 32 00"), request.encode())
    }

    @Test fun saveToPlatformUsesStockIygrTags() {
        // iygr: callback1 bytes, card2 {instrument_id1}, session3, HCE method4.
        val request = SaveToPlatformRequest(callback_data = okio.ByteString.of(1, 2), card = CardReference("i"),
            session_id = "s", tokenization_method = 1)
        assertArrayEquals(hex("0a 02 01 02 12 03 0a 01 69 1a 01 73 20 01"), request.encode())
        // iygs: status1, int64 2, bytes 3.
        assertEquals(2, SaveToPlatformResponse.ADAPTER.decode(hex("08 02 10 05")).status)
    }

    @Test fun absentAndFutureIdvStatusesRemainDistinct() {
        assertNull(TokenizeCardResponse.ADAPTER.decode(byteArrayOf()).status)
        assertEquals(0, TokenizeCardResponse.ADAPTER.decode(hex("58 00")).status)
        assertEquals(99, TokenizeCardResponse.ADAPTER.decode(hex("58 63")).status)
    }
}
