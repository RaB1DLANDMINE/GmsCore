/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.tokenization

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.text.InputFilter
import android.text.Html
import android.text.InputType
import android.text.Spanned
import android.text.SpannableStringBuilder
import android.text.method.DigitsKeyListener
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.microg.gms.tapandpay.backend.CardVerificationForm
import org.microg.gms.tapandpay.backend.CardVerificationInput
import org.microg.gms.tapandpay.backend.BillingAddressField
import org.microg.gms.tapandpay.backend.BillingAddressInput
import org.microg.gms.tapandpay.core.R
import java.util.Locale

fun billingAddressLabel(field: BillingAddressField): Int = when (field) {
    BillingAddressField.RECIPIENT -> R.string.wallet_billing_recipient
    BillingAddressField.LINE1 -> R.string.wallet_billing_line1
    BillingAddressField.LINE2 -> R.string.wallet_billing_line2
    BillingAddressField.LOCALITY -> R.string.wallet_billing_locality
    BillingAddressField.ADMIN_AREA -> R.string.wallet_billing_admin_area
    BillingAddressField.POSTAL_CODE -> R.string.wallet_billing_postal_code
    BillingAddressField.PHONE -> R.string.wallet_billing_phone
    BillingAddressField.SORTING_CODE -> R.string.wallet_billing_sorting_code
    BillingAddressField.DEPENDENT_LOCALITY -> R.string.wallet_billing_dependent_locality
    BillingAddressField.ORGANIZATION -> R.string.wallet_billing_organization
}

/** Inputs belong to the current view only, not Bundle/ViewModel/SQLite state. */
class CardVerificationView(
    context: Context,
    spec: CardVerificationForm,
    submit: (CardVerificationInput) -> Unit
) : LinearLayout(context) {
    private val appearance = WalletAppearance(context)
    private val fields = mutableListOf<EditText>()
    private val readonlyFields = mutableSetOf<EditText>()
    private var cvc: EditText? = null
    private var submitButton: Button? = null
    private val messageView = appearance.text("", 14f)

    init {
        orientation = VERTICAL
        setPadding(0, appearance.dp(2), 0, appearance.dp(2))
        isSaveEnabled = false
        isSaveFromParentEnabled = false
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (spec.unsupported != null) {
            addView(appearance.text(spec.unsupported, 15f))
        } else {
            if (spec.label.isNotBlank()) {
                addView(appearance.text(spec.label, 16f, bold = true))
                addView(appearance.space(16))
            }
            val expiry = if (spec.showExpiry) input(R.string.wallet_verification_expiry).apply {
                inputType = InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE
                keyListener = DigitsKeyListener.getInstance("0123456789/ ")
                filters = arrayOf(InputFilter.LengthFilter(9))
                if (spec.defaultMonth in 1..12 && spec.defaultYear != null && spec.defaultYear > 0) {
                    setText("${spec.defaultMonth.toString().padStart(2, '0')}/${spec.defaultYear}")
                }
            } else null
            cvc = if (spec.showCvc) input(R.string.wallet_verification_cvc).apply {
                filters = arrayOf(InputFilter.LengthFilter(spec.cvcLength))
                keyListener = DigitsKeyListener.getInstance("0123456789")
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            } else null
            val name = if (spec.showName) input(R.string.wallet_verification_name).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
                filters = arrayOf(InputFilter.LengthFilter(200))
                setText(spec.defaultName.orEmpty())
            } else null
            val addressFields = linkedMapOf<BillingAddressField, EditText>()
            spec.billingAddress?.let { address ->
                addView(appearance.space(20))
                addView(appearance.text(context.getString(R.string.wallet_billing_title), 17f, bold = true))
                addView(appearance.space(8))
                addView(appearance.text("").apply {
                    val country = Locale("", address.countryCode).displayCountry
                    text = context.getString(R.string.wallet_billing_country, country, address.countryCode)
                })
                addView(appearance.text(context.getString(R.string.wallet_billing_country_fixed), 13f, muted = true))
                address.fields.forEach { field ->
                    val label = context.getString(billingAddressLabel(field.field))
                    val title = if (field.required) context.getString(R.string.wallet_billing_required, label) else label
                    addressFields[field.field] = input(title).apply {
                        inputType = when (field.field) {
                            BillingAddressField.PHONE -> InputType.TYPE_CLASS_PHONE
                            BillingAddressField.POSTAL_CODE -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
                        }
                        filters = arrayOf(InputFilter.LengthFilter(500))
                        setText(field.initial)
                        if (field.readonly) { isEnabled = false; readonlyFields.add(this) }
                    }
                }
            }
            spec.legalMessage?.let { legal ->
                listOfNotNull(legal.html.takeIf(String::isNotBlank), legal.detailHtml).forEach { html ->
                    addView(appearance.space(12))
                    addView(appearance.text("", 13f, muted = true).apply {
                        text = legalText(html)
                        movementMethod = LinkMovementMethod.getInstance()
                    })
                }
            }
            addView(appearance.space(12))
            addView(messageView)
            addView(appearance.space(12))
            submitButton = appearance.button(context.getString(R.string.wallet_verification_submit), primary = true).apply {
                setOnClickListener {
                    val input = CardVerificationInput(cvc?.text?.toString().orEmpty(), expiry?.text?.toString().orEmpty(), name?.text?.toString().orEmpty(),
                        spec.billingAddress?.let { BillingAddressInput(addressFields.mapValues { it.value.text.toString() }) })
                    cvc?.text?.clear()
                    submit(input)
                }
            }.also(::addView)
        }
    }

    /** Keeps web links; stock-internal link actions (InfoMessageView ifjw) are not supported here. */
    private fun legalText(html: String): CharSequence {
        @Suppress("DEPRECATION")
        val parsed: Spanned = if (Build.VERSION.SDK_INT >= 24) Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY) else Html.fromHtml(html)
        val text = SpannableStringBuilder(parsed)
        text.getSpans(0, text.length, URLSpan::class.java).forEach { span ->
            val scheme = span.url.substringBefore(':', "").lowercase(Locale.ROOT)
            if (scheme != "https" && scheme != "http") text.removeSpan(span)
        }
        return text
    }

    private fun input(label: Int): EditText {
        return input(context.getString(label))
    }

    private fun input(label: String): EditText {
        addView(appearance.text(label, 14f, bold = true))
        addView(appearance.space(8))
        return EditText(context).apply {
            setSingleLine(true)
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            if (Build.VERSION.SDK_INT >= 26) importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
            hint = label
            appearance.field(this)
        }.also { fields.add(it); addView(it); addView(appearance.space(16)) }
    }

    /** Keeps the outcome of a submission next to the button instead of only in the top status line. */
    fun showMessage(message: CharSequence?, reveal: Boolean) {
        if (messageView.text.toString() == message?.toString().orEmpty() && !reveal) return
        messageView.text = message
        messageView.visibility = if (message.isNullOrBlank()) GONE else VISIBLE
        if (reveal) messageView.post {
            val target = submitButton ?: messageView
            target.requestRectangleOnScreen(Rect(0, -messageView.height, target.width, target.height), false)
        }
    }

    var isBusy = false
        private set

    fun setBusy(busy: Boolean) {
        isBusy = busy
        fields.forEach { it.isEnabled = !busy && it !in readonlyFields }
        submitButton?.isEnabled = !busy
    }

    override fun onDetachedFromWindow() {
        fields.forEach { it.text?.clear() }
        super.onDetachedFromWindow()
    }
}
