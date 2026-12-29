/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.tokenization

import android.accounts.AccountManager
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.microg.gms.tapandpay.core.R
import org.microg.gms.tapandpay.wear.WearWalletClient
import org.microg.gms.tapandpay.wear.proto.WatchActivationMethod
import org.microg.gms.tapandpay.wear.proto.WatchWalletResponse
import java.util.UUID

/** Issuer verification after the watch has stored a card. */
class WearCardActivationActivity : FragmentActivity() {
    private enum class Step { LOADING, METHODS, CODE, DONE, ERROR }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        title = getString(R.string.wallet_wear_activation_title)
        val payload = intent.getByteArrayExtra("org.microg.gms.tapandpay.WEAR_ACTIVATION_REQUEST")
        val activation = payload?.let { runCatching { WatchWalletResponse.ADAPTER.decode(it).activation }.getOrNull() }
        val accountName = activation?.account_name.orEmpty()
        val token = activation?.card?.token
        val tokenId = token?.token_id.orEmpty()
        val watchNodeId = intent.getStringExtra("org.microg.gms.tapandpay.WEAR_NODE_ID").orEmpty()
        val accountPresent = AccountManager.get(this).getAccountsByType("com.google").any { it.name == accountName }
        val valid = accountPresent && token != null && tokenId.isNotBlank() && watchNodeId.isNotBlank()
        val sessionId = UUID.randomUUID().toString()
        val appearance = WalletAppearance(this)
        window.statusBarColor = appearance.canvas
        window.navigationBarColor = appearance.canvas
        window.decorView.systemUiVisibility =
            if (appearance.canvas == 0xFFF6F6FA.toInt()) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0
        var step = if (valid) Step.LOADING else Step.ERROR
        var selectedMethod: WatchActivationMethod? = null
        var methods: List<WatchActivationMethod> = emptyList()
        var message = if (valid) "Checking verification options…" else getString(R.string.wallet_wear_activation_missing)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(appearance.canvas)
        }
        val scroll = ScrollView(this)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(appearance.dp(24), appearance.dp(28), appearance.dp(24), appearance.dp(24))
        }
        scroll.addView(page)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val eyebrow = appearance.text("WATCH WALLET · VERIFICATION", 13f, muted = true, bold = true)
        page.addView(eyebrow)
        page.addView(appearance.space(12))
        val heading = appearance.text("", 30f, bold = true)
        page.addView(heading)
        page.addView(appearance.space(10))
        val description = appearance.text("", 16f, muted = true)
        page.addView(description)
        page.addView(appearance.space(24))
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(body)
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(appearance.dp(24), appearance.dp(12), appearance.dp(24), appearance.dp(24))
        }
        val progress = ProgressBar(this).apply { visibility = View.GONE }
        footer.addView(progress, LinearLayout.LayoutParams(appearance.dp(28), appearance.dp(28)).apply {
            gravity = Gravity.CENTER
            bottomMargin = appearance.dp(12)
        })
        val action = appearance.button("", primary = true)
        footer.addView(action, LinearLayout.LayoutParams(-1, appearance.dp(52)))
        footer.addView(appearance.space(10))
        val secondary = appearance.button("Close", primary = false).apply { setOnClickListener { finish() } }
        footer.addView(secondary, LinearLayout.LayoutParams(-1, appearance.dp(52)))
        root.addView(footer)
        setContentView(root)

        val codeInput = EditText(this).apply {
            hint = getString(R.string.wallet_wear_activation_code_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            appearance.field(this)
        }

        fun render() {
            body.removeAllViews()
            progress.visibility = if (step == Step.LOADING) View.VISIBLE else View.GONE
            when (step) {
                Step.LOADING -> {
                    heading.text = "Connecting to your watch"
                    description.text = "Getting secure verification options from your card issuer."
                    body.addView(appearance.panel().apply {
                        addView(appearance.text(message, 15f, muted = true))
                    })
                    action.visibility = View.GONE
                }
                Step.METHODS -> {
                    heading.text = "Choose how to verify"
                    description.text = "Your card issuer offers these options. Select one to continue."
                    val panel = appearance.panel(8)
                    methods.forEach { method ->
                        val chosen = method == selectedMethod
                        val label = listOf(method.label.orEmpty(), method.detail.orEmpty())
                            .filter(String::isNotBlank).joinToString("\n")
                            .ifBlank { getString(R.string.wallet_wear_activation_option, method.type ?: 0) }
                        panel.addView(appearance.text(label, 16f, bold = chosen).apply {
                            minHeight = appearance.dp(64)
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(appearance.dp(16), appearance.dp(8), appearance.dp(16), appearance.dp(8))
                            background = appearance.shape(if (chosen) appearance.selected else appearance.surface, 16,
                                if (chosen) appearance.accent else appearance.rim)
                            isClickable = true
                            isFocusable = true
                            contentDescription = label + if (chosen) ", selected" else ""
                            setOnClickListener { selectedMethod = method; render() }
                        })
                        panel.addView(appearance.space(8))
                    }
                    body.addView(panel)
                    action.visibility = View.VISIBLE
                    action.text = "Continue"
                    action.isEnabled = selectedMethod != null
                }
                Step.CODE -> {
                    heading.text = "Enter verification code"
                    description.text = "Use the code from your issuer, then check the watch for the final result."
                    body.addView(appearance.panel().apply {
                        addView(appearance.text(message, 15f, muted = true))
                        addView(appearance.space(16))
                        addView(appearance.text(getString(R.string.wallet_wear_activation_code_hint), 14f, bold = true))
                        addView(appearance.space(8))
                        (codeInput.parent as? android.view.ViewGroup)?.removeView(codeInput)
                        addView(codeInput)
                    })
                    action.visibility = View.VISIBLE
                    action.text = "Verify card"
                    action.isEnabled = true
                }
                Step.DONE -> {
                    heading.text = "Verification sent"
                    description.text = "The watch accepted the verification. Check Wallet on your watch to confirm the card is ready."
                    body.addView(appearance.panel().apply { addView(appearance.text(message, 15f, muted = true)) })
                    action.visibility = View.VISIBLE
                    action.text = "Done"
                    action.isEnabled = true
                }
                Step.ERROR -> {
                    heading.text = "Verification paused"
                    description.text = "Check the watch connection and try this step again."
                    body.addView(appearance.panel().apply { addView(appearance.text(message, 15f)) })
                    action.visibility = View.VISIBLE
                    action.text = if (valid) "Try again" else "Close"
                    action.isEnabled = true
                }
            }
        }

        fun loadMethods() {
            if (!valid) return
            step = Step.LOADING
            message = "Checking verification options…"
            render()
            lifecycleScope.launch {
                try {
                    methods = WearWalletClient(this@WearCardActivationActivity)
                        .listActivationMethods(accountName, watchNodeId, sessionId, tokenId)
                    selectedMethod = null
                    if (methods.isEmpty()) {
                        step = Step.ERROR
                        message = "Your card issuer did not offer a verification option. Try again from the watch."
                    } else step = Step.METHODS
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    step = Step.ERROR
                    message = getString(R.string.wallet_wear_activation_failed, e.message.orEmpty())
                }
                render()
            }
        }

        action.setOnClickListener {
            when (step) {
                Step.METHODS -> {
                    val method = selectedMethod ?: return@setOnClickListener
                    step = Step.LOADING
                    message = "Starting verification…"
                    render()
                    lifecycleScope.launch {
                        try {
                            WearWalletClient(this@WearCardActivationActivity)
                                .selectActivationMethod(accountName, watchNodeId, sessionId, tokenId, method)
                            selectedMethod = method
                            step = Step.CODE
                            message = getString(R.string.wallet_wear_activation_code_prompt)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            step = Step.ERROR
                            message = getString(R.string.wallet_wear_activation_failed, e.message.orEmpty())
                        }
                        render()
                    }
                }
                Step.CODE -> {
                    val method = selectedMethod ?: return@setOnClickListener
                    val code = codeInput.text.toString().trim()
                    if (code.isBlank()) {
                        codeInput.error = "Enter the code from your issuer"
                        return@setOnClickListener
                    }
                    step = Step.LOADING
                    message = "Checking your code…"
                    render()
                    lifecycleScope.launch {
                        try {
                            val accepted = WearWalletClient(this@WearCardActivationActivity)
                                .submitActivationCode(accountName, watchNodeId, sessionId, token!!, method, code)
                            codeInput.text.clear()
                            if (accepted) {
                                step = Step.DONE
                                message = "Your issuer accepted the code."
                            } else {
                                step = Step.CODE
                                message = getString(R.string.wallet_wear_activation_code_rejected)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            step = Step.CODE
                            message = getString(R.string.wallet_wear_activation_failed, e.message.orEmpty())
                        }
                        render()
                    }
                }
                Step.DONE -> finish()
                Step.ERROR -> if (valid) loadMethods() else finish()
                Step.LOADING -> Unit
            }
        }
        render()
        if (valid) loadMethods()
    }
}
