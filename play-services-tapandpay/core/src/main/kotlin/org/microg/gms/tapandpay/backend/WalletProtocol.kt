/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.backend

import java.io.IOException
import org.microg.gms.tapandpay.backend.proto.BackendError
import org.microg.gms.tapandpay.backend.proto.ResponseEnvelope
import org.microg.gms.tapandpay.backend.proto.RpcStatus

class WalletBackendException(val operation: String, val error: BackendError) : IOException(
    "$operation: backend error ${error.code ?: 0}" +
            error.details.map { it.type_url.orEmpty().substringAfterLast('/') }.filter(String::isNotEmpty)
                .joinToString(prefix = " [", postfix = "]")
) {
    /** Bounded server text with common identifiers removed; never include opaque payload bytes. */
    fun safeDiagnostic(): String {
        val fields = listOf(error.field2, error.field3, error.field5)
        val hints = listOf("attestation", "integrity", "device", "terms", "account", "issuer", "card")
            .filter { hint -> fields.any { it?.contains(hint, ignoreCase = true) == true } }
        val knownDetails = setOf("TokenizationErrorDetails", "AttestationErrorDetails",
            "CommonErrorDetails", "SetupErrorDetails", "WorkflowError",
            "ManagedSecureElementServiceError")
        val details = error.details.map { it.type_url.orEmpty().substringAfterLast('.') }
            .map { if (it in knownDetails) it else "other" }
        return buildString {
            append("backend error ").append(error.code ?: 0)
            append("; fields=").append(fields.joinToString("/") { (it?.length ?: 0).toString() })
            append("; details=").append(if (details.isEmpty()) "none" else details.joinToString(","))
            if (hints.isNotEmpty()) append("; hints=").append(hints.joinToString(","))
            val serverText = fields.filterNotNull().filter(String::isNotBlank)
                .joinToString(" | ") { redactServerText(it) }.take(320)
            if (serverText.isNotBlank()) append("; message=").append(serverText)
        }
    }

    private fun redactServerText(raw: String): String = raw
        .replace(Regex("[\\p{L}0-9._%+-]+@[\\p{L}0-9.-]+\\.[A-Za-z]{2,}"), "[email]")
        .replace(Regex("https?://\\S+"), "[link]")
        .replace(Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F-]{20,}\\b"), "[id]")
        .replace(Regex("\\b[0-9]{4,}\\b"), "[number]")
        .replace(Regex("\\b[0-9A-Za-z_-]{28,}\\b"), "[value]")
        .replace(Regex("[\\r\\n\\t]+"), " ")
        .take(240)
}

/**
 * Best-effort description of a non-200 body: our envelope's error, a google.rpc.Status, or short text.
 * Only codes, type names and server messages are surfaced; opaque payload bytes never are.
 */
fun describeHttpError(contentType: String?, bytes: ByteArray): String? {
    if (bytes.isEmpty()) return null
    val type = contentType.orEmpty().substringBefore(';').trim().lowercase()
    if (type.startsWith("text/") || type.contains("json")) {
        return String(bytes, Charsets.UTF_8).replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim().take(300)
    }
    runCatching { ResponseEnvelope.ADAPTER.decode(bytes).context?.error }.getOrNull()?.let { error ->
        return "backend error ${error.code ?: 0}" + error.details.map { it.type_url.orEmpty().substringAfterLast('/') }
            .filter(String::isNotEmpty).joinToString(prefix = " [", postfix = "]") +
            listOfNotNull(error.field2, error.field3, error.field5).filter(String::isNotBlank).joinToString(prefix = " ", separator = " ").take(300)
    }
    runCatching { RpcStatus.ADAPTER.decode(bytes) }.getOrNull()?.takeIf { it.code != null || it.message != null }?.let { status ->
        return "status ${status.code ?: 0}: ${status.message.orEmpty().take(300)}" + status.details
            .map { it.type_url.orEmpty().substringAfterLast('/') }.filter(String::isNotEmpty).joinToString(prefix = " [", postfix = "]")
    }
    return "${bytes.size} bytes of $type"
}

/** Keep the full structured error in memory; never dump tokens or payloads to logcat. */
fun decodeWalletResponse(operation: String, bytes: ByteArray): ByteArray {
    val envelope = ResponseEnvelope.ADAPTER.decode(bytes)
    envelope.context?.error?.let { throw WalletBackendException(operation, it) }
    val payload = envelope.payload ?: throw IOException("$operation: response is missing its payload")
    // GMS's Any uses proto3 defaults: an omitted value in a present Any is an empty message.
    return payload.body?.toByteArray() ?: byteArrayOf()
}
