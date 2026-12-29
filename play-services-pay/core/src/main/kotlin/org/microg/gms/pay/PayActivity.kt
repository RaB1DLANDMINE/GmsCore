/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.pay

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.LinearLayout
import android.widget.ScrollView
import org.microg.gms.tapandpay.tokenization.WalletAppearance

private const val TAG = "GmsPay"

/**
 * Actions sent by the Google Wallet client to the exported proxy
 * `com.google.android.gms.pay.main.PayActivity` (alias of this activity).
 */
object PayActions {
    /** "Add a payment method / card" entry point from the Wallet home screen. */
    const val ADD_PAYMENT_METHOD = "com.google.android.gms.pay.homescreen.additem.ADD_PAYMENT_METHOD"
    const val VIEW_VALUABLE_GROUP = "com.google.android.gms.pay.pass.valuable.view.detail.VIEW_VALUABLE_GROUP"
}

/**
 * Internal tap-and-pay actions this router dispatches to. These are handled by
 * activities in the `play-services-tapandpay` module within the same app.
 */
private object TapAndPayActions {
    /** Add-card / tokenize-PAN UI (`tapandpay.tokenization.TokenizePanChimeraActivity`). */
    const val TOKENIZE_PAN = "com.google.android.gms.tapandpay.ACTION_TOKENIZE_PAN"
}

/**
 * Entry point behind the exported `com.google.android.gms.pay.main.PayActivity` alias.
 *
 * Plays the role of the real GMS `pay.main.PayChimeraActivity` router: it inspects the
 * incoming action and forwards it to the matching feature flow. Unhandled actions fall
 * back to the previous placeholder so behaviour is unchanged for them.
 */
class PayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent?.action
        Log.d(TAG, "PayActivity dispatch: action=$action")
        when (action) {
            PayActions.ADD_PAYMENT_METHOD -> dispatch(TapAndPayActions.TOKENIZE_PAN)
            PayActions.VIEW_VALUABLE_GROUP -> openPassDetails()
            else -> showUnsupported(action)
        }
    }

    private fun openPassDetails() {
        val caller = callingPackage ?: if (android.os.Build.VERSION.SDK_INT >= 34) launchedFromPackage else null
        if (caller != "com.google.android.apps.walletnfcrel" ||
            !org.microg.gms.utils.ExtendedPackageInfo(this, caller).hasGooglePackagePermission(
                org.microg.gms.common.GooglePackagePermission.WALLET
            )
        ) {
            showUnsupported(intent.action)
            return
        }
        val target = Intent(this, PassDetailsActivity::class.java)
        try {
            for (key in listOf("VALUABLE_ID", "GROUP_ID")) {
                intent.getStringExtra(key)?.takeIf { it.isNotBlank() && it.length <= 1024 }
                    ?.let { target.putExtra(key, it) }
            }
        } catch (_: android.os.BadParcelableException) {
            showUnsupported(intent.action)
            return
        }
        startActivity(target)
        finish()
    }

    /**
     * Forwards the request to an internal action handler within this app, carrying over all
     * extras supplied by the Wallet client. Finishes afterwards so this router leaves no
     * extra entry on the back stack.
     */
    private fun dispatch(targetAction: String) {
        val forward = Intent(targetAction).setPackage(packageName)
        intent?.extras?.let { forward.putExtras(it) }
        forward.addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)
        try {
            startActivity(forward)
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "No handler for $targetAction", e)
            showUnsupported(intent?.action)
            return
        }
        finish()
    }

    private fun showUnsupported(action: String?) {
        Log.i(TAG, "Wallet action unavailable: $action")
        val appearance = WalletAppearance(this)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(appearance.dp(24), appearance.dp(28), appearance.dp(24), appearance.dp(24))
        }
        page.addView(appearance.text("WALLET", 13f, muted = true, bold = true))
        page.addView(appearance.space(12))
        page.addView(appearance.text("This item isn't available yet", 30f, bold = true))
        page.addView(appearance.space(10))
        page.addView(appearance.text("You can return to Wallet and choose another item.", 16f, muted = true))
        page.addView(appearance.space(24))
        page.addView(appearance.button("Back to Wallet", primary = true).apply { setOnClickListener { finish() } })
        setContentView(ScrollView(this).apply {
            setBackgroundColor(appearance.canvas)
            addView(page)
        })
    }
}
