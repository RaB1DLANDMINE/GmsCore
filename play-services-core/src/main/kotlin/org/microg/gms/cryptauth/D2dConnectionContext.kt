package org.microg.gms.cryptauth

import java.io.ByteArrayOutputStream

/**
 * D2D v1 connection context (ported from jppi/jppk). After Ukey2, each app message is wrapped in a
 * sequence-numbered DeviceToDeviceMessage (jpps) and SecureMessage-signcrypted with HMAC_SHA256 +
 * AES_256_CBC under the direction's key, carrying a GcmMetadata (jpqg: type=DEVICE_TO_DEVICE_MESSAGE,
 * version=1) as authenticated public metadata. Sequence numbers increment per direction, start at 1.
 */
class D2dConnectionContext(private val encodeKey: ByteArray, private val decodeKey: ByteArray) {
    private var encodeSeq = 0
    private var decodeSeq = 0

    companion object {
        private const val TYPE_DEVICE_TO_DEVICE_MESSAGE = 13 // jpql.DEVICE_TO_DEVICE_MESSAGE(14) stored as q-1
    }

    fun encode(message: ByteArray): ByteArray {
        encodeSeq++
        val inner = ByteArrayOutputStream().apply {
            Pb.writeBytes(this, 1, message)
            Pb.writeVarint(this, 2, encodeSeq.toLong())
        }.toByteArray()
        val metadata = ByteArrayOutputStream().apply {
            Pb.writeVarint(this, 1, TYPE_DEVICE_TO_DEVICE_MESSAGE.toLong())
            Pb.writeVarint(this, 2, 1)
        }.toByteArray()
        return CryptAuthSecureMessage.signCryptSymmetric(encodeKey, inner, metadata)
    }

    fun decode(secureMessage: ByteArray): ByteArray {
        val parsed = CryptAuthSecureMessage.verifyDecryptSymmetric(secureMessage, decodeKey)
        val meta = parsed.publicMetadata?.let { Pb.parse(it) }
        require(meta != null && Pb.varint(meta, 1) == TYPE_DEVICE_TO_DEVICE_MESSAGE.toLong()) { "wrong D2D message type" }
        val inner = Pb.parse(parsed.body)
        val seq = Pb.varint(inner, 2) ?: error("no sequence number")
        require(seq == (decodeSeq + 1).toLong()) { "bad sequence $seq, expected ${decodeSeq + 1}" }
        decodeSeq = seq.toInt()
        return Pb.bytes(inner, 1) ?: ByteArray(0)
    }
}

/** minimal protobuf wire reader/writer (varint + length-delimited only), shared across the D2D port. */
object Pb {
    class F(val num: Int, val wire: Int, val longVal: Long, val bytes: ByteArray?)

    fun parse(buf: ByteArray): List<F> {
        val out = ArrayList<F>()
        var i = 0
        while (i < buf.size) {
            val tag = readVarint(buf, i); i = tag.second
            val num = (tag.first ushr 3).toInt(); val wire = (tag.first and 7).toInt()
            when (wire) {
                0 -> { val v = readVarint(buf, i); out.add(F(num, 0, v.first, null)); i = v.second }
                2 -> {
                    val len = readVarint(buf, i); i = len.second
                    val n = len.first.toInt()
                    out.add(F(num, 2, 0, buf.copyOfRange(i, i + n))); i += n
                }
                1 -> { i += 8 } // fixed64 (unused)
                5 -> { i += 4 } // fixed32 (unused)
                else -> error("bad wire $wire")
            }
        }
        return out
    }

    fun varint(fields: List<F>, num: Int): Long? = fields.firstOrNull { it.num == num && it.wire == 0 }?.longVal
    fun bytes(fields: List<F>, num: Int): ByteArray? = fields.firstOrNull { it.num == num && it.wire == 2 }?.bytes

    private fun readVarint(buf: ByteArray, start: Int): Pair<Long, Int> {
        var i = start; var shift = 0; var result = 0L
        while (true) {
            val b = buf[i].toInt() and 0xff; i++
            result = result or ((b and 0x7f).toLong() shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        return result to i
    }

    fun writeVarint(out: ByteArrayOutputStream, field: Int, value: Long) {
        writeRawVarint(out, (field.toLong() shl 3)) // wire 0
        writeRawVarint(out, value)
    }

    fun writeBytes(out: ByteArrayOutputStream, field: Int, bytes: ByteArray) {
        writeRawVarint(out, (field.toLong() shl 3) or 2) // wire 2
        writeRawVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeRawVarint(out: ByteArrayOutputStream, v0: Long) {
        var v = v0
        while (true) {
            val b = (v and 0x7f).toInt()
            v = v ushr 7
            if (v != 0L) out.write(b or 0x80) else { out.write(b); break }
        }
    }
}
