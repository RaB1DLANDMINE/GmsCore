package org.microg.gms.cryptauth

import android.content.Context
import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Persists the CryptAuth keys microG enrolls for an account, so the enrolled device_key actually
 * belongs to the device (the probe threw it away). Keyed per account. device_key = P256 keypair
 * ("PublicKey" bundle), authzen = 32-byte symmetric key ("authzen" bundle) used to encrypt the
 * account-transfer assertion. Handles are the server-visible key handles.
 */
class CryptAuthKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences("cryptauth_keys", Context.MODE_PRIVATE)

    data class DeviceKeys(
        val keyPair: KeyPair,
        val deviceKeyHandle: ByteArray,
        val authzenKey: ByteArray,
        val authzenHandle: ByteArray,
    )

    fun get(account: String): DeviceKeys? {
        val pub = prefs.getString(key(account, "pub"), null) ?: return null
        val priv = prefs.getString(key(account, "priv"), null) ?: return null
        val dkh = prefs.getString(key(account, "dkh"), null) ?: return null
        val az = prefs.getString(key(account, "authzen"), null) ?: return null
        val azh = prefs.getString(key(account, "authzenh"), null) ?: return null
        val kf = KeyFactory.getInstance("EC")
        val keyPair = KeyPair(
            kf.generatePublic(X509EncodedKeySpec(dec(pub))),
            kf.generatePrivate(PKCS8EncodedKeySpec(dec(priv))),
        )
        return DeviceKeys(keyPair, dec(dkh), dec(az), dec(azh))
    }

    fun put(account: String, keys: DeviceKeys) {
        prefs.edit()
            .putString(key(account, "pub"), enc(keys.keyPair.public.encoded))
            .putString(key(account, "priv"), enc(keys.keyPair.private.encoded))
            .putString(key(account, "dkh"), enc(keys.deviceKeyHandle))
            .putString(key(account, "authzen"), enc(keys.authzenKey))
            .putString(key(account, "authzenh"), enc(keys.authzenHandle))
            .apply()
    }

    private fun key(account: String, field: String) = "$account/$field"
    private fun enc(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun dec(s: String) = Base64.decode(s, Base64.NO_WRAP)
}
