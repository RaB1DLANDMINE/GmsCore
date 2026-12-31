/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.tokenization

import android.accounts.Account
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ensureActive
import org.microg.gms.tapandpay.WalletStateStore
import org.microg.gms.tapandpay.backend.WalletAttestation
import org.microg.gms.tapandpay.backend.WalletAuthorizationRequired
import org.microg.gms.tapandpay.backend.WalletBackendClient
import org.microg.gms.tapandpay.backend.WalletBackendException
import org.microg.gms.tapandpay.backend.CardVerificationForm
import org.microg.gms.tapandpay.backend.CardVerificationInput
import org.microg.gms.tapandpay.backend.PaymentsVerification
import org.microg.gms.tapandpay.backend.PaymentsVerificationPage
import org.microg.gms.tapandpay.backend.PaymentsClientTokenFactory
import org.microg.gms.tapandpay.backend.VerificationInputException
import org.microg.gms.tapandpay.backend.VerificationInputField
import org.microg.gms.tapandpay.backend.BillingAddressInputException
import org.microg.gms.tapandpay.backend.proto.InstrumentActionToken
import org.microg.gms.tapandpay.backend.proto.InstrumentSubmitResponse
import org.microg.gms.tapandpay.backend.proto.PaymentsClientToken
import org.microg.gms.tapandpay.backend.proto.TermsResponse
import org.microg.gms.tapandpay.backend.proto.ListUntokenizedCardsResponse
import org.microg.gms.tapandpay.backend.proto.CardReference
import org.microg.gms.tapandpay.backend.proto.CheckEligibilityResponse
import org.microg.gms.tapandpay.backend.proto.IssuerTosContent
import org.microg.gms.tapandpay.backend.proto.SaveToPlatformResponse
import org.microg.gms.tapandpay.backend.proto.TokenizeCardResponse
import org.microg.gms.tapandpay.hce.McbpBundleInspector
import org.microg.gms.tapandpay.wear.WearWalletClient
import org.microg.gms.tapandpay.core.R
import java.io.IOException
import java.util.UUID
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * One selectable row in the saved-card list. [eligible] cards can proceed to tokenization.
 * [instrumentId] is the opaque card id kept only in memory for the tokenize request, never logged.
 */
data class WalletCardRow(val label: String, val eligible: Boolean, val instrumentId: String)

data class WalletSetupState(
    val message: String,
    val busy: Boolean = false,
    val canRegister: Boolean = false,
    val terms: TermsResponse? = null,
    val canLoadCards: Boolean = false,
    val termsAccepted: Boolean = false,
    val cards: List<WalletCardRow> = emptyList(),
    val cardsLoaded: Boolean = false,
    val selection: WalletCardSelection = WalletCardSelection.None,
    val canAddCard: Boolean = false,
    val selectorStep: WalletSelectorStep = WalletSelectorStep.SELECT_CARD,
    val initialization: InstrumentInitializationSummary? = null,
    val verificationForm: CardVerificationForm? = null,
    val verificationRevision: Int = 0,
    val attestationDone: Boolean = false,
    val tokenizationReturned: Boolean = false,
    val watchProvisionReady: Boolean = false,
    // Terms fetched from the watch profile; only the user's explicit action marks them accepted.
    val watchGoogleTerms: TermsResponse? = null,
    val watchTermsAccepted: Boolean = false,
    // A real watch with stock GMS, not our watch profile: it accepts terms and stores the card itself.
    val stockWatch: Boolean = false,
    // Issuer terms returned by checkeligibility (stock AcceptTosActivity); tokenizing waits for acceptance.
    val issuerTerms: IssuerTerms? = null,
    // True when Google offers more than one billing profile. Non-blocking: the returned
    // cards are still usable; switching profiles is an optional refinement (not implemented).
    val multipleProfiles: Boolean = false
) {
    val selectedCard: Int get() = (selection as? WalletCardSelection.Saved)?.let { saved ->
        cards.indexOfFirst { it.instrumentId == saved.instrumentId }
    } ?: -1

    val canContinue: Boolean get() = cardsLoaded && !busy && when (selection) {
        is WalletCardSelection.Saved -> cards.getOrNull(selectedCard)?.eligible == true
        WalletCardSelection.AddNew -> canAddCard
        WalletCardSelection.None -> false
    }
}

/** TOS_TITLE / TOS_URL / TOS_CONTENT / TOS_CONTENT_TYPE as passed by stock gowf → gltq.b. */
data class IssuerTerms(val title: String, val url: String?, val content: String?, val contentType: String?)

/** Retained across rotation: a registration must not be replayed by onCreate. */
class WalletSetupViewModel(application: Application) : AndroidViewModel(application) {
    private val sessionId = UUID.randomUUID().toString()
    private var checkedAccount: Account? = null
    private var authorization: Intent? = null
    // Orchestration tokens/card identifiers remain in memory, never SharedPreferences or logs.
    private var cardsResponse: ListUntokenizedCardsResponse? = null
    private var pendingCardHandoff: WalletCardHandoff? = null
    private var verificationPage: PaymentsVerificationPage? = null
    private var verificationResponse: InstrumentSubmitResponse? = null
    private var verificationRevision = 0
    // Preserve the full response (including Wire unknown fields) for the next provisioning step.
    // A returned IDV status alone is not a provisioned HCE credential.
    private var tokenizationResponse: TokenizeCardResponse? = null
    private var saveToPlatformResponse: SaveToPlatformResponse? = null
    // Set only by a completed Payments verification; consumed by tokenize + save-to-platform.
    private var verifiedCard: VerifiedCard? = null
    // checkeligibility result awaiting issuer-terms acceptance; in memory only.
    private var pendingEligibility: CheckEligibilityResponse? = null
    private var pendingWearEligibility: CheckEligibilityResponse? = null

    private class VerifiedCard(val instrumentId: String, val callbackData: ByteString?) {
        override fun toString() = "VerifiedCard(redacted)"
    }
    val state = MutableLiveData(WalletSetupState(application.getString(R.string.wallet_setup_idle)))

    private fun text(id: Int, vararg args: Any) = getApplication<Application>().getString(id, *args)

    fun takeAuthorization(): Intent? = authorization.also { authorization = null }

    fun reset() {
        if (state.value?.busy == true) return
        checkedAccount = null
        cardsResponse = null
        pendingCardHandoff = null
        verificationPage = null
        verificationResponse = null
        verifiedCard = null
        pendingEligibility = null
        pendingWearEligibility = null
        tokenizationResponse = null
        state.value = WalletSetupState(text(R.string.wallet_setup_idle))
    }

    fun check(account: Account) = runOperation(R.string.wallet_setup_checking) {
        checkedAccount = null
        cardsResponse = null
        pendingCardHandoff = null
        verificationPage = null
        verificationResponse = null
        verifiedCard = null
        pendingEligibility = null
        tokenizationResponse = null
        if (!withContext(Dispatchers.IO) { WalletStateStore(getApplication()).use { it.selectAccount(account.name) } }) {
            throw IOException(text(R.string.wallet_setup_invalid_account))
        }
        val client = WalletBackendClient(getApplication(), account, sessionId)
        val status = withContext(Dispatchers.IO) { client.checkAccount().status ?: 0 }
        // gnkw.b tests iysx.a(status) == 4, which corresponds to wire value 2.
        if (status == 2) {
            state.value = WalletSetupState(text(R.string.wallet_setup_account_blocked))
            return@runOperation
        }
        val terms = withContext(Dispatchers.IO) { client.getTerms() }
        val wallet = withContext(Dispatchers.IO) { WalletStateStore(getApplication()).use { it.walletId(account) } }
        checkedAccount = account
        state.value = WalletSetupState(
            if (wallet != null) text(R.string.wallet_setup_existing) else text(R.string.wallet_setup_checked, status),
            canRegister = wallet == null,
            terms = terms,
            canLoadCards = wallet != null
        )
    }

    fun register(account: Account) {
        if (account != checkedAccount || state.value?.canRegister != true) return
        val terms = state.value?.terms
        runOperation(R.string.wallet_setup_registering) {
            withContext(Dispatchers.IO) {
                registrationMutex.withLock {
                    WalletStateStore(getApplication()).use { store ->
                        if (store.googleAccounts().none { it == account }) throw IOException(text(R.string.wallet_setup_invalid_account))
                        if (store.walletId(account) == null) {
                            val response = WalletBackendClient(getApplication(), account, sessionId).registerWallet()
                            val walletId = response.wallet_id?.takeIf(String::isNotBlank)
                                ?: throw IOException(text(R.string.wallet_setup_empty_wallet))
                            // Commit before returning to UI, even if the activity is closed during the response.
                            store.saveWalletId(account, walletId)
                        }
                    }
                }
            }
            state.value = WalletSetupState(text(R.string.wallet_setup_registered), terms = terms, canLoadCards = true)
        }
    }

    fun loadCards(account: Account) {
        if (account != checkedAccount || state.value?.canLoadCards != true) return
        val previous = state.value!!
        runOperation(R.string.wallet_setup_loading_cards) {
            val response = withContext(Dispatchers.IO) {
                WalletBackendClient(getApplication(), account, sessionId).listUntokenizedCards()
            }
            cardsResponse = response
            pendingCardHandoff = null
            verificationPage = null
            verificationResponse = null
            verifiedCard = null
            pendingEligibility = null
        pendingEligibility = null
        verifiedCard = null
        pendingEligibility = null
            tokenizationResponse = null
            val multipleProfiles = response.show_customer_selector == true
            // Compare wire values, not the enum helper's transformed value.
            val rows = response.cards.mapIndexed { index, card ->
                WalletCardRow(
                    label = card.label?.takeIf(String::isNotBlank) ?: text(R.string.wallet_setup_saved_card, index + 1),
                    eligible = WalletCardSelector.isSelectable(card),
                    instrumentId = card.instrument_id.orEmpty()
                )
            }
            Log.d("GmsWalletSetup", "Saved cards: count=${rows.size}, eligible=${rows.count { it.eligible }}, " +
                    "multipleProfiles=$multipleProfiles")
            // The customer selector is non-blocking: the response already carries this profile's cards.
            val message = when {
                rows.isEmpty() -> text(R.string.wallet_setup_no_cards)
                else -> text(R.string.wallet_setup_cards_listed, rows.size)
            }
            state.value = previous.copy(
                message = message,
                cards = rows,
                cardsLoaded = true,
                selection = WalletCardSelector.restoreSelection(response, previous.selection),
                canAddCard = WalletCardSelector.canAdd(response),
                selectorStep = WalletSelectorStep.SELECT_CARD,
                initialization = null,
                verificationForm = null,
                tokenizationReturned = false,
                multipleProfiles = multipleProfiles
            )
        }
    }

    /**
     * Stage 3 attestation probe: fetch a server nonce and run the DroidGuard
     * `tapandpay_attestation` flow, reporting only whether a verdict was produced and its size.
     * Deliberately does NOT send the verdict anywhere and does not tokenize, so it cannot mutate
     * the payment account. It answers the one open question: can microG attest for this flow?
     */
    fun testAttestation(account: Account) {
        if (account != checkedAccount || state.value?.attestationDone == true) return
        val previous = state.value!!
        runOperation(R.string.wallet_setup_attesting) {
            val verdictLength = withContext(Dispatchers.IO) {
                // Bound the coroutine wait. Native VM execution may continue after timeout.
                withTimeout(90_000) {
                    val nonce = WalletBackendClient(getApplication(), account, sessionId).getNonce()
                    WalletAttestation.attest(getApplication(), nonce).verdict?.length ?: 0
                }
            }
            Log.d("GmsWalletSetup", "Attestation verdict produced: length=$verdictLength")
            state.value = previous.copy(message = text(R.string.wallet_setup_attested, verdictLength), attestationDone = true)
        }
    }

    /**
     * MUTATING + consent-gated: the stock TokenizeCardStep (13) then SaveToPlatformStep (27) for a
     * card whose Payments verification completed. Runs DroidGuard attestation, `tokenizecard`, then
     * `savetoplatform` with the verification's callback data. May trigger identity verification.
     */
    fun addVerifiedCard(account: Account, callingPackage: String, entryPoint: Int, clientType: Int) {
        if (account != checkedAccount) return
        val current = state.value ?: return
        if (current.tokenizationReturned || current.selectorStep != WalletSelectorStep.VERIFIED_CARD) return
        val card = verifiedCard ?: return
        runOperation(R.string.wallet_setup_checking_eligibility) {
            val client = WalletBackendClient(getApplication(), account, sessionId, callingPackage)
            val eligibility = withContext(Dispatchers.IO) {
                // Step 9 UpdateAndroidPayTos: stock re-fetches and accepts the Google Pay terms on every add.
                client.acceptTerms(client.getTerms())
                Log.d("GmsWalletSetup", "Google Pay terms accepted for this add-card flow")
                // Step 10 CheckEligibility: bundle type, receipt and the card reference to tokenize.
                client.checkEligibility(card.callbackData, card.instrumentId, entryPoint, clientType)
            }
            Log.d("GmsWalletSetup", "checkEligibility: tsp=${eligibility.tsp ?: 0}, bundle=${eligibility.bundle_type ?: 0}, " +
                "receipt=${(eligibility.eligibility_receipt?.size ?: 0) > 0}, card=${eligibility.card != null}, " +
                "issuerTos=${eligibility.issuer_tos != null || !eligibility.issuer_tos_url.isNullOrEmpty()}, " +
                "cobadged=${eligibility.cobadged != null}")
            val stop = when {
                (eligibility.tsp ?: 0) == 0 -> text(R.string.wallet_setup_card_not_supported)
                // gnhh.l: only mcbp_bundle (iylk 2) needs no device crypto; other bundles are not implemented.
                eligibility.bundle_type != 2 -> text(R.string.wallet_setup_bundle_unsupported, eligibility.bundle_type ?: 0)
                else -> null
            }
            if (stop != null) {
                state.value = current.copy(message = stop, tokenizationReturned = true)
                return@runOperation
            }
            val terms = issuerTerms(eligibility)
            if (terms != null) {
                // Step 11 ShowIssuerTos: wait for the user, as stock AcceptTosActivity does.
                pendingEligibility = eligibility
                state.value = current.copy(message = text(R.string.wallet_setup_issuer_tos_review), issuerTerms = terms)
                return@runOperation
            }
            state.value = current.copy(message = tokenize(client, card, eligibility), tokenizationReturned = true)
        }
    }

    /** Read-only Wear eligibility after the existing Payments verification flow completed. */
    fun checkWearEligibility(account: Account, targetWatchAndroidId: Long, watchNodeId: String) {
        if (account != checkedAccount || targetWatchAndroidId == 0L || watchNodeId.isBlank()) return
        val current = state.value ?: return
        if (current.selectorStep != WalletSelectorStep.VERIFIED_CARD) return
        val card = verifiedCard ?: return
        if (!current.watchTermsAccepted) {
            runOperation(R.string.wallet_wear_checking_card) {
                val watchTerms = WearWalletClient(getApplication()).getGoogleTerms(account.name,
                    watchNodeId, sessionId)
                Log.i("GmsWalletSetup", if (watchTerms == null) "stock watch, using the phone's copy of the terms" else "microG watch terms")
                val terms = watchTerms ?: withContext(Dispatchers.IO) {
                    WalletBackendClient(getApplication(), account, sessionId,
                        callingPackage = "com.google.android.gms").getTerms()
                }
                val url = Uri.parse(terms.field1.orEmpty())
                if (url.scheme != "https" || url.host != "payments.google.com")
                    throw IOException("Google returned no reviewable Google Pay terms link")
                state.value = current.copy(watchGoogleTerms = terms, stockWatch = watchTerms == null,
                    message = "Review and accept the Google Pay terms for your watch")
            }
            return
        }
        val acceptedTerms = current.watchGoogleTerms ?: return
        runOperation(R.string.wallet_wear_checking_card) {
            pendingWearEligibility = null
            val client = WalletBackendClient(getApplication(), account, sessionId,
                callingPackage = "com.google.android.gms", targetWearAndroidId = targetWatchAndroidId)
            // a stock watch does its own check, the phone's guess can only get in the way
            var phoneEligible = current.stockWatch
            val phoneResult = if (current.stockWatch) null else try {
                val phoneEligibility = withContext(Dispatchers.IO) {
                    client.checkEligibility(card.callbackData, card.instrumentId, 22, 1)
                }
                phoneEligible = (phoneEligibility.tsp ?: 0) != 0 &&
                    phoneEligibility.bundle_type == 2 &&
                    (phoneEligibility.eligibility_receipt?.size ?: 0) > 0
                text(R.string.wallet_wear_card_result,
                    phoneEligibility.tsp ?: 0, phoneEligibility.bundle_type ?: 0,
                    phoneEligibility.eligibility_receipt?.size ?: 0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                text(R.string.wallet_wear_card_failed, e.message.orEmpty())
            }
            val watchResult = try {
                val watchEligibility = WearWalletClient(getApplication()).checkEligibility(
                    account.name, watchNodeId, sessionId, card.callbackData, card.instrumentId,
                    acceptedTerms, current.stockWatch)
                val terms = issuerTerms(watchEligibility)
                Log.i("GmsWalletSetup", "watch eligibility: tsp=${watchEligibility.tsp ?: 0} " +
                    "bundle=${watchEligibility.bundle_type ?: 0} receipt=${watchEligibility.eligibility_receipt?.size ?: 0} issuerTerms=${terms != null}")
                val eligible = watchEligibility.tsp != null && watchEligibility.tsp != 0 &&
                    (watchEligibility.bundle_type == 2 || current.stockWatch &&
                        WearWalletClient.bundleName(watchEligibility.bundle_type) != null) &&
                    (watchEligibility.eligibility_receipt?.size ?: 0) > 0
                if (eligible && phoneEligible) pendingWearEligibility = watchEligibility
                state.value = current.copy(watchProvisionReady = eligible && phoneEligible && terms == null,
                    issuerTerms = if (eligible && phoneEligible) terms else null)
                text(R.string.wallet_wear_watch_card_result,
                    watchEligibility.tsp ?: 0, watchEligibility.bundle_type ?: 0,
                    watchEligibility.eligibility_receipt?.size ?: 0) +
                    if (eligible && terms != null) "\n" + text(R.string.wallet_wear_issuer_terms_required)
                    else if (eligible) "" else "\n" + text(R.string.wallet_wear_watch_not_ready)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("GmsWalletSetup", "watch eligibility failed: ${e.message?.take(120)}")
                text(R.string.wallet_wear_watch_card_failed, e.message.orEmpty())
            }
            state.value = (state.value ?: current).copy(message = listOfNotNull(phoneResult, watchResult).joinToString("\n\n"), busy = false)
        }
    }

    fun acceptWatchGoogleTerms(account: Account, targetWatchAndroidId: Long, watchNodeId: String) {
        val current = state.value ?: return
        if (account != checkedAccount || current.watchGoogleTerms == null || current.busy ||
            current.watchTermsAccepted) return
        state.value = current.copy(watchTermsAccepted = true)
        checkWearEligibility(account, targetWatchAndroidId, watchNodeId)
    }

    /** Record explicit acceptance of the watch card's issuer terms before provisioning. */
    fun acceptWatchIssuerTerms(account: Account) {
        if (account != checkedAccount || pendingWearEligibility == null) return
        val current = state.value ?: return
        if (current.busy || current.selectorStep != WalletSelectorStep.VERIFIED_CARD ||
            current.issuerTerms == null) return
        state.value = current.copy(issuerTerms = null, watchProvisionReady = true,
            message = text(R.string.wallet_wear_issuer_terms_accepted))
    }

    /** Mutating watch-side tokenization; the Activity requires an explicit confirmation first. */
    fun provisionWatchCard(account: Account, watchNodeId: String) {
        if (account != checkedAccount || watchNodeId.isBlank()) return
        val current = state.value ?: return
        if (!current.watchProvisionReady || current.selectorStep != WalletSelectorStep.VERIFIED_CARD) return
        val card = verifiedCard ?: return
        val eligibility = pendingWearEligibility ?: return
        state.value = current.copy(watchProvisionReady = false)
        runOperation(R.string.wallet_wear_adding_card) {
            val response = withTimeout(180_000) {
                tokenizeMutex.withLock {
                    WearWalletClient(getApplication()).tokenizeCard(account.name, watchNodeId,
                        sessionId, eligibility, card.instrumentId,
                        current.cards.getOrNull(current.selectedCard)?.label ?: "Card")
                }
            }
            val included = if ((response.status == 2 || response.status == 3) &&
                response.payment_bundle?.delivery_option == 2) {
                // only for the log line. the card is already on the watch, so this must never fail the flow
                runCatching { McbpBundleInspector.inspectInitial(response) }.getOrNull()
            } else null
            Log.i("GmsWalletSetup", "watch tokenize status=${response.status ?: 0} " +
                "bundleDelivery=${response.payment_bundle?.delivery_option ?: 0} " +
                "records=${included?.profileRecordCount ?: 0} " +
                "credentials=${included?.credentialCount ?: 0} " +
                "keyMaterial=${included?.credentialsWithKeyMaterial ?: 0}")
            val watchState = try {
                WearWalletClient(getApplication()).readState(account.name, watchNodeId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            state.value = (state.value ?: current).copy(message = text(R.string.wallet_wear_add_result,
                response.status ?: 0, watchState?.cardCount ?: -1), tokenizationReturned = true,
                watchProvisionReady = false)
        }
    }

    /** User accepted the issuer terms shown from checkeligibility; continue with step 13. */
    fun acceptIssuerTermsAndAdd(account: Account, callingPackage: String) {
        if (account != checkedAccount) return
        val current = state.value ?: return
        if (current.tokenizationReturned || current.issuerTerms == null) return
        val card = verifiedCard ?: return
        val eligibility = pendingEligibility ?: return
        runOperation(R.string.wallet_setup_tokenizing) {
            pendingEligibility = null
            val client = WalletBackendClient(getApplication(), account, sessionId, callingPackage)
            state.value = current.copy(message = tokenize(client, card, eligibility), tokenizationReturned = true, issuerTerms = null)
        }
    }

    private fun issuerTerms(eligibility: CheckEligibilityResponse): IssuerTerms? {
        val content = eligibility.issuer_tos?.let { runCatching { IssuerTosContent.ADAPTER.decode(it) }.getOrNull() }
        val url = eligibility.issuer_tos_url?.takeIf(String::isNotBlank)
        // gowf.d: nothing to show when both the URL and the iyhf content are absent.
        if (url == null && content?.content.isNullOrBlank()) return null
        return IssuerTerms(eligibility.issuer_tos_text.orEmpty(), url, content?.content, content?.content_type)
    }

    /** Steps 13 (TokenizeCard) and 27 (SaveToPlatform). MUTATING; returns the user-facing outcome. */
    private suspend fun tokenize(client: WalletBackendClient, card: VerifiedCard, eligibility: CheckEligibilityResponse): String =
        withContext(Dispatchers.IO) {
            tokenizeMutex.withLock {
                withTimeout(180_000) {
                    val cardRef = eligibility.card ?: CardReference(instrument_id = card.instrumentId)
                    val nonce = client.getNonce()
                    val attestation = WalletAttestation.attest(getApplication(), nonce)
                    ensureActive()
                    val response = client.tokenizeCard(cardRef, eligibility.eligibility_receipt, attestation)
                    tokenizationResponse = response
                    Log.d("GmsWalletSetup", "tokenizeCard returned status=${response.status ?: 0}, " +
                        "bundleDelivery=${response.payment_bundle?.delivery_option ?: 0}, " +
                        "payload=${!response.payment_bundle_base64.isNullOrEmpty()}, " +
                        "handle=${(response.bundle_handle?.size ?: 0) > 0}, " +
                        "state=${(response.tokenization_state?.size ?: 0) > 0}")
                    // gowy: a declined card ends the flow; otherwise stock continues to step 27.
                    val saved = if (response.status != 1 && card.callbackData != null) {
                        client.saveToPlatform(cardRef, card.callbackData).also {
                            Log.d("GmsWalletSetup", "saveToPlatform returned status=${it.status ?: 0}")
                        }
                    } else null
                    saveToPlatformResponse = saved
                    // iylg: 0 UNKNOWN, 1 DECLINED, 2 APPROVED, 3 ACTIVATION_REQUIRED.
                    val tokenizeMessage = text(when (response.status ?: 0) {
                        2 -> R.string.wallet_setup_tokenize_approved
                        3 -> R.string.wallet_setup_tokenize_activation
                        1 -> R.string.wallet_setup_tokenize_declined
                        else -> R.string.wallet_setup_tokenize_unknown
                    })
                    val saveMessage = when {
                        saved == null -> null
                        saved.status == 2 || saved.status == 3 -> text(R.string.wallet_setup_saved_to_platform)
                        else -> text(R.string.wallet_setup_save_to_platform_status, saved.status ?: 0)
                    }
                    listOfNotNull(tokenizeMessage, saveMessage).joinToString("\n\n")
                }
            }
        }

    fun selectCard(index: Int) {
        val current = state.value ?: return
        if (current.busy || index !in current.cards.indices || !current.cards[index].eligible) return
        val selection = WalletCardSelection.Saved(current.cards[index].instrumentId)
        if (current.selection == selection) return
        pendingCardHandoff = null
        verificationPage = null
        pendingWearEligibility = null
        state.value = current.copy(selection = selection, selectorStep = WalletSelectorStep.SELECT_CARD, initialization = null,
            verificationForm = null, issuerTerms = null, watchProvisionReady = false)
    }

    fun selectAddNewCard() {
        val current = state.value ?: return
        if (current.busy || !current.canAddCard) return
        pendingCardHandoff = null
        verificationPage = null
        pendingWearEligibility = null
        state.value = current.copy(selection = WalletCardSelection.AddNew, selectorStep = WalletSelectorStep.SELECT_CARD,
            initialization = null, verificationForm = null, issuerTerms = null, watchProvisionReady = false)
    }

    /** Stock SELECT_CARD -> UPDATE_INSTRUMENT (CVC) or ADD_INSTRUMENT. No tokenize request here. */
    fun continueSelection(account: Account) {
        val current = state.value ?: return
        if (account != checkedAccount || !current.canContinue) return
        val response = cardsResponse ?: return
        val handoff = WalletCardSelector.handoff(response, current.selection) ?: return
        if (handoff.initializationToken.size == 0) {
            state.value = current.copy(message = text(R.string.wallet_selector_missing_verification))
            return
        }
        try {
            val summary = WalletCardSelector.inspectInitialization(handoff.initializationToken)
            val action = InstrumentActionToken.ADAPTER.decode(handoff.initializationToken)
            val page = PaymentsVerification.page(action)
            pendingCardHandoff = handoff
            verificationPage = page
            verificationResponse = null
            verifiedCard = null
            pendingEligibility = null
            pendingWearEligibility = null
            val step = if (handoff is WalletCardHandoff.VerifyCard) WalletSelectorStep.VERIFY_CARD else WalletSelectorStep.ADD_CARD
            state.value = current.copy(
                message = text(if (page != null) R.string.wallet_verification_enter_details
                    else if (step == WalletSelectorStep.VERIFY_CARD) R.string.wallet_selector_verify_pending else R.string.wallet_selector_add_pending),
                selectorStep = step,
                initialization = summary,
                verificationForm = page?.requirements(),
                verificationRevision = ++verificationRevision,
                watchProvisionReady = false
            )
        } catch (e: IOException) {
            // No opaque token values in errors or logs; keep selection available for retry/back.
            state.value = current.copy(message = text(R.string.wallet_selector_initialization_failed, e.message.orEmpty()))
        }
    }

    fun backToCardSelector() {
        val current = state.value ?: return
        if (current.busy) return
        pendingCardHandoff = null
        verificationPage = null
        verificationResponse = null
        verifiedCard = null
        pendingEligibility = null
        pendingWearEligibility = null
        state.value = current.copy(message = text(R.string.wallet_setup_cards_listed, current.cards.size),
            selectorStep = WalletSelectorStep.SELECT_CARD, initialization = null, verificationForm = null,
            issuerTerms = null, watchProvisionReady = false)
    }

    fun submitVerification(account: Account, revision: Int, input: CardVerificationInput) {
        val current = state.value ?: return
        if (current.busy || account != checkedAccount || revision != current.verificationRevision) return
        val page = verificationPage ?: return
        runOperation(R.string.wallet_verification_submitting) {
            val response = withContext(Dispatchers.IO) {
                val context = PaymentsClientToken.ADAPTER.decode(PaymentsClientTokenFactory.create(getApplication())).context
                    ?: throw IOException("Payments request context is missing")
                val request = page.submission(input, context)
                Log.d("GmsWalletSetup", "Payments secure-data headers: " +
                    PaymentsVerification.secureHeaderNames(page.action.result?.secure_headers?.values.orEmpty()))
                WalletBackendClient(getApplication(), account, sessionId).submitVerification(request,
                    page.action.result?.secure_headers?.values.orEmpty())
            }
            verificationResponse = response
            val instruction = PaymentsVerification.instruction(response)
            Log.d("GmsWalletSetup", "Payments verification: instruction=$instruction, error=${response.error != null}, " +
                "f1Id=${(response.instrument_id ?: 0) > 0}, idString=${!response.instrument_id_string.isNullOrEmpty()}, " +
                "token=${(response.instrument_token?.size ?: 0) > 0}, callback=${response.integrator_result != null}")
            if (PaymentsVerification.isComplete(response)) {
                verificationPage = null
                // goxh.b: stock tokenizes the f1InstrumentId; saved-card updates may omit it, so fall
                // back to the list's instrument ID (iydr field6, the key stock indexes cards by).
                val f1Id = PaymentsVerification.completedInstrumentId(response)
                val listId = current.cards.getOrNull(current.selectedCard)?.instrumentId.orEmpty()
                Log.d("GmsWalletSetup", "Verified card id source: ${if (f1Id != null) "f1" else "list"}, " +
                    "listIdNumeric=${listId.isNotEmpty() && listId.all(Char::isDigit)}, " +
                    "matches=${f1Id != null && f1Id == listId}")
                verifiedCard = (f1Id ?: listId.takeIf(String::isNotBlank))?.let {
                    VerifiedCard(it, response.integrator_result?.callback_data?.takeIf { data -> data.size > 0 })
                }
                val message = if (PaymentsVerification.completedInstrumentId(response) != null) R.string.wallet_verification_complete
                    else R.string.wallet_verification_complete_saved
                state.value = current.copy(message = text(message),
                    selectorStep = WalletSelectorStep.VERIFIED_CARD, verificationForm = null, initialization = null,
                    issuerTerms = null, tokenizationReturned = false, watchProvisionReady = false)
            } else if (response.error != null || instruction in listOf(1, 2, 5)) {
                val error = response.error?.let { error ->
                    (listOfNotNull(error.message) + error.field_errors.mapNotNull { it.message })
                        .filter(String::isNotBlank).joinToString("\n").take(1000)
                }
                if (!PaymentsVerification.canRetryCurrentPage(response)) {
                    verificationPage = null
                    state.value = current.copy(message = error?.takeIf(String::isNotBlank)
                        ?: text(R.string.wallet_verification_error_action), verificationForm = null)
                } else {
                    val next = PaymentsVerification.nextAction(page.action, response)
                    val nextPage = PaymentsVerification.page(next)
                    val initialization = WalletCardSelector.inspectInitialization(next.encode().toByteString())
                    verificationPage = nextPage
                    state.value = current.copy(
                        message = error?.takeIf(String::isNotBlank) ?: text(if (nextPage != null)
                            R.string.wallet_verification_next_page else R.string.wallet_verification_other_form),
                        verificationForm = nextPage?.requirements(),
                        verificationRevision = ++verificationRevision,
                        initialization = initialization
                    )
                }
            } else {
                verificationPage = null
                state.value = current.copy(message = text(R.string.wallet_verification_unhandled, instruction), verificationForm = null)
            }
        }
    }

    fun acceptTerms(account: Account) {
        if (account != checkedAccount || state.value?.termsAccepted == true) return
        val previous = state.value ?: return
        val terms = previous.terms ?: return
        runOperation(R.string.wallet_setup_accepting_terms) {
            withContext(Dispatchers.IO) { WalletBackendClient(getApplication(), account, sessionId).acceptTerms(terms) }
            state.value = previous.copy(message = text(R.string.wallet_setup_terms_accepted), termsAccepted = true)
        }
    }

    private fun runOperation(messageId: Int, action: suspend () -> Unit) {
        if (state.value?.busy == true) return
        val previous = state.value!!
        state.value = previous.copy(message = text(messageId), busy = true)
        viewModelScope.launch {
            try {
                action()
            } catch (e: TimeoutCancellationException) {
                // A withTimeout() inside an action: report it, don't let it cancel the scope and
                // leave the UI stuck in its busy state.
                Log.w("GmsWalletSetup", "Operation timed out")
                state.value = previous.copy(message = text(R.string.wallet_setup_timeout))
            } catch (e: CancellationException) {
                throw e
            } catch (e: WalletAuthorizationRequired) {
                authorization = e.resolution
                state.value = if (checkedAccount == null) WalletSetupState(text(R.string.wallet_setup_authorization))
                    else previous.copy(message = text(R.string.wallet_setup_authorization))
            } catch (e: VerificationInputException) {
                val field = when (e.field) {
                    VerificationInputField.CVC -> R.string.wallet_verification_cvc
                    VerificationInputField.EXPIRY -> R.string.wallet_verification_expiry
                    VerificationInputField.NAME -> R.string.wallet_verification_name
                }
                state.value = previous.copy(message = text(R.string.wallet_verification_invalid, text(field)))
            } catch (e: BillingAddressInputException) {
                state.value = previous.copy(message = text(R.string.wallet_verification_invalid, text(billingAddressLabel(e.field))))
            } catch (e: Exception) {
                // Keep backend diagnostics bounded and free of server text and opaque payloads.
                val description = if (e is WalletBackendException) {
                    e.safeDiagnostic().also { Log.w("GmsWalletSetup", it) }
                }
                    else if (e is IOException) e.message.orEmpty() else e.javaClass.simpleName
                // Plain IOExceptions here carry fixed client-side reasons, not server strings.
                Log.w("GmsWalletSetup", "Setup stopped: ${e.javaClass.simpleName}" +
                    if (e is IOException && e !is WalletBackendException) ": ${e.message}" else "")
                val message = text(R.string.wallet_setup_failed, description)
                state.value = if (checkedAccount == null) WalletSetupState(message) else previous.copy(message = message)
            }
        }
    }

    companion object {
        // Multiple entry points can open separate activities in :ui. Check the cache under
        // one lock so they don't concurrently register the same account/device.
        private val registrationMutex = Mutex()
        // Tokenization mutates the account; never let two run concurrently across :ui activities.
        private val tokenizeMutex = Mutex()
    }

}
