/* SPDX-License-Identifier: Apache-2.0 */
package org.microg.gms.tapandpay.backend

import okio.ByteString.Companion.decodeHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.microg.gms.tapandpay.backend.proto.SyncedValuable

class PassDetailsTest {
    // kind1: id=abc, barcode format=QR with payload TEST, group=grp.
    private val entry = SyncedValuable(
        action = 1,
        id = "sync-id",
        valuable = "0a190a036162632a0a1208080e1204544553548a01050a03677270".decodeHex(),
    )

    @Test fun selectsExactPassOrGroupFromWireBytes() {
        val expected = PassesRepository.Detail(14, "TEST", null)
        assertEquals(expected, PassesRepository.detail(entry, "abc", null))
        assertEquals(expected, PassesRepository.detail(entry, null, "grp"))
        assertNull(PassesRepository.detail(entry, "abc", "different-group"))
        assertNull(PassesRepository.detail(entry, "different-pass", "grp"))
        assertNull(PassesRepository.detail(entry.copy(action = 2), "abc", null))
    }

    @Test fun doesNotExposeStaticFallbackForDynamicCodes() {
        val dynamic = entry.copy(valuable = "0a1b0a036162632a0c1208080e1204544553546a008a01050a03677270".decodeHex())
        assertEquals(PassesRepository.Detail(null, null, null), PassesRepository.detail(dynamic, "abc", null))
    }
}
