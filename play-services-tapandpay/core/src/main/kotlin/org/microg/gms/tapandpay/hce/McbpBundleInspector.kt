/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.hce

import java.io.IOException
import okio.ByteString.Companion.decodeBase64
import org.microg.gms.tapandpay.backend.proto.PaymentBundleEnvelope
import org.microg.gms.tapandpay.backend.proto.TokenizeCardResponse

/** Validates an initial MCBP delivery without exposing profile or key bytes. */
internal object McbpBundleInspector {
    class Summary(val profileRecordCount: Int, val credentialCount: Int,
                  val credentialsWithKeyMaterial: Int,
                  val replacesExisting: Boolean)

    @Throws(IOException::class)
    fun inspectInitial(response: TokenizeCardResponse): Summary {
        val payload = decodeIncludedPayload(response)
        val envelope = try { PaymentBundleEnvelope.ADAPTER.decode(payload) }
            catch (e: Exception) { throw IOException("MCBP envelope is malformed", e) }
        val update = envelope.mcbp ?: throw IOException("Payment bundle is not MCBP")
        val profile = update.static_profile
        if (profile == null)
            throw IOException("Initial MCBP bundle has no static profile")
        if (update.credentials.isEmpty())
            throw IOException("Initial MCBP bundle has no single-use credentials")
        val atcs = HashSet<Int>(update.credentials.size)
        var complete = 0
        for (credential in update.credentials) {
            val atc = credential.atc ?: throw IOException("MCBP credential has no ATC")
            if (atc.size != 2) throw IOException("MCBP credential has an invalid ATC")
            val value = ((atc[0].toInt() and 0xFF) shl 8) or (atc[1].toInt() and 0xFF)
            if (!atcs.add(value)) throw IOException("MCBP bundle repeats an ATC")
            if ((credential.sk_cl_umd?.size ?: 0) > 0 && (credential.sk_cl_md?.size ?: 0) > 0 &&
                (credential.sk_rp_umd?.size ?: 0) > 0 && (credential.sk_rp_md?.size ?: 0) > 0) complete++
        }
        return Summary(profile.card_profile?.records?.size ?: 0, update.credentials.size,
            complete, update.replace_credentials == true)
    }

    /** Secret bytes: callers must place these directly in protected storage. */
    fun decodeIncludedPayload(response: TokenizeCardResponse): ByteArray {
        if (response.payment_bundle?.delivery_option != DELIVERY_INCLUDED)
            throw IOException("Payment bundle was not included in the tokenization response")
        val encoded = response.payment_bundle_base64
            ?.takeIf { it.isNotEmpty() && it.length <= MAX_ENCODED_LENGTH }
            ?: throw IOException("MCBP payload is missing or too large")
        if (!BASE64_CHARS.matches(encoded) || encoded.length % 4 == 1)
            throw IOException("MCBP payload is not standard base64")
        return encoded.decodeBase64()?.toByteArray()
            ?: throw IOException("MCBP payload could not be decoded")
    }

    private const val DELIVERY_INCLUDED = 2
    private const val MAX_ENCODED_LENGTH = 4 * 1024 * 1024
    private val BASE64_CHARS = Regex("[A-Za-z0-9+/]+={0,2}")
}
