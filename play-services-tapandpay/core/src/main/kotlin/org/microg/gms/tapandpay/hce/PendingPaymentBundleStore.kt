/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.hce

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted, profile-local holding area for a newly issued MCBP bundle.
 *
 * A pending bundle is never an active payment credential. The HCE service must not read this
 * store until a payment applet validates and installs the bundle and its single-use keys.
 * The Android Keystore key and no-backup file are both scoped to the Android user/profile.
 */
internal class PendingPaymentBundleStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))

    /** No generated toString: the opaque fields contain payment secrets. */
    class Bundle(
        val accountName: String,
        val androidId: Long,
        val paymentBundle: ByteArray,
        val bundleHandle: ByteArray,
        val tokenizationState: ByteArray,
        val activationRequired: Boolean
    )

    /** Fail before token issuance if profile-local Keystore storage is unavailable. */
    fun prepare() { key() }

    @Synchronized
    fun save(bundle: Bundle) {
        require(bundle.accountName.isNotBlank())
        require(bundle.androidId != 0L)
        require(bundle.paymentBundle.isNotEmpty() && bundle.paymentBundle.size <= MAX_FIELD_SIZE)
        require(bundle.bundleHandle.size <= MAX_FIELD_SIZE)
        require(bundle.tokenizationState.size <= MAX_FIELD_SIZE)

        val plain = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { output ->
                output.writeInt(FORMAT_VERSION)
                output.writeUTF(bundle.accountName)
                output.writeLong(bundle.androidId)
                output.writeField(bundle.paymentBundle)
                output.writeField(bundle.bundleHandle)
                output.writeField(bundle.tokenizationState)
                output.writeBoolean(bundle.activationRequired)
            }
            buffer.toByteArray()
        }
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val encrypted = try { cipher.doFinal(plain) } finally { plain.fill(0) }
        val output = file.startWrite()
        try {
            DataOutputStream(output).apply {
                writeInt(MAGIC)
                write(cipher.iv)
                writeInt(encrypted.size)
                write(encrypted)
                flush()
            }
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    /** Returns null only when no bundle exists; corrupt or undecryptable data is an error. */
    @Synchronized
    fun load(accountName: String, androidId: Long): Bundle? {
        val input = try { file.openRead() } catch (_: FileNotFoundException) { return null }
        val ciphertext = DataInputStream(input).use { data ->
            if (data.readInt() != MAGIC) throw IOException("Invalid pending bundle format")
            val iv = ByteArray(IV_SIZE).also(data::readFully)
            val size = data.readInt()
            if (size !in 16..MAX_CIPHERTEXT_SIZE) throw IOException("Invalid pending bundle length")
            Triple(iv, ByteArray(size).also(data::readFully), data.read())
        }
        if (ciphertext.third != -1) throw IOException("Unexpected pending bundle data")
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, ciphertext.first))
        }
        val plain = cipher.doFinal(ciphertext.second)
        return try {
            DataInputStream(ByteArrayInputStream(plain)).use { data ->
                if (data.readInt() != FORMAT_VERSION) throw IOException("Unknown pending bundle version")
                val storedAccount = data.readUTF()
                val storedId = data.readLong()
                val bundle = Bundle(storedAccount, storedId, data.readField(), data.readField(),
                    data.readField(), data.readBoolean())
                if (data.read() != -1) throw IOException("Unexpected pending bundle fields")
                if (storedAccount != accountName || storedId != androidId)
                    throw IOException("Pending bundle belongs to another account or device")
                bundle
            }
        } finally {
            plain.fill(0)
        }
    }

    @Synchronized
    fun clear() = file.delete()

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        return generator.generateKey()
    }

    private fun DataOutputStream.writeField(bytes: ByteArray) {
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readField(): ByteArray {
        val size = readInt()
        if (size !in 0..MAX_FIELD_SIZE) throw IOException("Invalid pending bundle field length")
        return ByteArray(size).also(::readFully)
    }

    private companion object {
        const val FILE_NAME = "tapandpay-pending-mcbp.bin"
        const val KEY_ALIAS = "microg.tapandpay.pending-mcbp.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val FORMAT_VERSION = 1
        const val MAGIC = 0x50544250 // PTBP
        const val IV_SIZE = 12
        const val MAX_FIELD_SIZE = 1024 * 1024
        const val MAX_CIPHERTEXT_SIZE = 3 * MAX_FIELD_SIZE + 4096
    }
}
