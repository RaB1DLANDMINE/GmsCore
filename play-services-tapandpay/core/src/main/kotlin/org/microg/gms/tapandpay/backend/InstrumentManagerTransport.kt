/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.backend

import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.microg.gms.tapandpay.backend.proto.InstrumentSubmitRequest
import org.microg.gms.tapandpay.backend.proto.InstrumentSubmitResponse

/** gwco/gwcm/gvko native transport: raw ifoj/ifok, not the tapandpay Any envelope. */
internal class InstrumentManagerTransport(
    client: OkHttpClient,
    private val accessToken: () -> String,
    private val invalidate: (String) -> Unit,
    private val versionCode: String,
    private val endpoint: HttpUrl = "https://wallet.google.com/payments/apis-secure/InstrumentManager/SavePage?s7e_mode=proto".toHttpUrl()
) {
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()

    fun submit(request: InstrumentSubmitRequest, secureHeaderValues: List<String>): InstrumentSubmitResponse {
        val secureHeaders = PaymentsVerification.secureHeaders(secureHeaderValues)
        val bytes = request.encode()
        var token = accessToken()
        repeat(2) { attempt ->
            val builder = Request.Builder().url(endpoint)
                .header("Authorization", "Bearer $token")
                .header("X-Modality", "ANDROID_NATIVE")
                .header("X-Version", versionCode)
                .post(bytes.toRequestBody("application/x-protobuf".toMediaType()))
            secureHeaders.forEach { (name, value) -> builder.header(name, value) }
            client.newCall(builder.build()).execute().use { response ->
                if (response.code == 401 && attempt == 0) {
                    invalidate(token)
                    token = accessToken()
                } else {
                    if (response.code != 200) throw IOException("Payments verification: HTTP ${response.code}")
                    if (!response.header("Content-Type").orEmpty().substringBefore(';').trim()
                            .equals("application/x-protobuf", ignoreCase = true)) {
                        throw IOException("Payments verification: unexpected response format")
                    }
                    val source = response.body?.source() ?: throw IOException("Payments verification: empty response")
                    if (source.request(4L * 1024 * 1024 + 1)) throw IOException("Payments verification: response too large")
                    return InstrumentSubmitResponse.ADAPTER.decode(source.readByteArray())
                }
            }
        }
        throw IOException("Payments verification: authorization failed")
    }
}
