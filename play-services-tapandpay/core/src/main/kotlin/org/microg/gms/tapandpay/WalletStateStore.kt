/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.android.gms.tapandpay.firstparty.AccountInfo
import org.microg.gms.checkin.LastCheckinInfo

/** SQLite, rather than SharedPreferences: the Binder and :ui process share this state. */
class WalletStateStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "tapandpay-setup.db", null, 2) {
    private val context = context.applicationContext
    private val accounts = AccountManager.get(context.applicationContext)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE settings (name TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL("CREATE TABLE wallets (account TEXT PRIMARY KEY, android_id INTEGER NOT NULL, wallet_id TEXT NOT NULL)")
        createPendingCards(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createPendingCards(db)
    }

    private fun createPendingCards(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE pending_cards (account TEXT NOT NULL, android_id INTEGER NOT NULL, " +
            "instrument_id TEXT NOT NULL, label TEXT NOT NULL, activation_required INTEGER NOT NULL)")
    }

    /** Display metadata only. The payment bundle and keys live in PendingPaymentBundleStore. */
    class PendingCard(val instrumentId: String, val label: String, val activationRequired: Boolean)

    fun pendingCard(account: Account): PendingCard? {
        val androidId = LastCheckinInfo.read(context).androidId
        if (androidId == 0L) return null
        return readableDatabase.query("pending_cards",
            arrayOf("instrument_id", "label", "activation_required"),
            "account=? AND android_id=?", arrayOf(account.name, androidId.toString()),
            null, null, null).use {
            if (it.moveToFirst()) PendingCard(it.getString(0), it.getString(1), it.getInt(2) != 0)
            else null
        }
    }

    fun savePendingCard(account: Account, instrumentId: String, label: String, activationRequired: Boolean) {
        require(instrumentId.isNotBlank())
        val androidId = LastCheckinInfo.read(context).androidId
        require(androidId != 0L)
        writableDatabase.beginTransaction()
        try {
            // The protected bundle store currently holds one pending token per profile.
            writableDatabase.delete("pending_cards", null, null)
            writableDatabase.insertOrThrow("pending_cards", null, ContentValues().apply {
                put("account", account.name)
                put("android_id", androidId)
                put("instrument_id", instrumentId)
                put("label", label.take(80))
                put("activation_required", if (activationRequired) 1 else 0)
            })
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    fun googleAccounts(): List<Account> = accounts.getAccountsByType("com.google").toList()

    fun activeAccount(): Account? {
        val name = readableDatabase.query("settings", arrayOf("value"), "name=?", arrayOf("active_account"), null, null, null).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        googleAccounts().firstOrNull { it.name == name }?.let { return it }
        // petal 2-in-1 watch profile: a real watch gets the phone's wallet account at setup. here the only
        // google account in the watch is the one the user copied over from the phone, so that's the one
        if (name == null && isPetalWatch()) return googleAccounts().singleOrNull()
        return null
    }

    private fun isPetalWatch(): Boolean = runCatching {
        android.provider.Settings.Secure.getString(context.contentResolver, "petal_wear_role") == "watch"
    }.getOrDefault(false)

    fun selectAccount(name: String): Boolean {
        if (googleAccounts().none { it.name == name }) return false
        writableDatabase.insertWithOnConflict("settings", null, ContentValues().apply {
            put("name", "active_account")
            put("value", name)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        return true
    }

    fun accountInfo(): AccountInfo? = activeAccount()?.let { account ->
        // Never substitute the email address for a GAIA ID.
        val id = accounts.getUserData(account, "GoogleUserId")?.takeIf { it.isNotBlank() }
        AccountInfo(id, account.name, 1)
    }

    fun walletId(account: Account): String? = readableDatabase.query(
        "wallets", arrayOf("wallet_id"), "account=? AND android_id=?",
        arrayOf(account.name, LastCheckinInfo.read(context).androidId.toString()), null, null, null
    ).use { if (it.moveToFirst()) it.getString(0).takeIf(String::isNotBlank) else null }

    fun saveWalletId(account: Account, walletId: String) {
        require(walletId.isNotBlank())
        val androidId = LastCheckinInfo.read(context).androidId
        require(androidId != 0L)
        writableDatabase.insertWithOnConflict("wallets", null, ContentValues().apply {
            put("account", account.name)
            put("android_id", androidId)
            put("wallet_id", walletId)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
