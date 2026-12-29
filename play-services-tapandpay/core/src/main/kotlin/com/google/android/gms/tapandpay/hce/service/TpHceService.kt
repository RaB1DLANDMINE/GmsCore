/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package com.google.android.gms.tapandpay.hce.service

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import org.microg.gms.tapandpay.hce.Iso7816Command

/**
 * Disabled HCE entry point for the virtual watch profile.
 *
 * It has no payment credential, never reports APDU success, and declares only a synthetic AID.
 * A future credential engine must provide protected bundle storage and a complete transaction
 * state machine before this service can be enabled for payment-network AIDs.
 */
class TpHceService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray =
        if (Iso7816Command.parse(commandApdu) == null) byteArrayOf(0x67, 0x00)
        else byteArrayOf(0x6A, 0x82.toByte())

    override fun onDeactivated(reason: Int) = Unit
}
