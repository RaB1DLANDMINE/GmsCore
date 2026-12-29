package org.microg.gms.smartdevice

import android.util.Log
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetAssertionRequest
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetInfoResponse
import org.microg.gms.fido.core.protocol.msgs.Ctap2CommandCode
import org.microg.gms.fido.core.transport.CtapStatus

/** Source endpoint for the raw CTAP2 byte stream carried by Smart Setup. */
internal class WearDirectTransferCtap(
    private val sessionId: () -> Long?,
    private val assertCredential: (AuthenticatorGetAssertionRequest) -> ByteArray,
) : WearFidoTransport.Endpoint {
    private var triedAssertion = false

    override fun exchange(incoming: ByteArray): ByteArray {
        val command = incoming.first()
        Log.i("GmsDirectTransfer", "fido: RX CTAP2 command=0x${(command.toInt() and 0xff).toString(16)}")
        return when (command) {
            Ctap2CommandCode.AuthenticatorGetInfo.byte -> {
                if (incoming.size != 1) return status(CtapStatus.CTAP1_ERR_INVALID_LENGTH)
                val info = AuthenticatorGetInfoResponse(
                    versions = listOf("FIDO_2_0"),
                    aaguid = ByteArray(16),
                    options = AuthenticatorGetInfoResponse.Companion.Options(
                        platformDevice = true, userPresence = true, userVerification = true,
                    ),
                )
                byteArrayOf(0) + info.encodePayload()
            }
            Ctap2CommandCode.AuthenticatorGetAssertion.byte -> {
                if (triedAssertion) return status(CtapStatus.CTAP2_ERR_NOT_ALLOWED)
                triedAssertion = true
                val request = try {
                    AuthenticatorGetAssertionRequest.decodeDirectTransfer(incoming.copyOfRange(1, incoming.size), sessionId())
                } catch (_: Exception) {
                    return status(CtapStatus.CTAP2_ERR_INVALID_CBOR)
                }
                val allow = request.allowList.joinToString { android.util.Base64.encodeToString(it.id, android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE) }
                Log.i("GmsDirectTransfer", "fido: GetAssertion rpId=${request.rpId} cdh=${request.clientDataHash.size}B allowList=${request.allowList.size} [$allow] uv=${request.options?.userVerification} up=${request.options?.userPresence}")
                if (request.rpId != "google.com" || request.clientDataHash.size != 32) {
                    return status(CtapStatus.CTAP1_ERR_INVALID_PARAMETER)
                }
                assertCredential(request)
            }
            Ctap2CommandCode.AuthenticatorGetNextAssertion.byte -> status(CtapStatus.CTAP2_ERR_NOT_ALLOWED)
            else -> status(CtapStatus.CTAP1_ERR_INVALID_COMMAND)
        }
    }

    private fun status(status: CtapStatus): ByteArray = byteArrayOf(status.code)
}
