package org.microg.gms.cryptauth

import android.content.Context
import android.util.Base64
import android.util.Log
import com.google.android.gms.droidguard.DroidGuardClient
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.gcm.GcmConstants
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

private const val TAG = "CryptAuthFidoEnroll"
private const val KEY_NAME = "fido:software_optional_uv"
private const val PREFS = "cryptauth_fido_autoenroll"
// chef.b(packageName) for com.google.android.gms: "android:apk-key-hash:" + base64url-nopad(SHA256(cert)).
// Use the real GMS signing-cert hash so the cisn key material matches what stock registers.
private const val GMS_APK_KEY_HASH_ORIGIN = "android:apk-key-hash:8P1sW0EPJcslw7UzRsiXL64w-O50Ed-RBICtay1g24M"

private val WEAR_FIDO_KEY_NAMES = listOf(
    "fido:android_software_key",
    "fido:android_software_key_cable_lk",
    "fido:android_software_key_cable_irk",
)

/** Read-only mirror of giwv.g(account, true), the enrollment request used by SmartDevice. */
suspend fun Context.probeWearFidoSync(accountName: String): String = withContext(Dispatchers.IO) {
    val checkin = LastCheckinInfo.read(this@probeWearFidoSync)
    if (checkin.androidId == 0L) return@withContext "FAIL: no checkin Android ID"
    val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val instanceSlot = "$accountName/instanceId"
    val instanceId = prefs.getString(instanceSlot, null) ?: generateAppId().also {
        if (!prefs.edit().putString(instanceSlot, it).commit()) {
            return@withContext "FAIL: could not persist CryptAuth instance ID"
        }
    }
    val instanceToken = registerForCryptAuth(checkin, instanceId)
        .getString(GcmConstants.EXTRA_REGISTRATION_ID)
        ?: return@withContext "FAIL: no CryptAuth instance token"
    val authToken = authenticateForCryptAuth(accountName)
        ?: return@withContext "FAIL: no CryptAuth OAuth token"

    fun hashHex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val deviceIdBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        .putLong(checkin.androidId).array()
    val dgData = mapOf(
        "instanceId" to hashHex(instanceId.toByteArray(Charsets.UTF_8)),
        "deviceId" to hashHex(deviceIdBytes),
    )
    val dgResponse = try {
        Tasks.await(DroidGuardClient.getResults(this@probeWearFidoSync, "cryptauth_synckeys_request", dgData))
    } catch (e: Exception) {
        return@withContext "FAIL: syncKeys DroidGuard: ${e.javaClass.simpleName}: ${e.message}"
    }
    val requests = org.json.JSONArray().apply {
        WEAR_FIDO_KEY_NAMES.forEach { keyName ->
            put(jsonObjectOf("keyName" to keyName, "keyHandles" to org.json.JSONArray()))
        }
    }
    val sync = try {
        cryptAuthSyncKeys(
            authToken, instanceId, instanceToken, checkin.androidId, requests,
            invocationReason = "FAST_PERIODIC", droidGuardResponse = dgResponse,
        )
    } catch (e: Exception) {
        return@withContext "FAIL: wear FIDO syncKeys: ${e.javaClass.simpleName}: ${e.message}"
    } ?: return@withContext "FAIL: wear FIDO syncKeys returned no response"
    val directives = sync.optJSONArray("syncSingleKeyResponses")
        ?: return@withContext "FAIL: syncKeys omitted key directives"
    if (directives.length() != WEAR_FIDO_KEY_NAMES.size) {
        return@withContext "FAIL: expected ${WEAR_FIDO_KEY_NAMES.size} directives, got ${directives.length()}"
    }
    WEAR_FIDO_KEY_NAMES.forEachIndexed { index, keyName ->
        val directive = directives.optJSONObject(index)
        Log.i(TAG, "wear key=$keyName creation=${directive?.optString("keyCreation")} " +
            "type=${directive?.optString("keyType")} actions=${directive?.optJSONArray("keyActions")} " +
            "storage=${directive?.optString("keyStorageLevel")}")
    }
    "Wear FIDO sync complete: ${directives.length()} key directives; no enrollment attempted"
}

/**
 * Enroll the three Wear second-device-auth FIDO keys (fido:android_software_key + 2 cable keys)
 * via gate-1's proven syncKeys + enrollKeys machinery. The P256 key is the credential the watch
 * assertion signs with; the two RAW256 cable keys are DH-derived like authzen. Persists the P256
 * keypair + cable key material for the assertion path.
 */
suspend fun Context.probeWearFidoEnroll(accountName: String): String = withContext(Dispatchers.IO) {
    val checkin = LastCheckinInfo.read(this@probeWearFidoEnroll)
    if (checkin.androidId == 0L) return@withContext "FAIL: no checkin Android ID"
    val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val instanceSlot = "$accountName/instanceId"
    val instanceId = prefs.getString(instanceSlot, null) ?: generateAppId().also {
        if (!prefs.edit().putString(instanceSlot, it).commit()) return@withContext "FAIL: could not persist CryptAuth instance ID"
    }
    val instanceToken = registerForCryptAuth(checkin, instanceId).getString(GcmConstants.EXTRA_REGISTRATION_ID)
        ?: return@withContext "FAIL: no CryptAuth instance token"
    val authToken = authenticateForCryptAuth(accountName) ?: return@withContext "FAIL: no CryptAuth OAuth token"

    fun hashHex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val deviceIdBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(checkin.androidId).array()
    val dgData = mapOf(
        "instanceId" to hashHex(instanceId.toByteArray(Charsets.UTF_8)),
        "deviceId" to hashHex(deviceIdBytes),
    )
    val dgResponse = try {
        Tasks.await(DroidGuardClient.getResults(this@probeWearFidoEnroll, "cryptauth_synckeys_request", dgData))
    } catch (e: Exception) {
        return@withContext "FAIL: syncKeys DroidGuard: ${e.javaClass.simpleName}: ${e.message}"
    }

    val requests = org.json.JSONArray().apply {
        listOf(WEAR_FIDO_P256, WEAR_FIDO_CABLE_LK, WEAR_FIDO_CABLE_IRK).forEach {
            put(jsonObjectOf("keyName" to it, "keyHandles" to org.json.JSONArray()))
        }
    }
    val sync = try {
        cryptAuthSyncKeys(authToken, instanceId, instanceToken, checkin.androidId, requests,
            invocationReason = "INITIALIZATION", droidGuardResponse = dgResponse)
    } catch (e: Exception) {
        return@withContext "FAIL: wear syncKeys: ${e.javaClass.simpleName}: ${e.message}"
    } ?: return@withContext "FAIL: wear syncKeys returned null"

    val session = sync.optString(CRYPTAUTH_FIELD_SESSION_ID).takeIf { it.isNotEmpty() }
        ?: return@withContext "FAIL: syncKeys gave no session id"
    val serverEph = sync.optString("serverEphemeralDh")
    if (serverEph.isEmpty()) return@withContext "FAIL: syncKeys gave no serverEphemeralDh"
    Log.i(TAG, "wear enroll: session ok, serverEphemeralDh ${serverEph.length}B; enrolling 3 keys")

    val (enroll, keys) = try {
        this@probeWearFidoEnroll.cryptAuthEnrollWearFidoKeysFull(authToken, session, serverEph)
    } catch (e: Exception) {
        return@withContext "FAIL: wear enrollKeys: ${e.javaClass.simpleName}: ${e.message}"
    }
    if (enroll == null || !enroll.has("enrollSingleKeyResponses")) return@withContext "ENROLL UNCLEAR: $enroll"

    prefs.edit()
        .putString("$accountName/wearP256Private", Base64.encodeToString(keys.p256.private.encoded, Base64.NO_WRAP))
        .putString("$accountName/wearP256Public", Base64.encodeToString(keys.p256.public.encoded, Base64.NO_WRAP))
        .putString("$accountName/wearP256Handle", Base64.encodeToString(keys.p256Handle, Base64.NO_WRAP))
        .putString("$accountName/wearCableLk", Base64.encodeToString(keys.lkMaterial, Base64.NO_WRAP))
        .putString("$accountName/wearCableIrk", Base64.encodeToString(keys.irkMaterial, Base64.NO_WRAP))
        .putBoolean("$accountName/wearFidoEnrolled", true)
        .commit()
    val responses = enroll.optJSONArray("enrollSingleKeyResponses")
    "ENROLLED Wear FIDO: ${responses?.length()} key responses (P256 + 2 cable) for $accountName"
}

/**
 * Probe the stock FidoEnrollmentUtils (chev) path: CryptAuth RegisterForCustomKeyOperation,
 * which syncs and enrolls a custom key. The earlier EnrollFidoCredential gRPC probe belonged
 * to GetGooglePasskeyForExport (apll), a separate QuickStart export path.
 */
suspend fun Context.probeFidoEnroll(accountName: String): String = withContext(Dispatchers.IO) {
    val checkin = LastCheckinInfo.read(this@probeFidoEnroll)
    if (checkin.androidId == 0L) return@withContext "FAIL: no checkin Android ID"
    val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun slot(name: String) = "$accountName/$name"
    val instanceId = prefs.getString(slot("instanceId"), null) ?: generateAppId().also {
        if (!prefs.edit().putString(slot("instanceId"), it).commit()) {
            return@withContext "FAIL: could not persist CryptAuth instance ID"
        }
    }
    val instanceToken = registerForCryptAuth(checkin, instanceId)
        .getString(GcmConstants.EXTRA_REGISTRATION_ID)
        ?: return@withContext "FAIL: no CryptAuth instance token"
    val authToken = authenticateForCryptAuth(accountName)
        ?: return@withContext "FAIL: no CryptAuth OAuth token"

    fun decode(name: String) = prefs.getString(slot(name), null)?.let { Base64.decode(it, Base64.NO_WRAP) }
    if (prefs.getBoolean(slot("enrolled"), false)) {
        return@withContext "ALREADY ENROLLED $KEY_NAME for $accountName"
    }
    val storedPrivate = decode("private")
    val storedPublic = decode("public")
    val randomId = decode("randomId")
    val keyPair: KeyPair
    val localId: ByteArray
    if (storedPrivate != null && storedPublic != null && randomId?.size == 32) {
        val factory = KeyFactory.getInstance("EC")
        keyPair = KeyPair(
            factory.generatePublic(X509EncodedKeySpec(storedPublic)),
            factory.generatePrivate(PKCS8EncodedKeySpec(storedPrivate)),
        )
        localId = randomId
    } else {
        keyPair = generateDeviceKeyPair()
        localId = ByteArray(32).also { SecureRandom().nextBytes(it) }
        // Keep the private key before sending any enrollment request. A successful server response
        // must not leave a credential whose private half has already been discarded.
        val saved = prefs.edit()
            .putString(slot("private"), Base64.encodeToString(keyPair.private.encoded, Base64.NO_WRAP))
            .putString(slot("public"), Base64.encodeToString(keyPair.public.encoded, Base64.NO_WRAP))
            .putString(slot("randomId"), Base64.encodeToString(localId, Base64.NO_WRAP))
            .commit()
        if (!saved) return@withContext "FAIL: could not persist FIDO private key"
    }

    val publicKey = keyPair.public as ECPublicKey
    // chpl.b: SHA256(rpId || X.509 public key). For a 65-byte software credential,
    // chpl.c passes the entire credential ID as the CryptAuth custom key handle.
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update("google.com".toByteArray(Charsets.UTF_8))
    val handle = digest.digest(publicKey.encoded)
    val credentialId = byteArrayOf(2) + localId + handle
    // Stock atkp adds this snapshot to ClientAppMetadata for the FIDO autoenrollment
    // sync flow (the flag defaults to enabled). Guava HashFunction.hashLong uses
    // little-endian bytes; the stock hash function itself still needs verification.
    fun hashHex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val deviceIdBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        .putLong(checkin.androidId).array()
    val dgData = mapOf(
        "instanceId" to hashHex(instanceId.toByteArray(Charsets.UTF_8)),
        "deviceId" to hashHex(deviceIdBytes),
    )
    val dgResponse = try {
        Tasks.await(DroidGuardClient.getResults(this@probeFidoEnroll, "cryptauth_synckeys_request", dgData))
    } catch (e: Exception) {
        return@withContext "FAIL: syncKeys DroidGuard: ${e.javaClass.simpleName}: ${e.message}"
    }
    Log.i(TAG, "syncKeys DroidGuard response length=${dgResponse.length}")
    val sync = cryptAuthSyncKeys(
        authToken, instanceId, instanceToken, checkin.androidId,
        jsonArrayOf(jsonObjectOf(
            "keyName" to KEY_NAME,
            "keyHandles" to org.json.JSONArray(), // stock agzm has zero existing handles
        )),
        invocationReason = "INITIALIZATION",
        droidGuardResponse = dgResponse,
    ) ?: return@withContext "FAIL: syncKeys returned no response"
    val directive = sync.optJSONArray("syncSingleKeyResponses")?.optJSONObject(0)
    Log.i(TAG, "custom key directive: $directive")
    val session = sync.optString(CRYPTAUTH_FIELD_SESSION_ID)
    if (session.isEmpty()) return@withContext "FAIL: syncKeys omitted session ID"

    // chev: the CUSTOM key's keyMaterial is a serialized cisn proto, NOT raw COSE:
    //   {1 bytes: SHA256(rpId), 2 int64: 1, 3 string: "android:apk-key-hash:<gms>", [4 bytes: cable CBOR]}
    // newKeyHandle = the 65-byte credential ID (chpl.c). Custom keys carry no keyProof (agzm).
    // Field 4 (CableCredentialData) is optional — stock wraps it in a try/catch and proceeds without it.
    val rpIdHash = MessageDigest.getInstance("SHA-256").digest("google.com".toByteArray(Charsets.UTF_8))
    val keyMaterial = ByteArrayOutputStream().apply {
        protoBytes(1, rpIdHash)
        write(0x10); write(0x01)                                         // field 2 (int64) = 1
        protoBytes(3, GMS_APK_KEY_HASH_ORIGIN.toByteArray(Charsets.UTF_8))
    }.toByteArray()
    Log.i(TAG, "custom key: handle=${credentialId.size}B material(cisn)=${keyMaterial.size}B")
    // Enroll via the proven JSON v1:enrollKeys transport (gate 1 worked as JSON; the $rpc protobuf did not).
    val enroll = try {
        cryptAuthEnrollCustomKeyJson(authToken, session, KEY_NAME, credentialId, keyMaterial)
    } catch (e: Exception) {
        return@withContext "FAIL: custom key enrollKeys JSON: ${e.message}"
    } ?: return@withContext "FAIL: custom key enrollKeys returned null"
    if (!enroll.has("enrollSingleKeyResponses")) {
        return@withContext "ENROLL UNCLEAR (cisn material): $enroll"
    }
    if (!prefs.edit().putBoolean(slot("enrolled"), true).commit()) {
        return@withContext "ENROLLED but failed to record local enrollment state"
    }
    "ENROLLED custom $KEY_NAME (cisn material ${keyMaterial.size}B, handle ${credentialId.size}B) for $accountName"
}

private fun ByteArrayOutputStream.protoVarint(value: Int) {
    var remaining = value
    do {
        val next = remaining and 0x7f
        remaining = remaining ushr 7
        write(if (remaining == 0) next else next or 0x80)
    } while (remaining != 0)
}

private fun ByteArrayOutputStream.protoBytes(field: Int, value: ByteArray) {
    protoVarint((field shl 3) or 2)
    protoVarint(value.size)
    write(value)
}

private fun countProtoFieldOne(data: ByteArray): Int {
    var index = 0
    var count = 0
    fun readVarint(): Int {
        var result = 0
        for (shift in 0..28 step 7) {
            require(index < data.size) { "truncated varint" }
            val byte = data[index++].toInt() and 0xff
            result = result or ((byte and 0x7f) shl shift)
            if (byte and 0x80 == 0) return result
        }
        error("oversized varint")
    }
    while (index < data.size) {
        val tag = readVarint()
        require((tag and 7) == 2) { "unexpected wire type" }
        val length = readVarint()
        require(length >= 0 && length <= data.size - index) { "invalid field length" }
        if (tag ushr 3 == 1) count++
        index += length
    }
    return count
}

private fun encodeCoseEs256(publicKey: ECPublicKey): ByteArray {
    fun coordinate(value: BigInteger): ByteArray = value.toByteArray().let {
        if (it.size >= 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it
    }
    return ByteArrayOutputStream().apply {
        write(0xa5) // map(5)
        write(1); write(2) // kty EC2
        write(3); write(0x26) // alg ES256 (-7)
        write(0x20); write(1) // curve P-256
        write(0x21); write(0x58); write(32); write(coordinate(publicKey.w.affineX))
        write(0x22); write(0x58); write(32); write(coordinate(publicKey.w.affineY))
    }.toByteArray()
}
