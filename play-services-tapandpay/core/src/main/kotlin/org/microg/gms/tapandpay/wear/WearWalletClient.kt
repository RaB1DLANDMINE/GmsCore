/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.wear

import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.google.android.gms.wearable.internal.RpcResponse
import com.google.android.gms.wearable.internal.IWearableService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.microg.gms.tapandpay.wear.proto.WatchWalletRequest
import org.microg.gms.tapandpay.wear.proto.WatchWalletResponse
import org.microg.gms.tapandpay.wear.proto.WatchWalletStateQuery
import org.microg.gms.tapandpay.wear.proto.WatchWalletOperationRequest
import org.microg.gms.tapandpay.wear.proto.WatchWalletCheckEligibilityArgs
import org.microg.gms.tapandpay.wear.proto.WatchWalletTokenizeArgs
import org.microg.gms.tapandpay.wear.proto.WatchListActivationMethodsArgs
import org.microg.gms.tapandpay.wear.proto.WatchActivationMethod
import org.microg.gms.tapandpay.wear.proto.WatchTokenReference
import org.microg.gms.tapandpay.wear.proto.WatchSelectActivationArgs
import org.microg.gms.tapandpay.wear.proto.WatchSubmitActivationCodeArgs
import org.microg.gms.tapandpay.wear.proto.WatchActivationCodeRequest
import org.microg.gms.tapandpay.backend.proto.CardReference
import org.microg.gms.tapandpay.backend.proto.CheckEligibilityRequest
import org.microg.gms.tapandpay.backend.proto.CheckEligibilityResponse
import org.microg.gms.tapandpay.backend.proto.TokenizeCardRequest
import org.microg.gms.tapandpay.backend.proto.TokenizeCardResponse
import org.microg.gms.tapandpay.backend.proto.TermsResponse
import okio.ByteString
import org.microg.gms.wearable.BaseWearableCallbacks
import org.microg.gms.wearable.WalletWearableRpcService
import java.io.IOException

/** Reads the target watch's Wallet state before any card provisioning request is allowed. */
internal class WearWalletClient(private val context: Context) {
    data class WatchState(val cardCount: Int, val accountMatches: Boolean, val androidId: Long?)

    suspend fun readState(accountName: String, watchNodeId: String): WatchState {
        val parsed = send(watchNodeId, WatchWalletRequest(state = WatchWalletStateQuery(account_name = accountName)))
        val state = parsed.state ?: throw IOException("Watch did not return Wallet state")
        Log.i("GmsWearWalletState", "watch reply: cards=${state.cards.size} " +
            "rootAccountPresent=${!parsed.active_account.isNullOrEmpty()} " +
            "stateAccountPresent=${!state.active_account.isNullOrEmpty()} " +
            "watchIdPresent=${parsed.watch_android_id != null && parsed.watch_android_id != 0L}")
        return WatchState(state.cards.size,
            parsed.active_account == accountName || state.active_account == accountName,
            parsed.watch_android_id?.takeIf { it != 0L })
    }

    /** Fetch the Google Pay terms in the watch profile before asking for agreement. */
    suspend fun getGoogleTerms(accountName: String, watchNodeId: String, sessionId: String): TermsResponse {
        val parsed = send(watchNodeId, WatchWalletRequest(operation = WatchWalletOperationRequest(
            account_name = accountName, session_id = sessionId, get_google_terms = true)))
        val operation = parsed.operation ?: throw IOException("Watch did not return Google Pay terms")
        operation.error?.let { throw IOException("Watch terms: ${it.utf8().take(100)}") }
        return operation.google_terms ?: throw IOException("Watch did not return Google Pay terms")
    }

    /** Accept the terms the user reviewed, then check eligibility in the watch profile. */
    suspend fun checkEligibility(accountName: String, watchNodeId: String, sessionId: String,
                                 callbackData: ByteString?, instrumentId: String,
                                 acceptedGoogleTerms: TermsResponse): CheckEligibilityResponse {
        val request = CheckEligibilityRequest(
            card = if (callbackData == null) CardReference(instrument_id = instrumentId) else null,
            callback_data = callbackData,
            new_card = false,
            session_id = sessionId,
            client_type = 1,
            supported_tsps = SUPPORTED_TSPS,
            supported_bundles = SUPPORTED_BUNDLES,
            capabilities = listOf(2, 3),
            calling_package = "com.google.android.gms",
            entry_point = 22,
            tokenization_method = 1
        )
        val parsed = send(watchNodeId, WatchWalletRequest(operation = WatchWalletOperationRequest(
            account_name = accountName, session_id = sessionId,
            check_eligibility = WatchWalletCheckEligibilityArgs(request = request,
                accepted_google_terms = acceptedGoogleTerms))), 90_000)
        val operation = parsed.operation ?: throw IOException("Watch did not return Wallet operation result")
        operation.error?.let { throw IOException("Watch eligibility: ${it.utf8().take(180)}") }
        return operation.check_eligibility?.response ?: throw IOException("Watch did not return card eligibility")
    }

    /** Mutating: stock Wallet on the watch creates and stores the payment token. Call only after consent. */
    suspend fun tokenizeCard(accountName: String, watchNodeId: String, sessionId: String,
                             eligibility: CheckEligibilityResponse, instrumentId: String,
                             displayName: String): TokenizeCardResponse {
        if (eligibility.bundle_type != 2) throw IOException("Watch returned an unsupported payment bundle")
        val receipt = eligibility.eligibility_receipt?.takeIf { it.size > 0 }
            ?: throw IOException("Watch eligibility receipt is missing")
        val request = TokenizeCardRequest(
            card = eligibility.card ?: CardReference(instrument_id = instrumentId),
            eligibility_receipt = receipt,
            session_id = sessionId,
            cardholder_name = "",
            calling_package = "com.google.android.gms",
            entry_point = 1
        )
        val parsed = send(watchNodeId, WatchWalletRequest(operation = WatchWalletOperationRequest(
            account_name = accountName, session_id = sessionId,
            tokenize_card = WatchWalletTokenizeArgs(request = request, bundle_type = "mcbp_bundle",
                display_name = displayName.take(80)))), 170_000)
        val operation = parsed.operation ?: throw IOException("Watch did not return tokenization result")
        operation.error?.let { throw IOException("Watch tokenization: ${it.utf8().take(180)}") }
        return operation.tokenize_card?.response ?: throw IOException("Watch did not return card tokenization")
    }

    /** Read-only: issuer activation methods for a token that is already on the watch. */
    suspend fun listActivationMethods(accountName: String, watchNodeId: String, sessionId: String,
                                      tokenId: String): List<WatchActivationMethod> {
        if (tokenId.isBlank()) throw IOException("Watch card token ID is missing")
        val parsed = send(watchNodeId, WatchWalletRequest(operation = WatchWalletOperationRequest(
            account_name = accountName, session_id = sessionId,
            list_activation_methods = WatchListActivationMethodsArgs(
                token_id = tokenId, tokenization_method = 1))))
        val operation = parsed.operation ?: throw IOException("Watch did not return activation methods")
        return operation.list_activation_methods?.methods?.methods
            ?: throw IOException("Watch did not return issuer activation choices")
    }

    /** Mutating: ask the issuer to start the verification method the user selected. */
    suspend fun selectActivationMethod(accountName: String, watchNodeId: String, sessionId: String,
                                       tokenId: String, method: WatchActivationMethod): Int {
        val parsed = send(watchNodeId, WatchWalletRequest(operation = WatchWalletOperationRequest(
            account_name = accountName, session_id = sessionId,
            select_activation_method = WatchSelectActivationArgs(method = method,
                token_id = tokenId, tokenization_method = 1))))
        val operation = parsed.operation ?: throw IOException("Watch did not return method selection")
        if (operation.error != null) throw IOException("Watch rejected the activation method")
        return operation.selected_activation_method?.type
            ?: throw IOException("Watch did not confirm the activation method")
    }

    /** Mutating: submit a user-entered issuer code to the watch's tokenization service. */
    suspend fun submitActivationCode(accountName: String, watchNodeId: String, sessionId: String,
                                     token: WatchTokenReference, method: WatchActivationMethod,
                                     code: String): Boolean {
        if (code.isBlank()) throw IOException("Verification code is empty")
        val card = CardReference(instrument_id = token.token_id,
            field2 = token.token_handle)
        val parsed = send(watchNodeId, WatchWalletRequest(operation = WatchWalletOperationRequest(
            account_name = accountName, session_id = sessionId,
            submit_activation_code = WatchSubmitActivationCodeArgs(
                request = WatchActivationCodeRequest(card = card, code = code,
                    session_id = sessionId, tokenization_method = 1),
                method_id = method.method_id))))
        val operation = parsed.operation ?: throw IOException("Watch did not return code result")
        if (operation.error != null) throw IOException("Watch rejected the verification code")
        return operation.submitted_activation_code?.accepted
            ?: throw IOException("Watch did not confirm verification")
    }

    private suspend fun send(watchNodeId: String, request: WatchWalletRequest,
                             timeoutMs: Long = 35_000): WatchWalletResponse = withContext(Dispatchers.IO) {
        if (watchNodeId.isBlank()) throw IOException("Watch identity was not supplied")
        val service = CompletableDeferred<IWearableService>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service.complete(IWearableService.Stub.asInterface(binder))
            }

            override fun onServiceDisconnected(name: ComponentName) {
                service.completeExceptionally(IOException("Wearable service disconnected"))
            }
        }
        if (!context.bindService(Intent(context, WalletWearableRpcService::class.java), connection,
                Context.BIND_AUTO_CREATE)) throw IOException("Wearable service is unavailable")
        try {
            withTimeout(timeoutMs) { sendFromService(service.await(), request, watchNodeId) }
        } finally {
            context.unbindService(connection)
        }
    }

    private suspend fun sendFromService(service: IWearableService, request: WatchWalletRequest,
                                        watchNodeId: String): WatchWalletResponse {
        val reply = CompletableDeferred<RpcResponse>()
        service.sendRequest(object : BaseWearableCallbacks() {
                override fun onRpcResponse(response: RpcResponse) {
                    reply.complete(response)
                }
            }, watchNodeId, PATH, request.encode())
        val response = reply.await()
        if (response.statusCode != 0 || response.data == null) {
            throw IOException("Watch Wallet request failed (${response.statusCode})")
        }
        return WatchWalletResponse.ADAPTER.decode(response.data)
    }

    private companion object {
        const val PATH = "/tapandpay/proxy/v2"
        val SUPPORTED_TSPS = listOf(3, 4, 5, 7, 9, 8, 11, 10, 19, 17, 18, 22, 24, 23)
        val SUPPORTED_BUNDLES = listOf(1, 2, 3, 12, 7, 25, 8, 9, 18, 22, 24, 31, 23, 30)
    }
}
