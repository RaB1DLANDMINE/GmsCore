/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.hce

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.microg.gms.tapandpay.backend.proto.McbpBundleUpdate
import org.microg.gms.tapandpay.backend.proto.McbpCardProfile
import org.microg.gms.tapandpay.backend.proto.McbpCardRecord
import org.microg.gms.tapandpay.backend.proto.McbpSingleUseCredential
import org.microg.gms.tapandpay.backend.proto.McbpStaticProfile
import org.microg.gms.tapandpay.backend.proto.PaymentBundleDelivery
import org.microg.gms.tapandpay.backend.proto.PaymentBundleEnvelope
import org.microg.gms.tapandpay.backend.proto.TokenizeCardResponse
import okio.ByteString.Companion.toByteString

class McbpBundleInspectorTest {
    private fun response(payload: String, option: Int = 2) = TokenizeCardResponse(
        payment_bundle = PaymentBundleDelivery(delivery_option = option),
        payment_bundle_base64 = payload, status = 2)

    @Test fun decodesRecoveredTokenResponseFieldsAndMcbpEnvelope() {
        // Raw iyhr fields 2 (iygf) and 4 (base64 ifpv), plus field 11 status.
        val payload = "EgsKAwoBARIEGgIAAQ=="
        val wire = byteArrayOf(0x12, 0x02, 0x08, 0x02, 0x22, 0x14) +
            payload.toByteArray(Charsets.US_ASCII) + byteArrayOf(0x58, 0x02)
        val decoded = TokenizeCardResponse.ADAPTER.decode(wire)
        assertEquals(2, decoded.payment_bundle?.delivery_option)
        assertEquals(payload, decoded.payment_bundle_base64)
        assertEquals(2, decoded.status)
        val summary = McbpBundleInspector.inspectInitial(decoded)
        assertEquals(1, summary.credentialCount)
        assertEquals(0, summary.profileRecordCount)
        assertEquals(0, summary.credentialsWithKeyMaterial)
        assertFalse(summary.replacesExisting)
    }

    @Test fun refusesDeferredDeliveryWithoutAProfile() {
        assertRejects(response("EgsKAwoBARIEGgIAAQ==", option = 1))
        assertRejects(response("not base64!"))
        assertRejects(response("AA=="))
    }

    @Test fun refusesReusedOrMalformedAtc() {
        fun key(atc: ByteArray) = McbpSingleUseCredential(atc = atc.toByteString())
        val profile = McbpStaticProfile(application_data = byteArrayOf(1).toByteString())
        val duplicate = PaymentBundleEnvelope(mcbp = McbpBundleUpdate(static_profile = profile,
            credentials = listOf(key(byteArrayOf(0, 1)), key(byteArrayOf(0, 1)))))
        val short = PaymentBundleEnvelope(mcbp = McbpBundleUpdate(static_profile = profile,
            credentials = listOf(key(byteArrayOf(1)))))
        assertRejects(response(java.util.Base64.getEncoder().encodeToString(duplicate.encode())))
        assertRejects(response(java.util.Base64.getEncoder().encodeToString(short.encode())))
    }

    @Test fun recoversAllSixSingleUseCredentialFields() {
        // ifps: sk_cl_umd, sk_cl_md, ATC, IDN, sk_rp_umd, sk_rp_md.
        val raw = byteArrayOf(
            0x0A, 0x01, 0x11, 0x12, 0x01, 0x22, 0x1A, 0x02, 0x00, 0x02,
            0x22, 0x01, 0x33, 0x2A, 0x01, 0x44, 0x32, 0x01, 0x55)
        val key = McbpSingleUseCredential.ADAPTER.decode(raw)
        assertArrayEquals(byteArrayOf(0x11), key.sk_cl_umd?.toByteArray())
        assertArrayEquals(byteArrayOf(0x22), key.sk_cl_md?.toByteArray())
        assertArrayEquals(byteArrayOf(0x00, 0x02), key.atc?.toByteArray())
        assertArrayEquals(byteArrayOf(0x33), key.idn?.toByteArray())
        assertArrayEquals(byteArrayOf(0x44), key.sk_rp_umd?.toByteArray())
        assertArrayEquals(byteArrayOf(0x55), key.sk_rp_md?.toByteArray())
        val envelope = PaymentBundleEnvelope(mcbp = McbpBundleUpdate(
            static_profile = McbpStaticProfile(
                card_profile = McbpCardProfile(records = listOf(McbpCardRecord(
                    field1 = byteArrayOf(1).toByteString(),
                    field2 = byteArrayOf(1).toByteString(),
                    record_data = byteArrayOf(0x70).toByteString())))),
            credentials = listOf(key)))
        val encoded = java.util.Base64.getEncoder().encodeToString(envelope.encode())
        val summary = McbpBundleInspector.inspectInitial(response(encoded))
        assertEquals(1, summary.credentialsWithKeyMaterial)
        assertEquals(1, summary.profileRecordCount)
    }

    private fun assertRejects(response: TokenizeCardResponse) {
        try {
            McbpBundleInspector.inspectInitial(response)
            fail("Expected invalid MCBP bundle to be rejected")
        } catch (_: IOException) {
        }
    }
}
