package org.microg.gms.cryptauth

import android.accounts.AccountManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

/**
 * Debug-only entrypoint (no real flow wires here yet):
 *   adb shell am broadcast -a org.microg.gms.cryptauth.ENROLL [-e account <email>] \
 *     -n com.google.android.gms/org.microg.gms.cryptauth.CryptAuthEnrollReceiver
 * Runs gate 1 (enroll + persist device_key + authzen) then a gate-2 SecureMessage round-trip self-test.
 * Output under tag CryptAuthEnroll.
 */
class CryptAuthEnrollReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val account = intent.getStringExtra("account")
            ?: AccountManager.get(context).getAccountsByType("com.google").firstOrNull()?.name
        if (account == null) {
            Log.w(TAG, "no google account + none given via -e account")
            return
        }
        val fidoOnly = intent.action == "org.microg.gms.cryptauth.FIDO_ENROLL"
        val wearSyncOnly = intent.action == "org.microg.gms.cryptauth.FIDO_WEAR_SYNC"
        val wearEnroll = intent.action == "org.microg.gms.cryptauth.FIDO_WEAR_ENROLL"
        val pending = goAsync()
        GlobalScope.launch {
            try {
                if (wearEnroll) {
                    Log.i(TAG, "wear-fido-enroll probe for $account ...")
                    Log.i(TAG, "wear-fido-enroll: " + context.probeWearFidoEnroll(account))
                } else if (wearSyncOnly) {
                    Log.i(TAG, "wear-fido-sync: " + context.probeWearFidoSync(account))
                } else if (fidoOnly) {
                    Log.i(TAG, "fido-enroll probe for $account ...")
                    Log.i(TAG, "fido-enroll: " + context.probeFidoEnroll(account))
                } else {
                    Log.i(TAG, "gate1: enrolling keys for $account ...")
                    Log.i(TAG, "gate1: " + context.enrollAccountKeys(account))
                    Log.i(TAG, "gate2 self-test: " + secureMessageSelfTest())
                }
            } catch (e: Throwable) {
                Log.e(TAG, "enroll blew up", e)
            } finally {
                pending.finish()
            }
        }
    }

    // prove the SignCrypt core round-trips (sign -> parse -> verify -> decrypt) with fresh keys
    private fun secureMessageSelfTest(): String = try {
        val signKp = generateDeviceKeyPair()
        val authzen = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val msg = "petal-wear-assertion-selftest".toByteArray()
        val blob = CryptAuthSecureMessage.signCrypt(
            signKey = signKp.private, encKey = authzen, plaintext = msg,
            verificationKeyId = "device_key".toByteArray(), publicMetadata = byteArrayOf(1),
        )
        val back = CryptAuthSecureMessage.verifyDecrypt(blob.secureMessage, signKp.public, authzen)
        if (back.contentEquals(msg)) "PASS (SignCrypt verify+decrypt round-trips, blob=${blob.secureMessage.size}B)"
        else "FAIL (decrypt mismatch)"
    } catch (e: Throwable) {
        "FAIL (${e.message})"
    }

    companion object {
        private const val TAG = "CryptAuthEnroll"
    }
}
