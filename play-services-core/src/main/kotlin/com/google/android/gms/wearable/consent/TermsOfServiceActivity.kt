/**
 * SPDX-FileCopyrightText: 2025 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.wearable.consent

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.microg.gms.wearable.WearConsentStore

// old stub just said CANCELED -> watch setup thought u declined and bailed. ask the human instead
class TermsOfServiceActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Set up your watch")
            .setMessage("Your watch will sync with this phone through microG. Google's Wear OS terms apply to the watch itself.\n\nNo diagnostics or location data get sent from here.")
            .setCancelable(false)
            .setPositiveButton("Accept") { _, _ -> done(true) }
            .setNegativeButton("Decline") { _, _ -> done(false) }
            .show()
    }

    private fun done(accepted: Boolean) {
        WearConsentStore.setTosAccepted(this, accepted)
        setResult(if (accepted) RESULT_OK else RESULT_CANCELED)
        finish()
    }
}
