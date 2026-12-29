package org.microg.gms.cryptauth

import android.content.Context
import android.util.Base64
import android.util.Log
import com.google.android.gms.BuildConfig
import cryptauthv2.ApplicationSpecificMetadata
import cryptauthv2.ClientAppMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.microg.gms.common.Constants
import org.microg.gms.common.DeviceConfiguration
import org.microg.gms.common.Utils
import org.microg.gms.profile.Build
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToInt

private const val TAG = "CryptAuthRequests"

internal const val CRYPTAUTH_BASE_URL = "https://cryptauthenrollment.googleapis.com/"
private const val CRYPTAUTH_METHOD_SYNC_KEYS = "v1:syncKeys"
internal const val CRYPTAUTH_METHOD_ENROLL_KEYS = "v1:enrollKeys"
internal const val CRYPTAUTH_ENROLL_RPC = "https://cryptauthenrollment.googleapis.com/\$rpc/google.cryptauth.enrollment.v1.Enrollment/EnrollKeys"

private const val API_KEY = "AIzaSyAP-gfH3qvi6vgHZbSYwQ_XHqV_mXHhzIk"
internal const val CERTIFICATE = "58E1C4133F7441EC3D2C270270A14802DA47BA0E"

internal const val CRYPTAUTH_FIELD_SESSION_ID = "randomSessionId"


internal suspend fun Context.cryptAuthSyncKeys(authToken: String, instanceId: String, instanceToken: String, androidId: Long, keyRequests: JSONArray? = null, invocationReason: String = "NEW_ACCOUNT", droidGuardResponse: String? = null): JSONObject? {
    // CryptAuth sync request tells server whether or not screenlock is enabled

    val deviceConfig = DeviceConfiguration(this)
    val gcmRegistrationId = getSharedPreferences("com.google.android.gcm", Context.MODE_PRIVATE)
        .getString("regId", null)
    val clientAppMetadata = ClientAppMetadata(
        application_specific_metadata = listOf(
            ApplicationSpecificMetadata(
                gcm_registration_id = (gcmRegistrationId ?: "").toByteArray().toByteString(),
                notification_enabled = true,
                device_software_version = "%09d".format(BuildConfig.VERSION_CODE).let {
                    "${it.substring(0, 2)}.${it.substring(2, 4)}.${it.substring(4, 6)} (${BuildConfig.VERSION_CODE})"
                },
                device_software_version_code = BuildConfig.VERSION_CODE.toLong(),
                device_software_package = Constants.GMS_PACKAGE_NAME
            )
        ),
        instance_id = instanceId,
        instance_id_token = instanceToken,
        android_device_id = androidId,
        locale = Utils.getLocale(this).toString().replace("_", "-"),
        device_os_version = Build.DISPLAY ?: "",
        device_os_version_code = Build.VERSION.SDK_INT.toLong(),
        device_os_release = Build.VERSION.RELEASE ?: "",
        device_os_codename = Build.VERSION.CODENAME ?: "",
        device_display_diagonal_mils = (deviceConfig.diagonalInch * 1000).roundToInt(),
        device_model = Build.MODEL ?: "",
        device_manufacturer = Build.MANUFACTURER ?: "",
        device_type = ClientAppMetadata.DeviceType.ANDROID,
        using_secure_screenlock = isLockscreenConfigured(),
        bluetooth_radio_supported = true, // TODO actual value? doesn't seem relevant
        // bluetooth_radio_enabled = false,
        ble_radio_supported = true, // TODO: actual value? doesn't seem relevant
        mobile_data_supported = true, // TODO: actual value? doesn't seem relevant
        droid_guard_response = droidGuardResponse ?: "",
    )
        .encodeByteString()
        .base64Url()

    val jsonBody = jsonObjectOf(
        "applicationName" to Constants.GMS_PACKAGE_NAME,
        "clientVersion" to "1.0.0",
        "syncSingleKeyRequests" to (keyRequests ?: jsonArrayOf(
            jsonObjectOf(
                "keyName" to "PublicKey",
                "keyHandles" to "ZGV2aWNlX2tleQo=" // base64 for `device_key`
            )
        )),
        "clientMetadata" to jsonObjectOf(
            "invocationReason" to invocationReason
        ),
        "clientAppMetadata" to clientAppMetadata,
    )

    return cryptAuthQuery(CRYPTAUTH_BASE_URL + CRYPTAUTH_METHOD_SYNC_KEYS, authToken, jsonBody)
}

internal suspend fun Context.cryptAuthEnrollKeys(authToken: String, session: String): JSONObject? {
    val jsonBody = jsonObjectOf(
        CRYPTAUTH_FIELD_SESSION_ID to session,
        "clientEphemeralDh" to "",
        "enrollSingleKeyRequests" to JSONArray(),
    )

    return cryptAuthQuery(CRYPTAUTH_BASE_URL + CRYPTAUTH_METHOD_ENROLL_KEYS, authToken, jsonBody)
}

/** Custom FIDO key enroll via the proven JSON v1:enrollKeys transport (gate 1 worked as JSON).
 *  Custom keys (keyType CUSTOM/129) carry no keyProof and no clientEphemeralDh (agzm). */
internal suspend fun Context.cryptAuthEnrollCustomKeyJson(
    authToken: String, session: String, keyName: String, handle: ByteArray, material: ByteArray,
): JSONObject? {
    val jsonBody = jsonObjectOf(
        CRYPTAUTH_FIELD_SESSION_ID to session,
        "enrollSingleKeyRequests" to jsonArrayOf(jsonObjectOf(
            "keyName" to keyName,
            "newKeyHandle" to Base64.encodeToString(handle, Base64.NO_WRAP),
            "keyMaterial" to Base64.encodeToString(material, Base64.NO_WRAP),
        )),
    )
    return cryptAuthQuery(CRYPTAUTH_BASE_URL + CRYPTAUTH_METHOD_ENROLL_KEYS, authToken, jsonBody)
}

internal suspend fun cryptAuthEnrollKeysProto(authToken: String, body: ByteArray): Pair<Int, ByteArray> =
    withContext(Dispatchers.IO) {
        val connection = (URL(CRYPTAUTH_ENROLL_RPC).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doInput = true
            doOutput = true
            setRequestProperty("x-goog-api-key", API_KEY)
            setRequestProperty("x-android-package", Constants.GMS_PACKAGE_NAME)
            setRequestProperty("x-android-cert", CERTIFICATE)
            setRequestProperty("Authorization", "Bearer $authToken")
            setRequestProperty("Content-Type", "application/x-protobuf")
        }
        try {
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            status to (stream?.use { Utils.readStreamToEnd(it) } ?: ByteArray(0))
        } finally {
            connection.disconnect()
        }
    }

// handles/names GMS uses: agzh.c -> "device_key" (no newline) for the asymmetric "PublicKey" bundle,
// "authzen" = the symmetric bundle the account-transfer assertion is SignCrypt-encrypted to.
internal const val DEVICE_KEY_HANDLE = "device_key"
internal const val KEY_NAME_PUBLIC_KEY = "PublicKey"
internal const val KEY_NAME_AUTHZEN = "authzen"

// salts baked into the dump (ahae): proof salt + the enrollment HKDF salt
private val KEY_PROOF_SALT = "CryptAuth Key Proof".toByteArray(Charsets.UTF_8)
private val ENROLLMENT_SALT = "CryptAuth Enrollment".toByteArray(Charsets.UTF_8)

/** syncKeys request body asking the server about both the PublicKey and authzen bundles. */
internal fun enrollSyncKeyRequests(existing: CryptAuthKeyStore.DeviceKeys?): JSONArray = jsonArrayOf(
    jsonObjectOf(
        "keyName" to KEY_NAME_PUBLIC_KEY,
        "keyHandles" to Base64.encodeToString((existing?.deviceKeyHandle ?: DEVICE_KEY_HANDLE.toByteArray()), Base64.NO_WRAP)
    ),
    jsonObjectOf(
        "keyName" to KEY_NAME_AUTHZEN,
        "keyHandles" to (existing?.authzenHandle?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: "")
    )
)

/**
 * Enroll both keys the Wear account transfer needs and return (response, keysToPersist).
 * device_key = reused if already persisted (stock reuses the user key pair); authzen = fresh symmetric
 * key derived from an ephemeral ECDH with the server's ephemeral key (needed for the assertion's SignCrypt).
 */
internal suspend fun Context.cryptAuthEnrollKeysFull(
    authToken: String,
    session: String,
    serverEphemeralDhB64: String,
    existing: CryptAuthKeyStore.DeviceKeys?
): Pair<JSONObject?, CryptAuthKeyStore.DeviceKeys> = withContext(Dispatchers.IO) {
    val sessionBytes = Base64.decode(session, Base64.DEFAULT)

    // --- device_key (asymmetric): reuse persisted keypair, else make a fresh P256 one ---
    val deviceKeyPair = existing?.keyPair ?: generateDeviceKeyPair()
    val deviceKeyHandle = existing?.deviceKeyHandle ?: DEVICE_KEY_HANDLE.toByteArray()
    val deviceKeyMaterial = encodeGenericPublicKey(deviceKeyPair.public as ECPublicKey)
    val deviceKeyProof = Signature.getInstance("SHA256withECDSA").run {
        initSign(deviceKeyPair.private); update(KEY_PROOF_SALT); update(sessionBytes); sign()
    }

    // --- authzen (symmetric): always DH-derived fresh per session; the server re-derives the same
    // key from this session's ephemeral DH, so a stored key from a past session would never match ---
    val serverEph = decodeGenericPublicKey(Base64.decode(serverEphemeralDhB64, Base64.DEFAULT))
    val clientEph = generateDeviceKeyPair()
    val dhSecret = ecdhSha256(clientEph.private, serverEph) // jppz.a: ECDH then SHA-256
    val authzenKey = hkdfSha256(dhSecret, ENROLLMENT_SALT, KEY_NAME_AUTHZEN.toByteArray(), 32)
    val authzenHandle = randomAuthzenHandle()
    // symmetric proof: HMAC( HKDF(authzenKey, "CryptAuth Key Proof", "authzen", 32), session ) — ahae.a
    val authzenProofKey = hkdfSha256(authzenKey, KEY_PROOF_SALT, KEY_NAME_AUTHZEN.toByteArray(), 32)
    val authzenProof = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(authzenProofKey, "HmacSHA256")); doFinal(sessionBytes)
    }

    val jsonBody = jsonObjectOf(
        CRYPTAUTH_FIELD_SESSION_ID to session,
        "clientEphemeralDh" to Base64.encodeToString(encodeGenericPublicKey(clientEph.public as ECPublicKey), Base64.NO_WRAP),
        "enrollSingleKeyRequests" to jsonArrayOf(
            jsonObjectOf(
                "keyName" to KEY_NAME_PUBLIC_KEY,
                "newKeyHandle" to Base64.encodeToString(deviceKeyHandle, Base64.NO_WRAP),
                "keyMaterial" to Base64.encodeToString(deviceKeyMaterial, Base64.NO_WRAP),
                "keyProof" to Base64.encodeToString(deviceKeyProof, Base64.NO_WRAP),
            ),
            jsonObjectOf(
                // symmetric key: server re-derives the material from the DH, so no keyMaterial is sent
                "keyName" to KEY_NAME_AUTHZEN,
                "newKeyHandle" to Base64.encodeToString(authzenHandle, Base64.NO_WRAP),
                "keyProof" to Base64.encodeToString(authzenProof, Base64.NO_WRAP),
            ),
        ),
    )

    val resp = cryptAuthQuery(CRYPTAUTH_BASE_URL + CRYPTAUTH_METHOD_ENROLL_KEYS, authToken, jsonBody)
    resp to CryptAuthKeyStore.DeviceKeys(deviceKeyPair, deviceKeyHandle, authzenKey, authzenHandle)
}

// The three Wear second-device-auth FIDO keys (giwv.g). syncKeys reports:
//   fido:android_software_key      = P256   (asymmetric, SOFTWARE)  -> enrolls like device_key
//   fido:android_software_key_cable_lk  = RAW256 (symmetric)        -> enrolls like authzen
//   fido:android_software_key_cable_irk = RAW256 (symmetric)        -> enrolls like authzen
internal const val WEAR_FIDO_P256 = "fido:android_software_key"
internal const val WEAR_FIDO_CABLE_LK = "fido:android_software_key_cable_lk"
internal const val WEAR_FIDO_CABLE_IRK = "fido:android_software_key_cable_irk"

internal class WearFidoKeys(
    val p256: KeyPair, val p256Handle: ByteArray,
    val lkMaterial: ByteArray, val lkHandle: ByteArray,
    val irkMaterial: ByteArray, val irkHandle: ByteArray,
)

/**
 * Enroll the three Wear FIDO keys in one EnrollKeysRequest, exactly as stock agzm does:
 *  - P256 key: fresh P256, keyMaterial = GenericPublicKey, keyProof = ECDSA("CryptAuth Key Proof"||session).
 *  - the two RAW256 cable keys: symmetric, derived HKDF(ECDH-master, "CryptAuth Enrollment", keyName, 32);
 *    the server re-derives from clientEphemeralDh, so no keyMaterial is sent, only the HMAC keyProof.
 * Handles are random 32 bytes (agzh.c for a non-PublicKey, non-authzen key name).
 */
internal suspend fun Context.cryptAuthEnrollWearFidoKeysFull(
    authToken: String, session: String, serverEphemeralDhB64: String,
): Pair<JSONObject?, WearFidoKeys> = withContext(Dispatchers.IO) {
    val sessionBytes = Base64.decode(session, Base64.DEFAULT)
    val rnd = java.security.SecureRandom()
    fun handle() = ByteArray(32).also { rnd.nextBytes(it) }

    // fido:android_software_key = P256 asymmetric (device_key logic)
    val p256 = generateDeviceKeyPair()
    val p256Handle = handle()
    val p256Material = encodeGenericPublicKey(p256.public as ECPublicKey)
    val p256Proof = Signature.getInstance("SHA256withECDSA").run {
        initSign(p256.private); update(KEY_PROOF_SALT); update(sessionBytes); sign()
    }

    // one ephemeral DH for all symmetric keys; master = SHA256(ECDH(clientEph, serverEph))
    val serverEph = decodeGenericPublicKey(Base64.decode(serverEphemeralDhB64, Base64.DEFAULT))
    val clientEph = generateDeviceKeyPair()
    val master = ecdhSha256(clientEph.private, serverEph)

    fun symKey(name: String): Triple<ByteArray, ByteArray, ByteArray> {
        val material = hkdfSha256(master, ENROLLMENT_SALT, name.toByteArray(), 32)
        val proofKey = hkdfSha256(material, KEY_PROOF_SALT, name.toByteArray(), 32)
        val proof = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(proofKey, "HmacSHA256")); doFinal(sessionBytes)
        }
        return Triple(material, handle(), proof)
    }
    val (lkMat, lkHandle, lkProof) = symKey(WEAR_FIDO_CABLE_LK)
    val (irkMat, irkHandle, irkProof) = symKey(WEAR_FIDO_CABLE_IRK)

    val jsonBody = jsonObjectOf(
        CRYPTAUTH_FIELD_SESSION_ID to session,
        "clientEphemeralDh" to Base64.encodeToString(encodeGenericPublicKey(clientEph.public as ECPublicKey), Base64.NO_WRAP),
        "enrollSingleKeyRequests" to jsonArrayOf(
            jsonObjectOf(
                "keyName" to WEAR_FIDO_P256,
                "newKeyHandle" to Base64.encodeToString(p256Handle, Base64.NO_WRAP),
                "keyMaterial" to Base64.encodeToString(p256Material, Base64.NO_WRAP),
                "keyProof" to Base64.encodeToString(p256Proof, Base64.NO_WRAP),
            ),
            jsonObjectOf(
                "keyName" to WEAR_FIDO_CABLE_LK,
                "newKeyHandle" to Base64.encodeToString(lkHandle, Base64.NO_WRAP),
                "keyProof" to Base64.encodeToString(lkProof, Base64.NO_WRAP),
            ),
            jsonObjectOf(
                "keyName" to WEAR_FIDO_CABLE_IRK,
                "newKeyHandle" to Base64.encodeToString(irkHandle, Base64.NO_WRAP),
                "keyProof" to Base64.encodeToString(irkProof, Base64.NO_WRAP),
            ),
        ),
    )
    val resp = cryptAuthQuery(CRYPTAUTH_BASE_URL + CRYPTAUTH_METHOD_ENROLL_KEYS, authToken, jsonBody)
    resp to WearFidoKeys(p256, p256Handle, lkMat, lkHandle, irkMat, irkHandle)
}

internal fun generateDeviceKeyPair(): KeyPair =
    KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

// authzen handle = random 32 bytes with the top bit cleared (agzh.c for the "authzen" branch)
private fun randomAuthzenHandle(): ByteArray =
    ByteArray(32).also { java.security.SecureRandom().nextBytes(it); it[0] = (it[0].toInt() and 0x7f).toByte() }

// ECDH(priv, pub) then SHA-256 of the raw secret -> 32-byte key (jppz.a in the dump)
private fun ecdhSha256(priv: java.security.PrivateKey, pub: ECPublicKey): ByteArray {
    val ka = javax.crypto.KeyAgreement.getInstance("ECDH")
    ka.init(priv); ka.doPhase(pub, true)
    return java.security.MessageDigest.getInstance("SHA-256").digest(ka.generateSecret())
}

private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray =
    com.google.crypto.tink.subtle.Hkdf.computeHkdf("HMACSHA256", ikm, salt, info, len)

// GenericPublicKey{ type=EC_P256(1), ec_p256{ x, y } } — matches jpqc.d/jprk.c in the dump.
// x/y are raw BigInteger.toByteArray() (big-endian, keeps the sign byte), no fixed 33-pad.
private fun encodeGenericPublicKey(key: ECPublicKey): ByteArray {
    val x = key.w.affineX.toByteArray()
    val y = key.w.affineY.toByteArray()
    val ec = ByteArrayOutputStream().apply {
        writeLenField(1, x)
        writeLenField(2, y)
    }.toByteArray()
    return ByteArrayOutputStream().apply {
        writeVarintField(1, 1) // PublicKeyType.EC_P256
        writeLenField(2, ec)
    }.toByteArray()
}

// minimal GenericPublicKey decoder for the server's ephemeral DH key (EC_P256 only)
private fun decodeGenericPublicKey(bytes: ByteArray): ECPublicKey {
    var x: ByteArray? = null; var y: ByteArray? = null
    fun fields(buf: ByteArray, onField: (Int, ByteArray) -> Unit) {
        var i = 0
        while (i < buf.size) {
            val tag = buf[i].toInt() and 0xff; i++
            val field = tag ushr 3; val wire = tag and 7
            when (wire) {
                0 -> { while (buf[i].toInt() and 0x80 != 0) i++; i++ }
                2 -> {
                    var len = 0; var shift = 0
                    while (true) { val b = buf[i].toInt() and 0xff; i++; len = len or ((b and 0x7f) shl shift); if (b and 0x80 == 0) break; shift += 7 }
                    onField(field, buf.copyOfRange(i, i + len)); i += len
                }
                else -> error("unexpected wire $wire")
            }
        }
    }
    fields(bytes) { field, v -> if (field == 2) fields(v) { f, b -> if (f == 1) x = b else if (f == 2) y = b } }
    val px = java.math.BigInteger(1, x!!); val py = java.math.BigInteger(1, y!!)
    val params = java.security.AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
        .getParameterSpec(java.security.spec.ECParameterSpec::class.java)
    val spec = java.security.spec.ECPublicKeySpec(java.security.spec.ECPoint(px, py), params)
    return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
}

private fun ByteArrayOutputStream.writeVarint(value: Int) {
    var v = value
    while (true) {
        val b = v and 0x7f
        v = v ushr 7
        if (v != 0) write(b or 0x80) else { write(b); break }
    }
}

private fun ByteArrayOutputStream.writeVarintField(field: Int, value: Int) {
    write((field shl 3) or 0)
    writeVarint(value)
}

private fun ByteArrayOutputStream.writeLenField(field: Int, bytes: ByteArray) {
    write((field shl 3) or 2)
    writeVarint(bytes.size)
    write(bytes)
}

internal suspend fun Context.cryptAuthQuery(url: String, authToken: String, requestBody: JSONObject) = withContext(
    Dispatchers.IO) {
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
        setRequestMethod("POST")
        setDoInput(true)
        setDoOutput(true)
        setRequestProperty("x-goog-api-key", API_KEY)
        setRequestProperty("x-android-package", Constants.GMS_PACKAGE_NAME)
        setRequestProperty("x-android-cert", CERTIFICATE)
        setRequestProperty("Authorization", "Bearer $authToken")
        setRequestProperty("Content-Type", "application/json")
    }

    Log.d(TAG, "-- Request --\n$requestBody")
    val os = connection.outputStream
    os.write(requestBody.toString().toByteArray())
    os.close()

    if (connection.getResponseCode() != 200) {
        var error = connection.getResponseMessage()
        try {
            error = String(Utils.readStreamToEnd(connection.errorStream))
        } catch (e: IOException) {
            // Ignore
        }
        throw IOException(error)
    }

    val result = String(Utils.readStreamToEnd(connection.inputStream))
    Log.d(TAG, "-- Response --\n$result")
    try {
        JSONObject(result)

    } catch (e: Exception) {
        null
    }
}

fun <K, V> jsonObjectOf(vararg pairs: Pair<K, V>): JSONObject = JSONObject(mapOf(*pairs))
inline fun <reified T> jsonArrayOf(vararg elements: T): JSONArray = JSONArray(arrayOf(*elements))
