/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.tokenization

import android.accounts.Account
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.tapandpay.firstparty.AccountInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.microg.gms.tapandpay.WalletStateStore
import org.microg.gms.tapandpay.core.R
import org.microg.gms.tapandpay.wear.WearWalletClient

/** One guided card setup flow for phone Wallet and the watch handoff. */
class TokenizePanActivity : FragmentActivity() {
    companion object {
        const val ACTION = "com.google.android.gms.tapandpay.ACTION_TOKENIZE_PAN"
        const val EXTRA_CALLING_PACKAGE = "extra_calling_package"
        const val EXTRA_CLIENT_TOKEN_ID = "client_token_id"
        const val EXTRA_ENTRY_POINT = "EXTRA_TOKENIZATION_ENTRY_POINT"
        const val EXTRA_WALLET_ID = "wallet_id"
        const val EXTRA_ACCOUNT_NAME = "org.microg.gms.tapandpay.ACCOUNT_NAME"
        const val EXTRA_WEAR_HANDOFF = "org.microg.gms.tapandpay.WEAR_HANDOFF"
        const val EXTRA_WEAR_NODE_ID = "org.microg.gms.tapandpay.WEAR_NODE_ID"
    }

    private enum class Step { INTRO, PREPARE, CONNECT_WATCH, SELECT, VERIFY, REVIEW, GOOGLE_TERMS, ISSUER_TERMS, RESULT, BLOCKED }

    private lateinit var model: WalletSetupViewModel
    private lateinit var appearance: WalletAppearance
    private lateinit var accounts: List<Account>
    private lateinit var heading: TextView
    private lateinit var stepLabel: TextView
    private lateinit var description: TextView
    private lateinit var content: LinearLayout
    private lateinit var action: Button
    private lateinit var secondaryAction: Button
    private lateinit var progress: ProgressBar
    private lateinit var scroll: ScrollView
    private lateinit var accountSpinner: Spinner
    private lateinit var accountPanel: LinearLayout
    private var selectedAccount = 0
    private var wearHandoff = false
    private var watchNodeId = ""
    private var watchAndroidId: Long? = null
    private var watchAccountName: String? = null
    private var watchChecking = false
    private var watchError: String? = null
    private var setupStarted = false
    private var registerAttempted = false
    private var loadAttempted = false
    private var diagnosticsExpanded = false
    private var lastStep: Step? = null
    private var verificationRevision = -1
    private var verificationView: CardVerificationView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Wallet registration and card verification are not a successful payment token.
        setResult(RESULT_CANCELED)
        model = ViewModelProvider(this)[WalletSetupViewModel::class.java]
        appearance = WalletAppearance(this)
        wearHandoff = intent.getBooleanExtra(EXTRA_WEAR_HANDOFF, false)
        watchNodeId = intent.getStringExtra(EXTRA_WEAR_NODE_ID).orEmpty()
        setupStarted = savedInstanceState?.getBoolean("setup_started") ?: false
        registerAttempted = savedInstanceState?.getBoolean("register_attempted") ?: false
        loadAttempted = savedInstanceState?.getBoolean("load_attempted") ?: false
        diagnosticsExpanded = savedInstanceState?.getBoolean("diagnostics") ?: false
        val suppliedAccount = runCatching {
            SafeParcelableSerializer.deserializeFromBytes(
                intent.getByteArrayExtra("extra_account_info"), AccountInfo.CREATOR
            )?.accountName
        }.getOrNull()
        val preferredName = savedInstanceState?.getString("selected_account")
            ?: intent.getStringExtra(EXTRA_ACCOUNT_NAME) ?: suppliedAccount
        var preferred: Account? = null
        WalletStateStore(this).use { store ->
            accounts = store.googleAccounts()
            preferred = accounts.firstOrNull { it.name == preferredName } ?: store.activeAccount()
        }
        selectedAccount = accounts.indexOf(preferred).coerceAtLeast(0)
        title = if (wearHandoff) "Add to watch" else "Add to Wallet"
        buildShell()
        if (accounts.isEmpty()) {
            renderNoAccount()
            return
        }
        accountSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, accounts.map { it.name })
        accountSpinner.setSelection(selectedAccount)
        accountPanel.visibility = if (accounts.size > 1) View.VISIBLE else View.GONE
        accountSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == selectedAccount) return
                selectedAccount = position
                watchAndroidId = null
                watchAccountName = null
                watchError = null
                setupStarted = false
                registerAttempted = false
                loadAttempted = false
                verificationView = null
                verificationRevision = -1
                model.reset()
                if (wearHandoff) refreshWatch()
            }
        }
        model.state.observe(this) { state ->
            if (advanceSetup(state)) return@observe
            render(state)
            model.takeAuthorization()?.let { resolution ->
                @Suppress("DEPRECATION")
                startActivityForResult(resolution, 1)
            }
        }
        if (wearHandoff) refreshWatch()
    }

    private fun buildShell() {
        window.statusBarColor = appearance.canvas
        window.navigationBarColor = appearance.canvas
        window.decorView.systemUiVisibility =
            if (appearance.canvas == 0xFFF6F6FA.toInt()) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(appearance.canvas)
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(appearance.dp(24), appearance.dp(28), appearance.dp(24), appearance.dp(24))
        }
        scroll.addView(page)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        stepLabel = appearance.text("", 13f, muted = true, bold = true)
        page.addView(stepLabel)
        page.addView(appearance.space(12))
        heading = appearance.text("", 30f, bold = true)
        page.addView(heading)
        page.addView(appearance.space(10))
        description = appearance.text("", 16f, muted = true)
        page.addView(description)
        page.addView(appearance.space(24))
        accountPanel = appearance.panel(14)
        accountPanel.addView(appearance.text("Google account", 13f, muted = true, bold = true))
        accountSpinner = Spinner(this).apply { minimumHeight = appearance.dp(52) }
        accountPanel.addView(accountSpinner)
        page.addView(accountPanel)
        page.addView(appearance.space(8))
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(content)
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(appearance.dp(24), appearance.dp(12), appearance.dp(24), appearance.dp(24))
            setBackgroundColor(appearance.canvas)
        }
        progress = ProgressBar(this).apply { visibility = View.GONE }
        footer.addView(progress, LinearLayout.LayoutParams(appearance.dp(28), appearance.dp(28)).apply {
            gravity = Gravity.CENTER
            bottomMargin = appearance.dp(12)
        })
        action = appearance.button("", primary = true)
        footer.addView(action, LinearLayout.LayoutParams(-1, appearance.dp(52)))
        footer.addView(appearance.space(10))
        secondaryAction = appearance.button("", primary = false)
        footer.addView(secondaryAction, LinearLayout.LayoutParams(-1, appearance.dp(52)))
        root.addView(footer)
        setContentView(root)
    }

    private fun currentAccount(): Account = accounts[selectedAccount]

    private fun advanceSetup(state: WalletSetupState): Boolean {
        if (!setupStarted || state.busy || state.cardsLoaded || accounts.isEmpty()) return false
        if (state.canRegister && !registerAttempted) {
            registerAttempted = true
            model.register(currentAccount())
            return true
        } else if (state.canLoadCards && !loadAttempted) {
            loadAttempted = true
            model.loadCards(currentAccount())
            return true
        }
        return false
    }

    private fun refreshWatch() {
        if (!wearHandoff || accounts.isEmpty() || watchChecking) return
        val accountName = currentAccount().name
        watchChecking = true
        watchAndroidId = null
        watchAccountName = null
        watchError = null
        model.state.value?.let(::render)
        lifecycleScope.launch {
            try {
                if (watchNodeId.isBlank()) throw java.io.IOException("The watch connection is missing. Try again from Wallet on the watch.")
                val state = WearWalletClient(this@TokenizePanActivity).readState(accountName, watchNodeId)
                when {
                    !state.accountMatches -> watchError = getString(R.string.wallet_wear_account_mismatch)
                    state.androidId == null -> watchError = getString(R.string.wallet_wear_missing_device_id)
                    else -> {
                        watchAndroidId = state.androidId
                        watchAccountName = accountName
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                watchError = "Could not reach the watch. Check its connection and try again."
                android.util.Log.w("GmsWalletSetup", "Watch connection: " + e.javaClass.simpleName)
            } finally {
                watchChecking = false
                model.state.value?.let(::render)
            }
        }
    }

    private fun step(state: WalletSetupState): Step = when {
        !setupStarted -> Step.INTRO
        !state.cardsLoaded -> Step.PREPARE
        wearHandoff && (watchAndroidId == null || watchAccountName != currentAccount().name) -> Step.CONNECT_WATCH
        state.selectorStep == WalletSelectorStep.SELECT_CARD -> Step.SELECT
        state.selectorStep != WalletSelectorStep.VERIFIED_CARD -> if (state.verificationForm != null) Step.VERIFY else Step.BLOCKED
        state.tokenizationReturned -> Step.RESULT
        wearHandoff && state.watchGoogleTerms != null && !state.watchTermsAccepted -> Step.GOOGLE_TERMS
        state.issuerTerms != null -> Step.ISSUER_TERMS
        else -> Step.REVIEW
    }

    private fun renderNoAccount() {
        stepLabel.text = "WALLET"
        heading.text = "Add a Google account"
        description.setText(R.string.wallet_setup_no_accounts)
        content.removeAllViews()
        action.text = "Open microG settings"
        action.setOnClickListener {
            val launch = packageManager.getLaunchIntentForPackage(packageName)
            if (launch != null) startActivity(launch)
            finish()
        }
        secondaryAction.text = "Close"
        secondaryAction.setOnClickListener { finish() }
    }

    private fun render(state: WalletSetupState) {
        if (accounts.isEmpty()) return
        val step = step(state)
        if (step != lastStep) {
            scroll.post { scroll.scrollTo(0, 0) }
            lastStep = step
        }
        content.removeAllViews()
        action.visibility = View.VISIBLE
        secondaryAction.visibility = View.VISIBLE
        progress.visibility = if (state.busy || watchChecking && step == Step.CONNECT_WATCH) View.VISIBLE else View.GONE
        accountSpinner.isEnabled = !state.busy && !watchChecking
        if (state.verificationForm == null) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        when (step) {
            Step.INTRO -> {
                stepLabel.text = "WALLET · 1 OF 3"
                heading.text = if (wearHandoff) "A card for your watch" else "Add a payment card"
                description.text = if (wearHandoff)
                    "Choose a saved card, verify it, then add it to your watch."
                else "Choose a saved card and verify it with Google. We'll show what this phone can support before finishing."
                content.addView(summaryPanel(if (wearHandoff) "Watch setup" else "Phone setup",
                    if (wearHandoff) "Your watch will keep its own payment credential." else
                        "Phone contactless payments are not yet available through this microG build."))
                if (accounts.size == 1) {
                    content.addView(appearance.space(12))
                    content.addView(summaryPanel("Google account", currentAccount().name))
                }
                action.text = "Get started"
                action.isEnabled = true
                action.setOnClickListener {
                    setupStarted = true
                    model.check(currentAccount())
                }
                secondaryAction.text = "Close"
                secondaryAction.setOnClickListener { finish() }
            }
            Step.PREPARE -> {
                stepLabel.text = "WALLET · 1 OF 3"
                heading.text = "Getting Wallet ready"
                description.text = "Checking your account and finding cards you can use."
                if (accounts.size == 1) content.addView(summaryPanel("Google account", currentAccount().name))
                if (!state.busy && isError(state.message)) addNotice(state.message)
                action.text = if (state.busy) "Please wait" else "Try again"
                action.isEnabled = !state.busy
                action.setOnClickListener {
                    if (state.canRegister) model.register(currentAccount())
                    else if (state.canLoadCards) model.loadCards(currentAccount())
                    else {
                        registerAttempted = false
                        loadAttempted = false
                        model.check(currentAccount())
                    }
                }
                secondaryAction.text = "Close"
                secondaryAction.setOnClickListener { finish() }
            }
            Step.CONNECT_WATCH -> {
                stepLabel.text = "WALLET · 1 OF 3"
                heading.text = "Connect your watch"
                description.text = "Keep your watch nearby and connected while you add the card."
                content.addView(summaryPanel("Watch connection",
                    watchError ?: if (watchChecking) "Checking your watch…" else "Your watch is not connected yet."))
                action.text = if (watchChecking) "Connecting" else "Try again"
                action.isEnabled = !watchChecking
                action.setOnClickListener { refreshWatch() }
                secondaryAction.text = "Close"
                secondaryAction.setOnClickListener { finish() }
            }
            Step.SELECT -> {
                stepLabel.text = "WALLET · 1 OF 3"
                heading.text = "Choose a card"
                description.text = if (wearHandoff) "Select the card you'd like to use on your watch."
                    else "Select the card you'd like to set up on this phone."
                if (state.cards.isEmpty() && !state.canAddCard) {
                    content.addView(summaryPanel("No cards available", "Add a card to your Google account, then come back here."))
                } else {
                    val choices = appearance.panel(8)
                    state.cards.forEachIndexed { index, card ->
                        addChoice(choices, card.label, card.eligible,
                            state.selection == WalletCardSelection.Saved(card.instrumentId)) { model.selectCard(index) }
                    }
                    if (state.canAddCard) addChoice(choices, "Add a new card", true,
                        state.selection == WalletCardSelection.AddNew) { model.selectAddNewCard() }
                    content.addView(choices)
                }
                if (isError(state.message)) addNotice(state.message)
                action.text = "Continue"
                action.isEnabled = state.canContinue
                action.setOnClickListener { model.continueSelection(currentAccount()) }
                secondaryAction.text = "Refresh cards"
                secondaryAction.setOnClickListener { model.loadCards(currentAccount()) }
            }
            Step.VERIFY -> {
                stepLabel.text = "WALLET · 2 OF 3"
                heading.text = "Verify your card"
                description.text = "Enter the details requested by Google to confirm this card is yours."
                val form = state.verificationForm!!
                if (verificationRevision != state.verificationRevision || verificationView == null) {
                    verificationRevision = state.verificationRevision
                    verificationView = CardVerificationView(this, form) { input ->
                        model.submitVerification(currentAccount(), verificationRevision, input)
                    }
                }
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                val formPanel = appearance.panel()
                val view = verificationView!!
                (view.parent as? android.view.ViewGroup)?.removeView(view)
                formPanel.addView(view)
                content.addView(formPanel)
                val finished = view.isBusy && !state.busy
                view.setBusy(state.busy)
                view.showMessage(if (finished || isError(state.message)) state.message else null, finished)
                action.visibility = View.GONE
                secondaryAction.text = "Choose another card"
                secondaryAction.isEnabled = !state.busy
                secondaryAction.setOnClickListener { model.backToCardSelector() }
            }
            Step.BLOCKED -> {
                stepLabel.text = "WALLET · 2 OF 3"
                heading.text = "More information needed"
                description.text = "Google asked for a step this version of microG cannot show yet."
                addNotice(state.message)
                action.text = "Choose another card"
                action.isEnabled = !state.busy
                action.setOnClickListener { model.backToCardSelector() }
                secondaryAction.text = "Close"
                secondaryAction.setOnClickListener { finish() }
            }
            Step.REVIEW -> {
                stepLabel.text = "WALLET · 3 OF 3"
                heading.text = if (wearHandoff) "Ready for your watch" else "Review phone setup"
                description.text = if (wearHandoff) "Your card is verified. The watch will create its own payment credential."
                    else "Your card is verified. Phone contactless payment remains unavailable through this microG build."
                content.addView(summaryPanel("Selected card",
                    state.cards.getOrNull(state.selectedCard)?.label ?: "New card"))
                if (wearHandoff && !state.watchProvisionReady) {
                    if (isError(state.message)) addNotice(state.message)
                    action.text = "Check card for watch"
                    action.isEnabled = !state.busy && watchAndroidId != null
                    action.setOnClickListener {
                        val id = watchAndroidId ?: return@setOnClickListener
                        model.checkWearEligibility(currentAccount(), id, watchNodeId)
                    }
                } else if (wearHandoff) {
                    content.addView(appearance.space(12))
                    content.addView(summaryPanel("Next", if (state.stockWatch) "Add the card to your watch. Your bank may ask for one more check."
                        else "Add the card to the virtual watch. It will appear as pending while contactless payment support is being built."))
                    action.text = if (state.stockWatch) "Add to watch" else "Add to virtual watch"
                    action.isEnabled = !state.busy
                    action.setOnClickListener {
                        AlertDialog.Builder(this)
                            .setTitle(if (state.stockWatch) "Add card to your watch?" else "Add card to virtual watch?")
                            .setMessage(if (state.stockWatch) getString(R.string.wallet_wear_add_confirm)
                                else "Your issuer may create a payment token for this profile. It will appear as pending and cannot be used to pay yet.")
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton("Add card") { _, _ ->
                                model.provisionWatchCard(currentAccount(), watchNodeId)
                            }.show()
                    }
                } else {
                    content.addView(appearance.space(12))
                    content.addView(summaryPanel("Phone payments", "Adding a card here does not make this phone ready for tap to pay."))
                    action.text = "Continue phone setup"
                    action.isEnabled = !state.busy
                    action.setOnClickListener {
                        AlertDialog.Builder(this)
                            .setTitle("Continue phone setup?")
                            .setMessage(R.string.wallet_setup_tokenize_confirm)
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton("Continue") { _, _ ->
                                model.addVerifiedCard(currentAccount(), intent.getStringExtra(EXTRA_CALLING_PACKAGE).orEmpty(),
                                    intent.getIntExtra(EXTRA_ENTRY_POINT, 0), intent.getIntExtra("client_type", 1))
                            }.show()
                    }
                }
                if (state.busy) action.text = "Please wait"
                secondaryAction.text = "Choose another card"
                secondaryAction.isEnabled = !state.busy
                secondaryAction.setOnClickListener { model.backToCardSelector() }
                addGoogleTermsLink(state)
            }
            Step.GOOGLE_TERMS -> {
                stepLabel.text = "WALLET · 3 OF 3"
                heading.text = "Google Pay terms for Watch"
                description.text = "Review these terms before adding the card to your watch."
                val url = state.watchGoogleTerms!!.field1.orEmpty()
                content.addView(summaryPanel("Review terms", "Agreeing lets your watch accept the Google Pay terms for this account."))
                content.addView(appearance.space(12))
                content.addView(appearance.text("Open Google Pay terms ↗", 16f, bold = true).apply {
                    setTextColor(appearance.accent)
                    minHeight = appearance.dp(52)
                    gravity = Gravity.CENTER_VERTICAL
                    setOnClickListener { openHttps(url) }
                })
                action.text = "Agree and check card"
                action.isEnabled = !state.busy && watchAndroidId != null
                action.setOnClickListener {
                    val id = watchAndroidId ?: return@setOnClickListener
                    model.acceptWatchGoogleTerms(currentAccount(), id, watchNodeId)
                }
                secondaryAction.text = "Choose another card"
                secondaryAction.setOnClickListener { model.backToCardSelector() }
            }
            Step.ISSUER_TERMS -> {
                stepLabel.text = "WALLET · 3 OF 3"
                heading.text = "Review issuer terms"
                description.text = "Your card issuer needs your agreement before this card can be added."
                val terms = state.issuerTerms!!
                val panel = appearance.panel()
                panel.addView(appearance.text(terms.title.ifBlank { "Card issuer terms" }, 18f, bold = true))
                if (!terms.content.isNullOrBlank()) {
                    panel.addView(appearance.space(14))
                    panel.addView(appearance.text(issuerTermsText(terms), 14f).apply {
                        movementMethod = android.text.method.LinkMovementMethod.getInstance()
                    })
                }
                if (terms.url != null) {
                    panel.addView(appearance.space(12))
                    panel.addView(appearance.text("Open full terms ↗", 14f, bold = true).apply {
                        setTextColor(appearance.accent)
                        minHeight = appearance.dp(48)
                        gravity = Gravity.CENTER_VERTICAL
                        setOnClickListener { openHttps(terms.url) }
                    })
                }
                content.addView(panel)
                action.text = "Accept and continue"
                action.isEnabled = !state.busy
                action.setOnClickListener {
                    if (wearHandoff) model.acceptWatchIssuerTerms(currentAccount())
                    else model.acceptIssuerTermsAndAdd(currentAccount(), intent.getStringExtra(EXTRA_CALLING_PACKAGE).orEmpty())
                }
                secondaryAction.text = "Choose another card"
                secondaryAction.setOnClickListener { model.backToCardSelector() }
            }
            Step.RESULT -> {
                stepLabel.text = "WALLET · COMPLETE"
                heading.text = if (wearHandoff) "Check your watch" else "Phone setup result"
                description.text = if (state.stockWatch) "Your watch has answered. Any last step happens on the watch."
                else if (wearHandoff)
                    "The card request was sent to your virtual watch. Payment remains pending until microG can handle contactless transactions."
                else "This microG build does not yet provide contactless payments on the phone."
                content.addView(summaryPanel("What happens next",
                    if (state.stockWatch) state.message
                    else if (wearHandoff) "Open Wear Wallet in the Watch profile to see the pending card."
                    else "You can still use Wallet for saved cards and passes."))
                if (!wearHandoff) {
                    content.addView(appearance.space(12))
                    content.addView(summaryPanel("Google's response", state.message))
                }
                addDiagnostic(state.message)
                action.text = "Done"
                action.isEnabled = true
                action.setOnClickListener { finish() }
                secondaryAction.text = "Add another card"
                secondaryAction.setOnClickListener {
                    model.backToCardSelector()
                    model.loadCards(currentAccount())
                }
            }
        }
        if (step != Step.INTRO && step != Step.RESULT && step != Step.VERIFY &&
            !state.message.isBlank() && step != Step.BLOCKED) {
            addDiagnostic(state.message)
        }
    }

    private fun summaryPanel(title: String, body: String): LinearLayout = appearance.panel().apply {
        addView(appearance.text(title, 17f, bold = true))
        addView(appearance.space(8))
        addView(appearance.text(body, 15f, muted = true))
    }

    private fun addNotice(message: String) {
        content.addView(appearance.space(14))
        content.addView(appearance.panel().apply {
            background = appearance.shape(appearance.selected)
            addView(appearance.text("Needs attention", 16f, bold = true))
            addView(appearance.space(8))
            addView(appearance.text(message, 14f))
        })
    }

    private fun addChoice(parent: LinearLayout, label: String, enabled: Boolean, chosen: Boolean, onClick: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = appearance.dp(68)
            setPadding(appearance.dp(14), appearance.dp(10), appearance.dp(14), appearance.dp(10))
            background = appearance.shape(if (chosen) appearance.selected else appearance.surface, 16,
                if (chosen) appearance.accent else appearance.rim)
            isEnabled = enabled
            isClickable = enabled
            isFocusable = enabled
            contentDescription = label + if (chosen) ", selected" else if (!enabled) ", unavailable" else ""
            setOnClickListener { onClick() }
        }
        row.addView(appearance.text(label, 16f, muted = !enabled, bold = chosen),
            LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(appearance.text(if (chosen) "✓" else "○", 20f).apply {
            setTextColor(if (chosen) appearance.accent else appearance.secondary)
        })
        parent.addView(row)
        parent.addView(appearance.space(8))
    }

    private fun addGoogleTermsLink(state: WalletSetupState) {
        val uri = state.terms?.field1?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (uri?.scheme != "https" || uri.host != "payments.google.com") return
        content.addView(appearance.space(16))
        content.addView(appearance.text("Review Google Pay terms ↗", 14f, bold = true).apply {
            setTextColor(appearance.accent)
            minHeight = appearance.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { openHttps(uri.toString()) }
        })
    }

    private fun addDiagnostic(message: String) {
        content.addView(appearance.space(18))
        val details = appearance.text(if (diagnosticsExpanded) "Hide details" else "Setup details", 13f, muted = true).apply {
            minHeight = appearance.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                diagnosticsExpanded = !diagnosticsExpanded
                model.state.value?.let(::render)
            }
        }
        content.addView(details)
        if (diagnosticsExpanded) content.addView(appearance.text(message, 13f, muted = true))
    }

    private fun isError(message: String): Boolean = listOf(
        "failed", "could not", "not supported", "not ready", "blocked", "timeout", "timed out", "missing", "unhandled", "error"
    ).any { message.contains(it, ignoreCase = true) }

    private fun openHttps(raw: String) {
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return
        if (uri.scheme != "https") return
        Intent(Intent.ACTION_VIEW, uri).takeIf { it.resolveActivity(packageManager) != null }?.let(::startActivity)
    }

    private fun issuerTermsText(terms: IssuerTerms): CharSequence {
        val text = terms.content.orEmpty()
        if (terms.contentType?.contains("html", ignoreCase = true) != true) return text
        @Suppress("DEPRECATION")
        val parsed = if (android.os.Build.VERSION.SDK_INT >= 24)
            android.text.Html.fromHtml(text, android.text.Html.FROM_HTML_MODE_LEGACY)
        else android.text.Html.fromHtml(text)
        return android.text.SpannableStringBuilder(parsed).apply {
            getSpans(0, length, android.text.style.URLSpan::class.java).forEach { span ->
                if (!span.url.startsWith("https://")) removeSpan(span)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (accounts.isNotEmpty()) outState.putString("selected_account", currentAccount().name)
        outState.putBoolean("setup_started", setupStarted)
        outState.putBoolean("register_attempted", registerAttempted)
        outState.putBoolean("load_attempted", loadAttempted)
        outState.putBoolean("diagnostics", diagnosticsExpanded)
        super.onSaveInstanceState(outState)
    }
}
