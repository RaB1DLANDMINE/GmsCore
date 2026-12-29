/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.backend

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.microg.gms.tapandpay.backend.proto.*

class InstrumentManagerTransportTest {
    private val server = MockWebServer()
    private val client = OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).callTimeout(3, TimeUnit.SECONDS).build()
    private val request = InstrumentSubmitRequest(result = InstrumentFormResult(card_update = CreditCardUpdateResult(cvc = "123")))

    @Before fun start() { server.start() }
    @After fun stop() { server.shutdown() }
    private fun response() = MockResponse().setHeader("Content-Type", "application/x-protobuf")
        .setBody(Buffer().write(InstrumentSubmitResponse(instruction = 3, instrument_id = 42).encode()))
    private fun transport(token: () -> String = { "test-token" }, invalidate: (String) -> Unit = {}) = InstrumentManagerTransport(
        client, token, invalidate, "264432000", server.url("/payments/apis-secure/InstrumentManager/SavePage?s7e_mode=proto"))

    @Test fun postsRawSubmissionWithNativeHeadersAndServerSecureMetadata() {
        server.enqueue(response())
        assertEquals(42L, transport().submit(request, listOf("EES-Proto-Tokenization", "4.3.3;1")).instrument_id)
        val sent = server.takeRequest()
        assertEquals("POST", sent.method)
        assertEquals("/payments/apis-secure/InstrumentManager/SavePage?s7e_mode=proto", sent.path)
        assertEquals("Bearer test-token", sent.getHeader("Authorization"))
        assertEquals("ANDROID_NATIVE", sent.getHeader("X-Modality"))
        assertEquals("264432000", sent.getHeader("X-Version"))
        assertEquals("4.3.3;1", sent.getHeader("EES-Proto-Tokenization"))
        assertEquals("application/x-protobuf", sent.getHeader("Content-Type"))
        assertEquals(request, InstrumentSubmitRequest.ADAPTER.decode(sent.body.readByteArray()))
    }

    @Test fun refreshesOnlyAfterAnExplicitUnauthorizedResponse() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(response())
        var calls = 0
        val invalidated = mutableListOf<String>()
        transport({ if (calls++ == 0) "old" else "fresh" }, { invalidated.add(it) }).submit(request, emptyList())
        assertEquals(listOf("old"), invalidated)
        assertEquals("Bearer old", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer fresh", server.takeRequest().getHeader("Authorization"))
        assertEquals(2, server.requestCount)
    }

    @Test fun redirectDoesNotForwardCredentialsOrCardData() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/unexpected")))
        assertThrows(IOException::class.java) { transport().submit(request, emptyList()) }
        assertEquals(1, server.requestCount)
    }

    @Test fun rejectsAuthenticationHeaderInjectionBeforeFetchingAnAccessToken() {
        var fetched = false
        assertThrows(IOException::class.java) {
            transport({ fetched = true; "token" }).submit(request, listOf("Authorization", "bad"))
        }
        assertFalse(fetched)
        assertEquals(0, server.requestCount)
        assertThrows(IOException::class.java) { PaymentsVerification.secureHeaders(listOf("EES-Proto-Tokenization")) }
        assertThrows(IOException::class.java) { PaymentsVerification.secureHeaders(listOf("EES-Proto-Tokenization", "bad\r\nheader")) }
        listOf("Authorization", "cookie", "Host", "Content-Length", "Proxy-Authorization", "X-Version", "", "Bad Name").forEach { name ->
            assertThrows(IOException::class.java) { PaymentsVerification.secureHeaders(listOf(name, "x")) }
        }
        // Like stock gwcm, other server-supplied pairs are forwarded unchanged.
        assertEquals(listOf("EES-Proto-Tokenization" to "4.50.5.1;52", "X-Goog-Ext-Example" to "opaque value"),
            PaymentsVerification.secureHeaders(listOf("EES-Proto-Tokenization", "4.50.5.1;52", "X-Goog-Ext-Example", "opaque value")))
    }

    @Test fun disconnectAfterReceivingSubmissionDoesNotAutomaticallyReplayIt() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertThrows(IOException::class.java) { transport().submit(request, emptyList()) }
        assertEquals(1, server.requestCount)
    }

    @Test fun htmlResponseIsNotTreatedAsSuccessfulVerification() {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<html>not protobuf</html>"))
        assertThrows(IOException::class.java) { transport().submit(request, emptyList()) }
    }
}
