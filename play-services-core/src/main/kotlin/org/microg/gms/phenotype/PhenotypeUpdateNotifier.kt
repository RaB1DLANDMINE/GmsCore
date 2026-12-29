/*
 * SPDX-FileCopyrightText: 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.phenotype

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

private const val TAG = "PhenotypeNotifier"
private const val ACTION_UPDATE = "com.google.android.gms.phenotype.UPDATE"
private const val EXTRA_PACKAGE = "com.google.android.gms.phenotype.PACKAGE_NAME"

/**
 * Newer flag clients ("process stable") only pull a fresh snapshot when gms tells them to with
 * phenotype.UPDATE. Without that our CONFIGURATION_OPTIONS overrides never reach them. Poke every app
 * we override flags for at boot/update, and when that app gets (re)installed.
 */
class PhenotypeUpdateNotifier : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val only = if (intent.action == Intent.ACTION_PACKAGE_ADDED || intent.action == Intent.ACTION_PACKAGE_REPLACED) {
            intent.data?.schemeSpecificPart ?: return
        } else null
        notify(context, only)
    }

    companion object {
        fun notify(context: Context, onlyPackage: String? = null) {
            for (key in CONFIGURATION_OPTIONS.keys) {
                val split = key.indexOf('#')
                if (split <= 0) continue
                val config = key.substring(0, split)
                val app = key.substring(split + 1)
                if (onlyPackage != null && onlyPackage != app) continue
                if (runCatching { context.packageManager.getPackageInfo(app, 0) }.isFailure) continue
                // Wear Wallet indexes its declarative registration by the full app subpackage.
                val namespace = if (config == "wear_tapandpay") {
                    if (Settings.Secure.getString(context.contentResolver, "petal_wear_role") != "watch") continue
                    key
                } else if (key == PHONE_WALLET_CONFIG) key else config
                Log.d(TAG, "telling $app to refresh $namespace")
                // the app's receiver checks that WE hold PHENOTYPE_UPDATE_BROADCAST (declared + held in our manifest)
                context.sendBroadcast(Intent(ACTION_UPDATE).setPackage(app).putExtra(EXTRA_PACKAGE, namespace))
            }
        }
    }
}
