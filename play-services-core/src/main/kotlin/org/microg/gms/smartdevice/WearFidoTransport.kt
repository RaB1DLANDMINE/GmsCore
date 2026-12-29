package org.microg.gms.smartdevice

import android.util.Base64
import org.json.JSONObject

/** Adapts opaque authenticator messages to the existing encrypted Smart Setup channel. */
internal class WearFidoTransport(private val endpoint: Endpoint) {
    /** A session-scoped authenticator endpoint. The transport never interprets its messages. */
    fun interface Endpoint {
        fun exchange(incoming: ByteArray): ByteArray?
    }

    fun accept(encodedMessage: String): ByteArray? {
        require(encodedMessage.length in 1..MAX_ENCODED_SIZE) { "Invalid FIDO message size" }
        val incoming = Base64.decode(encodedMessage, Base64.DEFAULT)
        require(incoming.size in 1..MAX_MESSAGE_SIZE) { "Invalid FIDO message size" }
        return endpoint.exchange(incoming)?.let(::encode)
    }

    companion object {
        private const val MAX_MESSAGE_SIZE = 64 * 1024
        private const val MAX_ENCODED_SIZE = ((MAX_MESSAGE_SIZE + 2) / 3) * 4

        fun encode(message: ByteArray): ByteArray {
            require(message.size in 1..MAX_MESSAGE_SIZE) { "Invalid FIDO message size" }
            val payload = JSONObject().put("fidoMessage", Base64.encodeToString(message, Base64.NO_WRAP))
            return JSONObject().put("protocolVersion", 3).put("secondDeviceAuthPayload", payload)
                .toString().toByteArray(Charsets.UTF_8)
        }
    }
}
