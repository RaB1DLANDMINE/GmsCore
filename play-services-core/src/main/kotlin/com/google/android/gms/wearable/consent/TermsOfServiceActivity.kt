/**
 * SPDX-FileCopyrightText: 2025 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.wearable.consent

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build.VERSION.SDK_INT
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.microg.gms.wearable.WearConsentStore

// old stub just said CANCELED -> watch setup thought u declined and bailed. ask the human instead
class TermsOfServiceActivity : AppCompatActivity() {

    // we dial the watch ourselves, without this setup just hangs at 12%
    private val bluetooth = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(this, "microG needs the Nearby devices permission to reach your watch", Toast.LENGTH_LONG).show()
        done(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Set up your watch")
            .setMessage("Your watch will sync with this phone through microG. Google's Wear OS terms apply to the watch itself.\n\nNo diagnostics or location data get sent from here.")
            .setCancelable(false)
            .setPositiveButton("Accept") { _, _ -> accept() }
            .setNegativeButton("Decline") { _, _ -> done(false) }
            .show()
    }

    private fun accept() {
        if (SDK_INT < 31 || ContextCompat.checkSelfPermission(this, BLUETOOTH_CONNECT) == PERMISSION_GRANTED) done(true)
        else bluetooth.launch(BLUETOOTH_CONNECT)
    }

    private fun done(accepted: Boolean) {
        WearConsentStore.setTosAccepted(this, accepted)
        setResult(if (accepted) RESULT_OK else RESULT_CANCELED)
        finish()
    }
}
