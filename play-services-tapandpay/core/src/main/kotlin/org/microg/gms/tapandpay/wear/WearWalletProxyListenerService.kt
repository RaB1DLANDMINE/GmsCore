/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.wear

import android.accounts.AccountManager
import android.os.RemoteException
import android.provider.Settings
import android.util.Log
import com.google.android.gms.wearable.WearableListenerService
import com.google.android.gms.wearable.internal.IRpcResponseCallback
import com.google.android.gms.wearable.internal.MessageEventParcelable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okio.ByteString.Companion.toByteString
import org.microg.gms.checkin.LastCheckinInfo
import org.microg.gms.tapandpay.WalletStateStore
import org.microg.gms.tapandpay.backend.WalletAttestation
import org.microg.gms.tapandpay.backend.WalletBackendClient
import org.microg.gms.tapandpay.backend.WalletBackendException
import org.microg.gms.tapandpay.hce.McbpBundleInspector
import org.microg.gms.tapandpay.hce.PendingPaymentBundleStore
import org.microg.gms.tapandpay.wear.proto.WatchWalletCheckEligibilityReply
import org.microg.gms.tapandpay.wear.proto.WatchWalletOperationReply
import org.microg.gms.tapandpay.wear.proto.WatchWalletTokenizeReply
import org.microg.gms.tapandpay.wear.proto.WatchWalletRequest
import org.microg.gms.tapandpay.wear.proto.WatchWalletResponse

/** The virtual watch's read-only Wear Wallet eligibility endpoint. */
class WearWalletProxyListenerService : WearableListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onRequestReceived(request: MessageEventParcelable, callback: IRpcResponseCallback) {
        if (request.path != PATH ||
            Settings.Secure.getString(contentResolver, "petal_wear_role") != "watch") {
            reply(callback, null)
            return
        }
        scope.launch {
            var phase = "request"
            try {
                val message = WatchWalletRequest.ADAPTER.decode(request.data ?: byteArrayOf())
                val operation = message.operation ?: throw IllegalArgumentException("Missing Wallet operation")
                val accountName = operation.account_name?.takeIf(String::isNotBlank)
                    ?: throw IllegalArgumentException("Missing watch account")
                val account = AccountManager.get(this@WearWalletProxyListenerService)
                    .getAccountsByType("com.google").firstOrNull { it.name == accountName }
                    ?: throw IllegalArgumentException("Account is not present in watch profile")
                val sessionId = operation.session_id?.takeIf(String::isNotBlank)
                    ?: throw IllegalArgumentException("Missing Wallet session")
                if (operation.get_google_terms == true) {
                    phase = "get Google Pay terms"
                    val terms = WalletBackendClient(this@WearWalletProxyListenerService, account,
                        sessionId, callingPackage = "com.google.android.gms").getTerms()
                    reply(callback, WatchWalletResponse(operation = WatchWalletOperationReply(
                        google_terms = terms)).encode())
                    return@launch
                }
                operation.tokenize_card?.let { args ->
                    if (args.bundle_type != "mcbp_bundle")
                        throw IllegalArgumentException("Unsupported payment bundle")
                    val tokenRequest = args.request
                        ?: throw IllegalArgumentException("Missing tokenization request")
                    val card = tokenRequest.card
                        ?: throw IllegalArgumentException("Missing card reference")
                    val cardId = card.instrument_id?.takeIf(String::isNotBlank)
                        ?: throw IllegalArgumentException("Missing card identifier")
                    val receipt = tokenRequest.eligibility_receipt?.takeIf { it.size > 0 }
                        ?: throw IllegalArgumentException("Missing eligibility receipt")
                    val store = WalletStateStore(this@WearWalletProxyListenerService)
                    store.use {
                        if (it.pendingCard(account)?.instrumentId == cardId)
                            throw IllegalStateException("Card is already pending on this watch")
                    }
                    val vault = PendingPaymentBundleStore(this@WearWalletProxyListenerService)
                    phase = "prepare storage"
                    vault.prepare()
                    val client = WalletBackendClient(this@WearWalletProxyListenerService, account,
                        sessionId, callingPackage = "com.google.android.gms")
                    phase = "get nonce"
                    Log.i(TAG, "watch tokenization: get nonce")
                    val nonce = client.getNonce()
                    phase = "attestation"
                    Log.i(TAG, "watch tokenization: attestation")
                    val attestation = WalletAttestation.attest(this@WearWalletProxyListenerService,
                        nonce)
                    phase = "tokenize card"
                    Log.i(TAG, "watch tokenization: tokenize card")
                    val response = client.tokenizeCard(card, receipt, attestation)
                    if (response.status == 2 || response.status == 3) {
                        if (response.payment_bundle?.delivery_option == 2) {
                            phase = "decode bundle"
                            val inspected = McbpBundleInspector.inspectInitial(response)
                            val androidId = LastCheckinInfo.read(this@WearWalletProxyListenerService).androidId
                            phase = "store bundle"
                            vault.save(PendingPaymentBundleStore.Bundle(account.name, androidId,
                                McbpBundleInspector.decodeIncludedPayload(response),
                                response.bundle_handle?.toByteArray() ?: byteArrayOf(),
                                response.tokenization_state?.toByteArray() ?: byteArrayOf(),
                                response.status == 3))
                            WalletStateStore(this@WearWalletProxyListenerService).use {
                                it.savePendingCard(account, cardId,
                                    args.display_name?.takeIf(String::isNotBlank) ?: "Mastercard",
                                    response.status == 3)
                            }
                            Log.i(TAG, "stored pending MCBP bundle: records=${inspected.profileRecordCount}, " +
                                "credentials=${inspected.credentialCount}")
                        } else {
                            Log.i(TAG, "token issued with deferred bundle delivery")
                        }
                    }
                    val result = WatchWalletResponse(operation = WatchWalletOperationReply(
                        tokenize_card = WatchWalletTokenizeReply(response = response)))
                    reply(callback, result.encode())
                    return@launch
                }
                val acceptedTerms = operation.check_eligibility?.accepted_google_terms
                    ?: throw IllegalArgumentException("Google Pay terms were not accepted")
                val args = operation.check_eligibility?.request
                    ?: throw IllegalArgumentException("Unsupported Wallet operation")
                val cardId = args.card?.instrument_id.orEmpty()
                if (args.callback_data == null && cardId.isBlank())
                    throw IllegalArgumentException("Missing card reference")
                val client = WalletBackendClient(this@WearWalletProxyListenerService, account,
                    sessionId, callingPackage = "com.google.android.gms")
                phase = "accept Google Pay terms"
                client.acceptTerms(acceptedTerms)
                phase = "check eligibility"
                val response = client.checkEligibility(args.callback_data, cardId, args.entry_point ?: 22,
                        args.client_type ?: 1)
                val result = WatchWalletResponse(operation = WatchWalletOperationReply(
                    check_eligibility = WatchWalletCheckEligibilityReply(response = response)))
                reply(callback, result.encode())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = when (e) {
                    is WalletBackendException -> e.safeDiagnostic()
                    is java.io.IOException -> e.message?.substringBefore('\n')?.take(100)
                        ?: "I/O error"
                    else -> e.javaClass.simpleName
                }
                Log.w(TAG, "watch $phase failed: $reason")
                val result = WatchWalletResponse(operation = WatchWalletOperationReply(
                    error = "$phase: $reason".toByteArray(Charsets.UTF_8).toByteString()))
                reply(callback, result.encode())
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun reply(callback: IRpcResponseCallback, data: ByteArray?) {
        try {
            callback.onRpcResponse(data != null, data)
        } catch (e: RemoteException) {
            Log.w(TAG, "phone disconnected before Wallet reply", e)
        }
    }

    private companion object {
        const val TAG = "GmsWearWalletWatch"
        const val PATH = "/tapandpay/proxy/v2"
    }

}
