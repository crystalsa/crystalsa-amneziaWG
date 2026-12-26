/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.util

import kotlin.random.Random

/**
 * Builds I1-I5 decoy packet templates (CPS tags) that mimic common UDP
 * protocols. Sizes and random parts change on every call so the sequence
 * does not become a fixed fingerprint.
 */
object DecoyPacketGenerator {

    enum class Family { QUIC, DNS, STUN, DTLS, SIP, RANDOM }

    fun generate(family: Family, random: Random = Random.Default): List<String> {
        fun r(min: Int, max: Int) = random.nextInt(min, max + 1)
        return when (family) {
            Family.QUIC -> listOf(
                "<b 0xc300000001><r ${r(80, 160)}><t>",
                "<r ${r(40, 90)}>",
                "<b 0xc300000001><r ${r(40, 100)}>",
                "<r ${r(30, 80)}>",
                "<r ${r(24, 64)}><t>"
            )
            Family.DNS -> listOf(
                "<r 2><b 0x01000001000000000000><rc ${r(6, 14)}><b 0x03636f6d0000010001>",
                "<r ${r(24, 48)}>",
                "<r 2><b 0x01000001000000000000><rc ${r(5, 12)}><b 0x036e65740000010001>",
                "<r ${r(20, 44)}>",
                "<r ${r(16, 36)}><t>"
            )
            Family.STUN -> listOf(
                "<b 0x000100002112a442><r 12>",
                "<b 0x000100082112a442><r ${r(20, 40)}>",
                "<r ${r(30, 70)}>",
                "<b 0x010100002112a442><r 12>",
                "<r ${r(24, 56)}><t>"
            )
            Family.DTLS -> listOf(
                "<b 0x16fefd><r 2><b 0x000000000000><r ${r(60, 120)}>",
                "<r ${r(36, 80)}>",
                "<b 0x14fefd><r ${r(24, 48)}>",
                "<r ${r(28, 64)}>",
                "<r ${r(20, 48)}><t>"
            )
            Family.SIP -> listOf(
                "<b 0x4f5054494f4e53207369703a><rc ${r(6, 12)}><b 0x205349502f322e300d0a><rc ${r(20, 40)}>",
                "<r ${r(24, 52)}>",
                "<b 0x5245474953544552207369703a><rc ${r(6, 12)}><b 0x205349502f322e300d0a><rc ${r(16, 36)}>",
                "<r ${r(20, 44)}>",
                "<r ${r(16, 40)}><t>"
            )
            Family.RANDOM -> listOf(
                "<r ${r(48, 120)}>",
                "<r ${r(32, 96)}><t>",
                "<r ${r(40, 110)}>",
                "<r ${r(28, 84)}>",
                "<r ${r(24, 72)}><t>"
            )
        }
    }
}
