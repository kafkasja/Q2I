package dev.q2i.core

enum class BlackholeKind { DNS_NXDOMAIN, TCP_RESET }

class BlackholeReply(val kind: BlackholeKind, val packet: ByteArray)

/**
 * Answers IP packets that Meta's updater sends into Q2I's update-pause tunnel, so every attempt fails at once instead
 * of waiting for a timeout: a DNS query (UDP to port 53) gets NXDOMAIN, a TCP segment gets a reset (RFC 793 rules).
 * Everything else (other UDP, ICMP, IPv4 fragments, IPv6 extension headers, malformed packets) is dropped: [respond]
 * returns null. Pure; never throws (a malformed packet is dropped).
 */
object Blackhole {
    private const val TCP = 6
    private const val UDP = 17
    private const val DNS_PORT = 53
    private const val FIN = 0x01
    private const val SYN = 0x02
    private const val RST = 0x04
    private const val ACK = 0x10

    fun respond(p: ByteArray, len: Int): BlackholeReply? = try {
        if (len < 20 || len > p.size) null
        else when (p[0].toInt() and 0xff ushr 4) {
            4 -> v4(p, len)
            6 -> v6(p, len)
            else -> null
        }
    } catch (e: IndexOutOfBoundsException) {
        null // a length field lied; dropping the packet is the answer
    }

    private fun v4(p: ByteArray, len: Int): BlackholeReply? {
        val ihl = (p[0].toInt() and 0x0f) * 4
        val total = u16(p, 2)
        if (ihl < 20 || total < ihl || total > len) return null
        if (u16(p, 6) and 0x3fff != 0) return null // MF flag or fragment offset
        return transport(p[9].toInt() and 0xff, p, ihl, total, p.copyOfRange(12, 16), p.copyOfRange(16, 20), v6 = false)
    }

    private fun v6(p: ByteArray, len: Int): BlackholeReply? {
        if (len < 40) return null
        val end = 40 + u16(p, 4)
        if (end > len) return null
        return transport(p[6].toInt() and 0xff, p, 40, end, p.copyOfRange(8, 24), p.copyOfRange(24, 40), v6 = true)
    }

    private fun transport(proto: Int, p: ByteArray, off: Int, end: Int, src: ByteArray, dst: ByteArray, v6: Boolean) = when (proto) {
        TCP -> tcpReset(p, off, end, src, dst, v6)
        UDP -> dnsNxdomain(p, off, end, src, dst, v6)
        else -> null
    }

    private fun tcpReset(p: ByteArray, off: Int, end: Int, src: ByteArray, dst: ByteArray, v6: Boolean): BlackholeReply? {
        if (end - off < 20) return null
        val flags = p[off + 13].toInt() and 0xff
        if (flags and RST != 0) return null
        val dataOff = ((p[off + 12].toInt() ushr 4) and 0x0f) * 4
        if (dataOff < 20 || off + dataOff > end) return null
        val seg = ByteArray(20)
        put16(seg, 0, u16(p, off + 2))
        put16(seg, 2, u16(p, off))
        if (flags and ACK != 0) {
            put32(seg, 4, u32(p, off + 8)) // SEQ = their ACK
            seg[13] = RST.toByte()
        } else {
            val segLen = (end - off - dataOff) + (if (flags and SYN != 0) 1 else 0) + (if (flags and FIN != 0) 1 else 0)
            put32(seg, 8, u32(p, off + 4) + segLen) // ACK = their SEQ + SEG.LEN (wraps modulo 2^32 like TCP)
            seg[13] = (RST or ACK).toByte()
        }
        seg[12] = 0x50
        put16(seg, 16, fold(pseudo(dst, src, TCP, seg.size) + sum16(seg)))
        return BlackholeReply(BlackholeKind.TCP_RESET, ip(dst, src, TCP, seg, v6))
    }

    private fun dnsNxdomain(p: ByteArray, off: Int, end: Int, src: ByteArray, dst: ByteArray, v6: Boolean): BlackholeReply? {
        if (end - off < 8 || u16(p, off + 2) != DNS_PORT) return null
        val udpLen = u16(p, off + 4)
        if (udpLen < 8 || off + udpLen > end) return null
        val dns = off + 8
        val dnsEnd = off + udpLen
        if (dnsEnd - dns < 12) return null
        val flags = u16(p, dns + 2)
        if (flags and 0x8000 != 0 || u16(p, dns + 4) != 1) return null // must be a query with one question
        var i = dns + 12
        while (true) { // QNAME; compression is not valid in a query
            if (i >= dnsEnd) return null
            val l = p[i].toInt() and 0xff
            if (l == 0) { i++; break }
            if (l and 0xc0 != 0) return null
            i += 1 + l
        }
        val qEnd = i + 4 // QTYPE + QCLASS
        if (qEnd > dnsEnd || qEnd - dns > 12 + 256 + 4) return null
        val udp = ByteArray(8 + (qEnd - dns))
        put16(udp, 0, DNS_PORT)
        put16(udp, 2, u16(p, off))
        put16(udp, 4, udp.size)
        System.arraycopy(p, dns, udp, 8, qEnd - dns) // id + question; flags and counts rewritten below
        put16(udp, 10, 0x8000 or (flags and 0x7900) or 0x0080 or 3) // QR, same opcode + RD, RA, RCODE=NXDOMAIN
        put16(udp, 12, 1); put16(udp, 14, 0); put16(udp, 16, 0); put16(udp, 18, 0)
        val sum = fold(pseudo(dst, src, UDP, udp.size) + sum16(udp))
        put16(udp, 6, if (sum == 0) 0xffff else sum)
        return BlackholeReply(BlackholeKind.DNS_NXDOMAIN, ip(dst, src, UDP, udp, v6))
    }

    private fun ip(src: ByteArray, dst: ByteArray, proto: Int, payload: ByteArray, v6: Boolean): ByteArray {
        if (v6) {
            val out = ByteArray(40 + payload.size)
            out[0] = 0x60
            put16(out, 4, payload.size)
            out[6] = proto.toByte()
            out[7] = 64
            System.arraycopy(src, 0, out, 8, 16)
            System.arraycopy(dst, 0, out, 24, 16)
            System.arraycopy(payload, 0, out, 40, payload.size)
            return out
        }
        val out = ByteArray(20 + payload.size)
        out[0] = 0x45
        put16(out, 2, out.size)
        put16(out, 6, 0x4000) // DF
        out[8] = 64
        out[9] = proto.toByte()
        System.arraycopy(src, 0, out, 12, 4)
        System.arraycopy(dst, 0, out, 16, 4)
        put16(out, 10, fold(sum16(out, 0, 20)))
        System.arraycopy(payload, 0, out, 20, payload.size)
        return out
    }

    /** IPv4 and IPv6 pseudo headers sum to the same 16-bit words for lengths below 65536. */
    internal fun pseudo(src: ByteArray, dst: ByteArray, proto: Int, length: Int): Long = sum16(src) + sum16(dst) + proto + length

    internal fun sum16(b: ByteArray, from: Int = 0, to: Int = b.size): Long {
        var s = 0L
        var i = from
        while (i + 1 < to) {
            s += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
            i += 2
        }
        if (i < to) s += (b[i].toInt() and 0xff) shl 8
        return s
    }

    /** One's complement of the folded one's-complement sum: the checksum to store, or 0 when verifying a valid one. */
    internal fun fold(sum: Long): Int {
        var s = sum
        while (s ushr 16 != 0L) s = (s and 0xffff) + (s ushr 16)
        return (s.inv() and 0xffff).toInt()
    }

    private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
    private fun u32(b: ByteArray, i: Int) = (u16(b, i) shl 16) or u16(b, i + 2)
    private fun put16(b: ByteArray, i: Int, v: Int) { b[i] = (v ushr 8).toByte(); b[i + 1] = v.toByte() }
    private fun put32(b: ByteArray, i: Int, v: Int) { put16(b, i, v ushr 16); put16(b, i + 2, v) }
}
