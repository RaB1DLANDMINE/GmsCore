/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.backend

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.telephony.TelephonyManager
import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import org.microg.gms.tapandpay.backend.proto.SyncValuablesResponse
import org.microg.gms.tapandpay.backend.proto.SyncedValuable
import org.microg.gms.tapandpay.backend.proto.ValuableDataItem
import org.microg.gms.tapandpay.backend.proto.ValuableDataItems
import com.squareup.wire.FieldEncoding
import com.squareup.wire.ProtoReader
import okio.Buffer
import okio.ByteString

/**
 * Wallet passes for IPayService.getValuables / getValuablesFromServer. Server copy comes from
 * syncvaluables, kept per account in a file so Wallet (and the watch Wallet) open instantly offline.
 */
object PassesRepository {
    private const val TAG = "GmsWalletPasses"
    private const val STATE_ABSENT = 1
    private const val STATE_PRESENT = 2

    // izve client capabilities: pass kinds we can show. not USE_ATTESTATION_SIGNAL (21), we have none to give
    private val CAPABILITIES = listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 18, 19, 20, 22, 25, 32, 34, 35)

    /** cached passes, or an empty PRESENT-less answer. never touches the network */
    fun cached(context: Context, account: Account): ByteArray {
        val file = cacheFile(context, account)
        val items = runCatching { SyncValuablesResponse.ADAPTER.decode(file.readBytes()) }.getOrNull()
        return toDataItems(items)
    }

    data class Detail(val format: Int?, val value: String?, val alternateText: String?, val title: String? = null, val subtitle: String? = null)

    /** Find a pass in a single current account's cache. Never select an arbitrary account. */
    fun details(context: Context, passId: String?, groupId: String?): List<Detail> {
        if (passId == null && groupId == null) return emptyList()
        val accounts = AccountManager.get(context).getAccountsByType("com.google")
        val matches = accounts.mapNotNull { account ->
            val entries = runCatching {
                SyncValuablesResponse.ADAPTER.decode(cacheFile(context, account).readBytes()).valuables
            }.getOrNull() ?: return@mapNotNull null
            entries.mapNotNull { detail(it, passId, groupId) }.takeIf { it.isNotEmpty() }
        }
        Log.d(TAG, "Pass detail loaded: ${matches.size == 1}")
        return matches.singleOrNull().orEmpty()
    }

    private val detailFields = mapOf(
        1 to (17 to 5), 2 to (17 to 5), 3 to (18 to 5), 4 to (15 to 4), 5 to (13 to 4),
        6 to (5 to 4), 7 to (5 to 4), 8 to (5 to 4), 10 to (5 to 4), 11 to (4 to 3), 12 to (4 to 3),
    )

    // Read each layer independently: an incompatible optional field must not hide a valid ID.
    private fun byteFields(bytes: ByteString, tags: Set<Int>): Map<Int, ByteString> = buildMap {
        val reader = ProtoReader(Buffer().write(bytes))
        reader.forEachTag { tag ->
            if (tag in tags && reader.peekFieldEncoding() == FieldEncoding.LENGTH_DELIMITED) {
                put(tag, reader.readBytes())
            } else reader.skip()
            Unit
        }
    }

    internal fun detail(entry: SyncedValuable, passId: String?, groupId: String?): Detail? {
        if (entry.action != 1 || passId == null && groupId == null) return null
        val payload = entry.valuable ?: return null
        return runCatching {
            val (kind, body) = byteFields(payload, detailFields.keys).entries.singleOrNull() ?: return null
            val (groupTag, redemptionTag) = detailFields.getValue(kind)
            val fields = byteFields(body, setOf(1, groupTag, redemptionTag))
            val group = fields[groupTag]?.let { byteFields(it, setOf(1, 3, 4)) }
            if (passId != null && passId != fields[1]?.utf8() && passId != entry.id) return null
            if (groupId != null && groupId != group?.get(1)?.utf8()) return null
            val title = group?.get(3)?.utf8()?.takeIf { it.isNotBlank() }
            val subtitle = group?.get(4)?.utf8()?.takeIf { it.isNotBlank() }
            val code = fields[redemptionTag]?.let { runCatching { readStaticBarcode(it) }.getOrNull() }
            Detail(code?.format, code?.value, code?.alternateText, title, subtitle)
        }.getOrNull()
    }

    private fun readStaticBarcode(bytes: ByteString): Detail? {
        var barcode: ByteString? = null
        var smartTap = false
        var rotating = false
        val redemption = ProtoReader(Buffer().write(bytes))
        redemption.forEachTag { tag ->
            when {
                tag == 13 -> { rotating = true; redemption.skip() }
                tag == 2 && redemption.peekFieldEncoding() == FieldEncoding.LENGTH_DELIMITED -> barcode = redemption.readBytes()
                tag == 10 && redemption.peekFieldEncoding() == FieldEncoding.VARINT -> smartTap = redemption.readVarint32() != 0
                else -> redemption.skip()
            }
        }
        if (rotating) return null
        val reader = ProtoReader(Buffer().write(barcode ?: return null))
        var format: Int? = null
        var value: String? = null
        var alternateText: String? = null
        reader.forEachTag { tag ->
            val encoding = reader.peekFieldEncoding()
            when {
                tag == 1 && encoding == FieldEncoding.VARINT -> format = reader.readVarint32()
                tag == 2 && encoding == FieldEncoding.LENGTH_DELIMITED -> value = reader.readString()
                tag == 3 && encoding == FieldEncoding.LENGTH_DELIMITED -> alternateText = reader.readString()
                else -> reader.skip()
            }
        }
        return if (smartTap && format == 11) null else Detail(format, value, alternateText)
    }

    /** network sync, refreshes the cache. call off the main thread; throws on failure (cache left alone) */
    @Synchronized
    fun sync(context: Context, account: Account, callingPackage: String?): ByteArray {
        val client = WalletBackendClient(context, account, UUID.randomUUID().toString(), callingPackage)
        val response = client.syncValuables(CAPABILITIES, country(context))
        val kept = response.copy(valuables = response.valuables.filter { it.valuable != null && it.valuable.size > 0 })
        val file = cacheFile(context, account)
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(kept.encode())
        tmp.renameTo(file)
        Log.d(TAG, "synced ${kept.valuables.size} passes (server sent ${response.valuables.size} entries)")
        return toDataItems(kept)
    }

    private fun toDataItems(response: SyncValuablesResponse?): ByteArray {
        val items = response?.valuables.orEmpty().mapNotNull { v -> v.valuable?.let { ValuableDataItem(valuable = it) } }
        return ValuableDataItems(items = items, state = if (items.isEmpty()) STATE_ABSENT else STATE_PRESENT).encode()
    }

    private fun cacheFile(context: Context, account: Account): File {
        // name hashed, account emails don't belong in file names
        val digest = MessageDigest.getInstance("SHA-256").digest(account.name.toByteArray())
        val key = digest.take(12).joinToString("") { "%02x".format(it) }
        return File(File(context.filesDir, "wallet-passes"), "$key.pb")
    }

    // gms sends gservices device_country; sim/network country is the closest thing we have
    private fun country(context: Context): String {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        return listOf(tm?.simCountryIso, tm?.networkCountryIso, Locale.getDefault().country)
            .firstOrNull { !it.isNullOrBlank() }?.lowercase(Locale.ROOT) ?: "us"
    }
}
