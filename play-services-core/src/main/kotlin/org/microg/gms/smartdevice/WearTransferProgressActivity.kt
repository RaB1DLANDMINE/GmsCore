package org.microg.gms.smartdevice

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Button
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.ProgressBar
import android.widget.TextView

/** Minimal on-screen popup showing live account-copy progress, fed by [WearTransferProgress]. */
class WearTransferProgressActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var titleView: TextView
    private lateinit var statusView: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var picker: Spinner
    private lateinit var confirmButton: Button
    private lateinit var closeButton: Button
    private var request: WearTransferProgress.Confirmation? = null
    private var pendingAccount: String? = null
    private val listener = Runnable { main.post { render() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        request = WearTransferProgress.confirmation?.takeIf {
            it.id == intent.getStringExtra(WearTransferProgress.REQUEST_ID)
        }
        if (request == null) {
            finish()
            return
        }
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        titleView = TextView(this).apply { textSize = 20f; setPadding(0, 0, 0, pad / 2) }
        spinner = ProgressBar(this).apply { setPadding(0, pad / 2, 0, pad / 2) }
        statusView = TextView(this).apply { textSize = 15f; setTextColor(Color.GRAY) }
        root.addView(titleView); root.addView(spinner); root.addView(statusView)
        picker = Spinner(this).apply {
            adapter = ArrayAdapter(this@WearTransferProgressActivity,
                android.R.layout.simple_spinner_dropdown_item, request?.accounts.orEmpty())
        }
        pendingAccount = savedInstanceState?.getString("pendingAccount")
        confirmButton = Button(this).apply {
            text = getString(com.google.android.gms.R.string.wear_account_transfer_confirm)
            setOnClickListener { confirmDevice() }
        }
        closeButton = Button(this).apply {
            setText(android.R.string.cancel)
            setOnClickListener { request?.complete(null); finish() }
        }
        root.addView(picker); root.addView(confirmButton); root.addView(closeButton)
        setContentView(root)
        render()
    }

    override fun onResume() {
        super.onResume()
        if (request != null) {
            WearTransferProgress.addListener(listener)
            render()
        }
    }
    override fun onPause() { super.onPause(); WearTransferProgress.removeListener(listener) }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingAccount", pendingAccount)
    }

    override fun onDestroy() {
        if (isFinishing) request?.complete(null)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun confirmDevice() {
        if (request == null || request !== WearTransferProgress.confirmation || pendingAccount != null) return
        val account = picker.selectedItem as? String ?: return
        val keyguard = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        val intent = keyguard.createConfirmDeviceCredentialIntent(getString(com.google.android.gms.R.string.wear_account_transfer_confirm), account)
        if (intent == null) {
            statusView.setText(com.google.android.gms.R.string.wear_account_transfer_lock_required)
            return
        }
        pendingAccount = account
        startActivityForResult(intent, 1)
        render()
    }

    @Deprecated("Uses Android's device credential confirmation activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1) return
        val account = pendingAccount
        pendingAccount = null
        if (resultCode == RESULT_OK && request === WearTransferProgress.confirmation && account != null) {
            confirmButton.isEnabled = false
            request?.complete(account)
        } else {
            render()
        }
    }

    private fun render() {
        // get out of the companion app's way, it carries on underneath
        if (WearTransferProgress.finished && WearTransferProgress.ok) main.postDelayed({ finish() }, 2500)
        closeButton.setText(if (WearTransferProgress.finished) android.R.string.ok else android.R.string.cancel)
        titleView.text = WearTransferProgress.title
        statusView.text = WearTransferProgress.status
        val choosing = request != null && request === WearTransferProgress.confirmation
        spinner.visibility = if (WearTransferProgress.finished || choosing) android.view.View.GONE else android.view.View.VISIBLE
        picker.visibility = if (choosing) android.view.View.VISIBLE else android.view.View.GONE
        confirmButton.visibility = picker.visibility
        confirmButton.isEnabled = choosing && pendingAccount == null
        closeButton.visibility = if (choosing || WearTransferProgress.finished) android.view.View.VISIBLE else android.view.View.GONE
    }
}
