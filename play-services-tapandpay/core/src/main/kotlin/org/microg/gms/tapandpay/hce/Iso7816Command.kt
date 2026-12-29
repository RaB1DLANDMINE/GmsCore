/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.hce

/** Strict ISO 7816 command framing. Does not interpret payment application data. */
internal class Iso7816Command private constructor(
    val cla: Int,
    val instruction: Int,
    val p1: Int,
    val p2: Int,
    val data: ByteArray,
    val expectedLength: Int?
) {
    fun selectedAid(): ByteArray? =
        if (instruction == 0xA4 && p1 == 0x04 && data.isNotEmpty()) data.copyOf() else null

    companion object {
        fun parse(command: ByteArray): Iso7816Command? {
            if (command.size < 4 || command.size > 65544) return null
            val cla = command[0].toInt() and 0xFF
            val ins = command[1].toInt() and 0xFF
            val p1 = command[2].toInt() and 0xFF
            val p2 = command[3].toInt() and 0xFF
            if (command.size == 4) return Iso7816Command(cla, ins, p1, p2, byteArrayOf(), null)
            val first = command[4].toInt() and 0xFF
            if (command.size == 5) return Iso7816Command(cla, ins, p1, p2, byteArrayOf(),
                if (first == 0) 256 else first)
            if (first != 0) {
                val dataEnd = 5 + first
                if (command.size != dataEnd && command.size != dataEnd + 1) return null
                val le = if (command.size == dataEnd + 1) {
                    val value = command[dataEnd].toInt() and 0xFF
                    if (value == 0) 256 else value
                } else null
                return Iso7816Command(cla, ins, p1, p2, command.copyOfRange(5, dataEnd), le)
            }
            if (command.size < 7) return null
            val length = ((command[5].toInt() and 0xFF) shl 8) or (command[6].toInt() and 0xFF)
            if (command.size == 7) return Iso7816Command(cla, ins, p1, p2, byteArrayOf(),
                if (length == 0) 65536 else length)
            if (length == 0) return null
            val dataEnd = 7 + length
            if (command.size != dataEnd && command.size != dataEnd + 2) return null
            val le = if (command.size == dataEnd + 2) {
                val value = ((command[dataEnd].toInt() and 0xFF) shl 8) or
                    (command[dataEnd + 1].toInt() and 0xFF)
                if (value == 0) 65536 else value
            } else null
            return Iso7816Command(cla, ins, p1, p2, command.copyOfRange(7, dataEnd), le)
        }
    }
}
