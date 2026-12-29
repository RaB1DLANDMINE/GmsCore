package org.microg.gms.cryptauth

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * SecureMessage v1 (SignCrypt + its inverse), ported from the stock dump (jprl/jprm/jprj). Two users:
 *  - Wear account-transfer assertion: asymmetric sign (ECDSA_P256_SHA256) + AES_256_CBC to the authzen
 *    key (keys differ -> signVsEnc, binds sha256(header||aad)[:20] into the ciphertext). See [signCryptAsymmetric].
 *  - D2D connection channel after Ukey2: symmetric HMAC_SHA256 + AES_256_CBC, one key for both
 *    (signVsEnc off). See [signCryptSymmetric]/[verifyDecryptSymmetric].
 *
 * The "SecureMessage" HKDF variant [smHkdf] is also reused by the Ukey2 key schedule.
 */
object CryptAuthSecureMessage {
    private val SM_SALT = sha256("SecureMessage".toByteArray())  // jprj.a / jprj.n
    const val SIG_HMAC_SHA256 = 1
    const val SIG_ECDSA_P256_SHA256 = 2
    const val ENC_AES_256_CBC = 2
    private const val AES_TRANSFORM = "AES/CBC/PKCS5Padding"

    data class Blob(val headerAndBody: ByteArray, val secureMessage: ByteArray)
    data class Parsed(val publicMetadata: ByteArray?, val body: ByteArray)

    // --- asymmetric SignCrypt (CryptAuth assertion): ECDSA sign, AES enc to a different key ---
    fun signCryptAsymmetric(
        signKey: PrivateKey, encKey: ByteArray, plaintext: ByteArray,
        verificationKeyId: ByteArray? = null, publicMetadata: ByteArray? = null, associatedData: ByteArray? = null,
    ): Blob {
        val iv = randomIv()
        val header = buildHeader(SIG_ECDSA_P256_SHA256, iv, verificationKeyId, null, publicMetadata, associatedData?.size)
        val toEnc = concat(trunc20(sha256(concat(header, associatedData ?: ByteArray(0)))), plaintext) // signVsEnc path
        val body = aesEncrypt(encKey, iv, toEnc)
        val hb = encodeHeaderAndBody(header, body)
        val sig = ecdsaSign(signKey, hb)
        return Blob(hb, encodeSecureMessage(hb, sig))
    }

    // backwards-compat name used by the self-test
    fun signCrypt(signKey: PrivateKey, encKey: ByteArray, plaintext: ByteArray,
                  verificationKeyId: ByteArray? = null, publicMetadata: ByteArray? = null) =
        signCryptAsymmetric(signKey, encKey, plaintext, verificationKeyId, publicMetadata)

    fun verifyDecrypt(secureMessage: ByteArray, verifyKey: PublicKey, encKey: ByteArray): ByteArray {
        val (hb, sig) = decodeSecureMessage(secureMessage)
        require(ecdsaVerify(verifyKey, hb, sig)) { "bad signature" }
        val (header, body) = decodeHeaderAndBody(hb)
        val dec = aesDecrypt(encKey, field(header, 5) ?: error("no iv"), body)
        return dec.copyOfRange(20, dec.size)
    }

    // --- symmetric SignCrypt (D2D channel): HMAC sign + AES enc with the same key, no hash prefix ---
    fun signCryptSymmetric(key: ByteArray, plaintext: ByteArray, publicMetadata: ByteArray?): ByteArray {
        val iv = randomIv()
        val header = buildHeader(SIG_HMAC_SHA256, iv, null, null, publicMetadata, null)
        val body = aesEncrypt(key, iv, plaintext)
        val hb = encodeHeaderAndBody(header, body)
        val sig = hmacSign(key, hb)
        return encodeSecureMessage(hb, sig)
    }

    fun verifyDecryptSymmetric(secureMessage: ByteArray, key: ByteArray): Parsed {
        val (hb, sig) = decodeSecureMessage(secureMessage)
        require(constantTimeEquals(hmacSign(key, hb), sig)) { "bad HMAC" }
        val (header, body) = decodeHeaderAndBody(hb)
        val plain = aesDecrypt(key, field(header, 5) ?: error("no iv"), body)
        return Parsed(field(header, 6), plain)
    }

    // --- the "SecureMessage" HKDF variant (jprj.k/p/q): prk=HMAC(salt-as-key, ikm); T1=HMAC(prk, info||0x01) ---
    fun smHkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int): ByteArray {
        val realSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(realSalt, "AES")); doFinal(ikm) }
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk, "AES")) }
        val out = ByteArrayOutputStream()
        var i = 1
        var prev = ByteArray(0)
        while (out.size() < len) {
            mac.reset()
            if (i > 1) mac.update(prev)
            mac.update(info)
            prev = mac.doFinal(byteArrayOf(i.toByte()))
            out.write(prev)
            i++
        }
        return out.toByteArray().copyOf(len)
    }

    private fun deriveKey(keyMaterial: ByteArray, purpose: String) =
        smHkdf(keyMaterial, SM_SALT, purpose.toByteArray(), 32)

    private fun aesEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val k = SecretKeySpec(deriveKey(key, "ENC:$ENC_AES_256_CBC"), "AES")
        return Cipher.getInstance(AES_TRANSFORM).run { init(Cipher.ENCRYPT_MODE, k, IvParameterSpec(iv)); doFinal(data) }
    }
    private fun aesDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val k = SecretKeySpec(deriveKey(key, "ENC:$ENC_AES_256_CBC"), "AES")
        return Cipher.getInstance(AES_TRANSFORM).run { init(Cipher.DECRYPT_MODE, k, IvParameterSpec(iv)); doFinal(data) }
    }
    private fun hmacSign(key: ByteArray, msg: ByteArray): ByteArray {
        val k = SecretKeySpec(deriveKey(key, "SIG:$SIG_HMAC_SHA256"), "HmacSHA256")
        return Mac.getInstance("HmacSHA256").run { init(k); doFinal(msg) }
    }
    private fun ecdsaSign(key: PrivateKey, msg: ByteArray) =
        Signature.getInstance("SHA256withECDSA").run { initSign(key); update(SM_SALT); update(msg); sign() }
    private fun ecdsaVerify(key: PublicKey, msg: ByteArray, sig: ByteArray) =
        Signature.getInstance("SHA256withECDSA").run { initVerify(key); update(SM_SALT); update(msg); verify(sig) }

    // Header: sig=1, enc=2, verification_key_id=3, decryption_key_id=4, iv=5, public_metadata=6, aad_len=7
    private fun buildHeader(sig: Int, iv: ByteArray, verKeyId: ByteArray?, decKeyId: ByteArray?, meta: ByteArray?, aadLen: Int?) =
        ByteArrayOutputStream().apply {
            varintField(1, sig); varintField(2, ENC_AES_256_CBC)
            verKeyId?.let { lenField(3, it) }; decKeyId?.let { lenField(4, it) }
            lenField(5, iv); meta?.let { lenField(6, it) }; aadLen?.let { varintField(7, it) }
        }.toByteArray()

    private fun encodeHeaderAndBody(h: ByteArray, b: ByteArray) = ByteArrayOutputStream().apply { lenField(1, h); lenField(2, b) }.toByteArray()
    private fun encodeSecureMessage(hb: ByteArray, sig: ByteArray) = ByteArrayOutputStream().apply { lenField(1, hb); lenField(2, sig) }.toByteArray()
    private fun decodeSecureMessage(b: ByteArray) = (field(b, 1)!!) to (field(b, 2)!!)
    private fun decodeHeaderAndBody(b: ByteArray) = (field(b, 1)!!) to (field(b, 2)!!)

    private fun field(buf: ByteArray, want: Int): ByteArray? {
        var i = 0
        while (i < buf.size) {
            val tag = buf[i].toInt() and 0xff; i++
            val f = tag ushr 3
            when (tag and 7) {
                0 -> { while (buf[i].toInt() and 0x80 != 0) i++; i++ }
                2 -> {
                    var len = 0; var shift = 0
                    while (true) { val x = buf[i].toInt() and 0xff; i++; len = len or ((x and 0x7f) shl shift); if (x and 0x80 == 0) break; shift += 7 }
                    if (f == want) return buf.copyOfRange(i, i + len)
                    i += len
                }
                else -> error("wire ${tag and 7}")
            }
        }
        return null
    }

    private fun ByteArrayOutputStream.varint(v0: Int) { var v = v0; while (true) { val b = v and 0x7f; v = v ushr 7; if (v != 0) write(b or 0x80) else { write(b); break } } }
    private fun ByteArrayOutputStream.varintField(f: Int, v: Int) { write(f shl 3); varint(v) }
    private fun ByteArrayOutputStream.lenField(f: Int, b: ByteArray) { write((f shl 3) or 2); varint(b.size); write(b) }

    private fun randomIv() = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    private fun trunc20(b: ByteArray) = b.copyOf(20)
    private fun concat(a: ByteArray, b: ByteArray) = ByteArray(a.size + b.size).also { System.arraycopy(a, 0, it, 0, a.size); System.arraycopy(b, 0, it, a.size, b.size) }
    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean { if (a.size != b.size) return false; var r = 0; for (i in a.indices) r = r or (a[i].toInt() xor b[i].toInt()); return r == 0 }
}
