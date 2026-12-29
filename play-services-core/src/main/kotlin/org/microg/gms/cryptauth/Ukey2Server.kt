package org.microg.gms.cryptauth

import android.util.Log
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/**
 * Ukey2 handshake, server role (ported from jpqp): the watch is the Ukey2 client. It sends ClientInit
 * with a SHA-512 commitment to its ClientFinished; we reply ServerInit (our ephemeral P256 pubkey),
 * then verify ClientFinished against the commitment and run ECDH to derive the D2D channel keys.
 * Only the P256_SHA512 cipher (wire 100) + next protocol AES_256_CBC-HMAC_SHA256 are supported.
 */
class Ukey2Server {
    private val keyPair: KeyPair = Ec.generateP256()
    private var commitment: ByteArray? = null
    private var clientInitBytes: ByteArray? = null   // g
    private var serverInitBytes: ByteArray? = null   // h

    companion object {
        private const val TAG = "GmsDirectTransfer"
        private const val TYPE_CLIENT_INIT = 2
        private const val TYPE_SERVER_INIT = 3
        private const val TYPE_CLIENT_FINISH = 4
        private const val CIPHER_P256_SHA512 = 100
        private const val NEXT_PROTOCOL = "AES_256_CBC-HMAC_SHA256"
        // jppl.a — fixed salt for the client/server key split
        private val JPPL_SALT = byteArrayOf(-126, -86, 85, -96, -45, -105, -8, -125, 70, -54, 28, -18, -115, 57, 9, -71, 95, 19, -6, 125, -21, 29, 74, -77, -125, 118, -72, 37, 109, -88, 85, 16)
    }

    /** parse the watch's ClientInit; stash the commitment + raw bytes (g). */
    fun handleClientInit(msg: ByteArray) {
        val m = Pb.parse(msg)
        require(Pb.varint(m, 1) == TYPE_CLIENT_INIT.toLong()) { "not a ClientInit" }
        val data = Pb.bytes(m, 2) ?: error("ClientInit: no data")
        val ci = Pb.parse(data)
        require(Pb.varint(ci, 1) == 1L) { "ClientInit version" }
        // field 3 is repeated CipherCommitment; take the P256_SHA512 one
        var commit: ByteArray? = null
        for (f in ci) if (f.num == 3 && f.bytes != null) {
            val cc = Pb.parse(f.bytes)
            if (Pb.varint(cc, 1) == CIPHER_P256_SHA512.toLong()) commit = Pb.bytes(cc, 2)
        }
        commitment = commit ?: error("no P256_SHA512 commitment")
        clientInitBytes = msg
        Log.i(TAG, "ukey2: parsed ClientInit, commitment ${commitment!!.size}B")
    }

    /** build ServerInit (our ephemeral pubkey); returns the Ukey2Message bytes to frame+send (h). */
    fun buildServerInit(): ByteArray {
        val random = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val serverInit = ByteArrayOutputStream().apply {
            Pb.writeVarint(this, 1, 1)                                   // version
            Pb.writeBytes(this, 2, random)                              // random
            Pb.writeVarint(this, 3, CIPHER_P256_SHA512.toLong())        // handshake_cipher
            Pb.writeBytes(this, 4, Ec.encodeGenericPublicKey(keyPair.public as ECPublicKey)) // public_key
        }.toByteArray()
        val msg = ByteArrayOutputStream().apply {
            Pb.writeVarint(this, 1, TYPE_SERVER_INIT.toLong())
            Pb.writeBytes(this, 2, serverInit)
        }.toByteArray()
        serverInitBytes = msg
        return msg
    }

    /** verify ClientFinished against the commitment, run ECDH, return the live D2D channel. */
    fun handleClientFinished(msg: ByteArray): D2dConnectionContext {
        val sha512 = MessageDigest.getInstance("SHA-512").digest(msg)
        require(MessageDigest.isEqual(sha512, commitment)) { "commitment mismatch" }
        val m = Pb.parse(msg)
        require(Pb.varint(m, 1) == TYPE_CLIENT_FINISH.toLong()) { "not a ClientFinished" }
        val data = Pb.bytes(m, 2) ?: error("ClientFinished: no data")
        val peerPubBytes = Pb.bytes(Pb.parse(data), 1) ?: error("ClientFinished: no public key")
        val peerPub = Ec.decodeGenericPublicKey(peerPubBytes)

        val dhSecret = Ec.ecdhSha256(keyPair.private, peerPub)           // jppz.a
        val gh = (clientInitBytes!! + serverInitBytes!!)
        val next = CryptAuthSecureMessage.smHkdf(dhSecret, "UKEY2 v1 next".toByteArray(), gh, 32)
        val clientKey = CryptAuthSecureMessage.smHkdf(next, JPPL_SALT, "client".toByteArray(), 32)
        val serverKey = CryptAuthSecureMessage.smHkdf(next, JPPL_SALT, "server".toByteArray(), 32)
        Log.i(TAG, "ukey2: handshake complete, D2D channel keys derived")
        // server encodes with serverKey, decodes with clientKey
        return D2dConnectionContext(encodeKey = serverKey, decodeKey = clientKey)
    }

    /** EC + GenericPublicKey helpers (jprk/jpqc/jppz), kept here so the transport can reuse them. */
    object Ec {
        fun generateP256(): KeyPair =
            KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        fun ecdhSha256(priv: PrivateKey, pub: ECPublicKey): ByteArray {
            val ka = KeyAgreement.getInstance("ECDH")
            ka.init(priv); ka.doPhase(pub, true)
            return MessageDigest.getInstance("SHA-256").digest(ka.generateSecret())
        }

        fun encodeGenericPublicKey(key: ECPublicKey): ByteArray {
            val ec = ByteArrayOutputStream().apply {
                Pb.writeBytes(this, 1, key.w.affineX.toByteArray())
                Pb.writeBytes(this, 2, key.w.affineY.toByteArray())
            }.toByteArray()
            return ByteArrayOutputStream().apply {
                Pb.writeVarint(this, 1, 1)   // EC_P256
                Pb.writeBytes(this, 2, ec)
            }.toByteArray()
        }

        fun decodeGenericPublicKey(bytes: ByteArray): ECPublicKey {
            val ec = Pb.bytes(Pb.parse(bytes), 2) ?: error("GenericPublicKey: no ec point")
            val pt = Pb.parse(ec)
            val x = BigInteger(1, Pb.bytes(pt, 1) ?: error("no x"))
            val y = BigInteger(1, Pb.bytes(pt, 2) ?: error("no y"))
            val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
                .getParameterSpec(ECParameterSpec::class.java)
            return KeyFactory.getInstance("EC")
                .generatePublic(ECPublicKeySpec(ECPoint(x, y), params)) as ECPublicKey
        }
    }
}
