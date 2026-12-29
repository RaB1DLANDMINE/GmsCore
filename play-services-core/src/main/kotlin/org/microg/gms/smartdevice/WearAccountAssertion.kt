package org.microg.gms.smartdevice

import android.content.Context
import android.util.Base64
import android.util.Log
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialDescriptor
import com.google.android.gms.fido.fido2.api.common.PublicKeyCredentialUserEntity
import kotlinx.coroutines.runBlocking
import org.microg.gms.cryptauth.probeWearFidoEnroll
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetAssertionRequest
import org.microg.gms.fido.core.protocol.msgs.AuthenticatorGetAssertionResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec

private const val TAG = "WearAccountAssertion"
private const val PREFS = "cryptauth_fido_autoenroll"

/**
 * Build the google.com FIDO assertion the watch's second-device-auth GetAssertion asks for, signed by the
 * CryptAuth-enrolled fido:android_software_key P256 key (persisted at enrollment). Mirrors stock gimk.a:
 *   authenticatorData = SHA256("google.com") + 0x01 (User Present) + counter (4B big-endian)
 *   signature         = ECDSA-SHA256(authenticatorData || clientDataHash)
 *   credentialId      = the enrolled key handle;  userHandle = account email bytes.
 * Stock reads the counter from the CryptAuth service (atft.h); we keep a local monotonic counter instead.
 */
fun Context.buildWearAccountAssertion(
    request: AuthenticatorGetAssertionRequest, account: String,
): AuthenticatorGetAssertionResponse? {
    if (request.rpId != "google.com" || request.clientDataHash.size != 32) return null
    val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    // Enroll-on-demand, exactly like stock gimk ("No FIDO key for account, forcing enrollment"):
    // the whole flow is automatic — no manual FIDO_WEAR_ENROLL broadcast needed.
    if (prefs.getString("$account/wearP256Handle", null) == null ||
        prefs.getString("$account/wearP256Private", null) == null) {
        Log.i(TAG, "no enrolled wear FIDO key for $account; enrolling now")
        val result = runCatching { runBlocking { probeWearFidoEnroll(account) } }
            .getOrElse { "enroll threw ${it.javaClass.simpleName}: ${it.message}" }
        Log.i(TAG, "auto-enroll: $result")
    }
    val handleB64 = prefs.getString("$account/wearP256Handle", null) ?: return null
    val privB64 = prefs.getString("$account/wearP256Private", null) ?: return null
    val handle = Base64.decode(handleB64, Base64.NO_WRAP)

    // Google drives selection via the allowList (the handle it registered). Match on it; empty = discoverable.
    if (request.allowList.isNotEmpty() && request.allowList.none { it.id.contentEquals(handle) }) {
        Log.w(TAG, "enrolled handle not in watch allowList (${request.allowList.size} entries)"); return null
    }

    val privateKey = KeyFactory.getInstance("EC")
        .generatePrivate(PKCS8EncodedKeySpec(Base64.decode(privB64, Base64.NO_WRAP)))

    // local, monotonically increasing signature counter (stock reads it from atft.h server-side)
    val counter = prefs.getLong("$account/wearP256Counter", 0L) + 1L
    prefs.edit().putLong("$account/wearP256Counter", counter).commit()

    val rpIdHash = MessageDigest.getInstance("SHA-256").digest("google.com".toByteArray(Charsets.UTF_8))
    // flags: UP (0x01) + UV (0x04). The watch's GetAssertion requests uv=true; the user already
    // verified via the account-confirm dialog, so assert User Verified or Google rejects the assertion.
    val authData = ByteBuffer.allocate(37).order(ByteOrder.BIG_ENDIAN)
        .put(rpIdHash).put(0x05.toByte()).putInt(counter.toInt()).array()

    val signature = Signature.getInstance("SHA256withECDSA").run {
        initSign(privateKey); update(authData); update(request.clientDataHash); sign()
    }
    Log.i(TAG, "signed wear account assertion for $account (counter=$counter, sig=${signature.size}B, handle=${handle.size}B)")
    return AuthenticatorGetAssertionResponse(
        PublicKeyCredentialDescriptor("public-key", handle, null),
        authData, signature,
        PublicKeyCredentialUserEntity(account.toByteArray(Charsets.UTF_8), "", null, ""),
        1,
    )
}
