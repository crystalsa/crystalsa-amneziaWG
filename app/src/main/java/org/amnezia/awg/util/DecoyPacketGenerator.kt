/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.util

import kotlin.random.Random

/**
 * Builds protocol-accurate I1-I5 decoy packet templates (CPS tags) that mimic
 * common UDP protocols with RFC-compliant headers, lengths, and padding so
 * strict DPI filters cannot trivially distinguish them from real traffic.
 */
object DecoyPacketGenerator {

    enum class Family { QUIC, DNS, STUN, DTLS, SIP, RANDOM }

    fun generate(family: Family, random: Random = Random.Default): List<String> {
        fun r(min: Int, max: Int) = random.nextInt(min, max + 1)
        fun hex2(v: Int) = v.toString(16).padStart(2, '0')
        fun hex4(v: Int) = v.toString(16).padStart(4, '0')
        fun hex6(v: Int) = v.toString(16).padStart(6, '0')
        fun asciiHex(s: String) = s.encodeToByteArray().joinToString("") { b -> (b.toInt() and 0xFF).toString(16).padStart(2, '0') }

        fun quicInitial(): String {
            // RFC 9000 §14.1: QUIC Initial packets must be padded to at least 1200 bytes.
            // Header before payload: 1 (flags) + 4 (v1) + 1 (DCID len=8) + 8 (DCID) +
            // 1 (SCID len=8) + 8 (SCID) + 1 (token len=0) + 2 (2-byte varint length) = 26 bytes.
            val payloadLen = r(1174, 1254)
            val varintLen = hex4(0x4000 or payloadLen)
            return "<b 0xc30000000108><r 8><b 0x08><r 8><b 0x00$varintLen><r ${payloadLen - 4}><t>"
        }

        fun quicHandshake(): String {
            // RFC 9000 §17.2.4: Handshake long header (type 0x02 -> 0xe3) has no Token Length.
            val payloadLen = r(110, 260)
            val varintLen = hex4(0x4000 or payloadLen)
            return "<b 0xe30000000108><r 8><b 0x08><r 8><b 0x$varintLen><r ${payloadLen - 4}><t>"
        }

        fun quicShortHeader(): String {
            val payloadLen = r(64, 160)
            return "<b 0x43><r 8><r ${payloadLen - 4}><t>"
        }

        val tlds = listOf("03636f6d", "036e6574", "036f7267", "02696f")
        val qtypes = listOf("0001", "001c", "0041")
        fun dnsQuery(qtypeIdx: Int): String {
            val l1 = r(5, 10)
            val l2 = r(4, 9)
            val tld = tlds[r(0, tlds.lastIndex)]
            val qtype = qtypes[qtypeIdx % qtypes.size]
            // TxID (2B) + Flags=0x0100, QDCOUNT=1, AN=0, NS=0, AR=1 (EDNS0 OPT)
            return "<r 2><b 0x01000001000000000001${hex2(l1)}><rc $l1><b 0x${hex2(l2)}><rc $l2><b 0x${tld}00${qtype}000100002904d0000000000000>"
        }

        fun dtlsClientHello(): String {
            val padLen = r(24, 64)
            val extsLen = 20 + padLen
            val hsBodyLen = 74 + padLen
            val recordLen = 12 + hsBodyLen
            return "<b 0x16fefd0000000000000000${hex4(recordLen)}01${hex6(hsBodyLen)}0000000000${hex6(hsBodyLen)}fefd><r 28><t><b 0x0000000cc02bc02fc02cc030cca9cca80100${hex4(extsLen)}000b00020100000d00060004040308040015${hex4(padLen)}><r $padLen>"
        }

        fun dtlsHandshake(seqNum: Int, msgTypeHex: String): String {
            val hsBodyLen = r(48, 112)
            val recordLen = 12 + hsBodyLen
            val seqHex = seqNum.toString(16).padStart(12, '0')
            val msgSeqHex = seqNum.toString(16).padStart(4, '0')
            return "<b 0x16fefd0000${seqHex}${hex4(recordLen)}${msgTypeHex}${hex6(hsBodyLen)}${msgSeqHex}000000${hex6(hsBodyLen)}><r ${hsBodyLen - 4}><t>"
        }

        fun dtlsAppData(seqNum: Int): String {
            val encLen = r(36, 96)
            val recordLen = 8 + encLen
            val seqHex = seqNum.toString(16).padStart(12, '0')
            return "<b 0x17fefd0001${seqHex}${hex4(recordLen)}><r 8><r ${encLen - 4}><t>"
        }

        fun sipRequest(method: String, cseq: Int): String {
            val port = r(5060, 5090)
            val oct = r(10, 240)
            return "<b 0x${asciiHex("$method sip:")}><rc 6><b 0x${asciiHex(".")}><rc 5>" +
                "<b 0x${asciiHex(".com SIP/2.0\r\nVia: SIP/2.0/UDP 192.0.2.$oct:$port;branch=z9hG4bK")}><rc 10>" +
                "<b 0x${asciiHex("\r\nMax-Forwards: 70\r\nFrom: <sip:")}><rc 6><b 0x${asciiHex("@")}><rc 5>" +
                "<b 0x${asciiHex(".com>;tag=")}><rc 8><b 0x${asciiHex("\r\nTo: <sip:")}><rc 6><b 0x${asciiHex("@")}><rc 5>" +
                "<b 0x${asciiHex(".com>\r\nCall-ID: ")}><rc 12><b 0x${asciiHex("@")}><rc 6>" +
                "<b 0x${asciiHex(".net\r\nCSeq: $cseq $method\r\nContent-Length: 0\r\n\r\n")}>"
        }

        return when (family) {
            Family.QUIC -> listOf(
                quicInitial(),
                quicInitial(),
                quicHandshake(),
                quicHandshake(),
                quicShortHeader()
            )
            Family.DNS -> listOf(
                dnsQuery(0),
                dnsQuery(1),
                dnsQuery(2),
                dnsQuery(0),
                dnsQuery(1)
            )
            Family.STUN -> listOf(
                // Minimal STUN Binding Request (20 bytes, length = 0x0000)
                "<b 0x000100002112a442><r 12>",
                // Binding Request with ICE-CONTROLLING (12B) + PRIORITY (8B) + FINGERPRINT (8B) = 28B (0x001c)
                "<b 0x0001001c2112a442><r 12><b 0x802a0008><r 8><b 0x00240004><r 4><b 0x80280004><r 4>",
                // Binding Request with USERNAME (4+8=12B) + PRIORITY (8B) + FINGERPRINT (8B) = 28B (0x001c)
                "<b 0x0001001c2112a442><r 12><b 0x00060008><rc 8><b 0x00240004><r 4><b 0x80280004><r 4>",
                // Binding Request with SOFTWARE (4+12=16B) + FINGERPRINT (8B) = 24B (0x0018)
                "<b 0x000100182112a442><r 12><b 0x8022000c><rc 12><b 0x80280004><r 4>",
                // Binding Request with ICE-CONTROLLING (12B) + USE-CANDIDATE (4B) + FINGERPRINT (8B) = 24B (0x0018)
                "<b 0x000100182112a442><r 12><b 0x802a0008><r 8><b 0x0025000080280004><r 4>"
            )
            Family.DTLS -> listOf(
                dtlsClientHello(),
                dtlsHandshake(1, "0b"),
                dtlsHandshake(2, "10"),
                dtlsAppData(0),
                dtlsAppData(1)
            )
            Family.SIP -> listOf(
                sipRequest("OPTIONS", r(1, 20)),
                sipRequest("REGISTER", r(21, 50)),
                sipRequest("OPTIONS", r(51, 90)),
                sipRequest("REGISTER", r(91, 140)),
                sipRequest("OPTIONS", r(141, 200))
            )
            Family.RANDOM -> listOf(
                "<r ${r(64, 140)}>",
                "<r ${r(36, 96)}><t>",
                "<r ${r(48, 128)}>",
                "<t><r ${r(32, 88)}>",
                "<r ${r(40, 108)}><t>"
            )
        }
    }
}
