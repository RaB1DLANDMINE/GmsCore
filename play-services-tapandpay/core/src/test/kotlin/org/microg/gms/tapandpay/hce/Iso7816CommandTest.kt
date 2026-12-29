/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.hce

import org.junit.Assert.*
import org.junit.Test

class Iso7816CommandTest {
    private fun hex(value: String) = value.replace(" ", "").chunked(2)
        .map { it.toInt(16).toByte() }.toByteArray()

    @Test fun selectAidWithShortLengthAndLe() {
        val aid = hex("A0 00 00 00 04 10 10")
        val command = Iso7816Command.parse(hex("00 A4 04 00 07 A0 00 00 00 04 10 10 00"))
        assertNotNull(command)
        assertArrayEquals(aid, command!!.selectedAid())
        assertEquals(256, command.expectedLength)
    }

    @Test fun extendedLengthIsParsedWithoutTruncation() {
        val command = Iso7816Command.parse(hex("80 A8 00 00 00 00 03 83 01 00 00 00"))
        assertNotNull(command)
        assertArrayEquals(hex("83 01 00"), command!!.data)
        assertEquals(65536, command.expectedLength)
    }

    @Test fun rejectsTruncatedOrAmbiguousFrames() {
        assertNull(Iso7816Command.parse(hex("00 A4 04")))
        assertNull(Iso7816Command.parse(hex("00 A4 04 00 07 A0 00")))
        assertNull(Iso7816Command.parse(hex("80 A8 00 00 00 00")))
        assertNull(Iso7816Command.parse(hex("80 A8 00 00 00 00 00 01")))
    }

    @Test fun onlySelectByNameYieldsAid() {
        assertNull(Iso7816Command.parse(hex("00 B2 01 0C 00"))!!.selectedAid())
        assertNull(Iso7816Command.parse(hex("00 A4 00 00 01 01"))!!.selectedAid())
    }
}
