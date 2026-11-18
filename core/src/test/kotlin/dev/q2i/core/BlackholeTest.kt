package dev.q2i.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class BlackholeTest {
    private val v4Src = byteArrayOf(10, 0, 0, 2)
    private val v4Dst = byteArrayOf(157.toByte(), 240.toByte(), 0, 1)
    private val v6Src = ByteArray(16).also { it[0] = 0xfd.toByte(); it[15] = 1 }
    private val v6Dst = ByteArray(16).also { it[0] = 0x2a; it[1] = 0x03; it[15] = 0x35 }

    // ---- packet builders ----

    private fun u16(b: ByteArray, i: Int) = ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
    private fun u32(b: ByteArray, i: Int): Long = (u16(b, i).toLong() shl 16) or u16(b, i + 2).toLong()
    private fun put16(b: ByteArray, i: Int, v: Int) { b[i] = (v ushr 8).toByte(); b[i + 1] = v.toByte() }
    private fun put32(b: ByteArray, i: Int, v: Long) { put16(b, i, (v ushr 16).toInt()); put16(b, i + 2, v.toInt()) }

    private fun tcp(srcPort: Int, dstPort: Int, seq: Long, ack: Long, flags: Int, payload: Int = 0): ByteArray {
        val seg = ByteArray(20 + payload)
        put16(seg, 0, srcPort); put16(seg, 2, dstPort)
        put32(seg, 4, seq); put32(seg, 8, ack)
        seg[12] = 0x50; seg[13] = flags.toByte()
        put16(seg, 14, 65535)
        return seg
    }

    private fun udp(srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray {
        val u = ByteArray(8 + payload.size)
        put16(u, 0, srcPort); put16(u, 2, dstPort); put16(u, 4, u.size)
        System.arraycopy(payload, 0, u, 8, payload.size)
        return u
    }

    private fun ipv4(proto: Int, payload: ByteArray, flagsFrag: Int = 0x4000, src: ByteArray = v4Src, dst: ByteArray = v4Dst): ByteArray {
        val p = ByteArray(20 + payload.size)
        p[0] = 0x45; put16(p, 2, p.size); put16(p, 6, flagsFrag); p[8] = 64; p[9] = proto.toByte()
        System.arraycopy(src, 0, p, 12, 4); System.arraycopy(dst, 0, p, 16, 4)
        System.arraycopy(payload, 0, p, 20, payload.size)
        return p
    }

    private fun ipv6(proto: Int, payload: ByteArray): ByteArray {
        val p = ByteArray(40 + payload.size)
        p[0] = 0x60; put16(p, 4, payload.size); p[6] = proto.toByte(); p[7] = 64
        System.arraycopy(v6Src, 0, p, 8, 16); System.arraycopy(v6Dst, 0, p, 24, 16)
        System.arraycopy(payload, 0, p, 40, payload.size)
        return p
    }

    private val question: ByteArray = run {
        val out = mutableListOf<Byte>()
        for (label in "graph.oculus.com".split('.')) {
            out += label.length.toByte()
            label.forEach { out += it.code.toByte() }
        }
        out += 0
        out += listOf<Byte>(0, 1, 0, 1) // A, IN
        out.toByteArray()
    }

    private fun dnsQuery(id: Int = 0x1234, flags: Int = 0x0100, qd: Int = 1, edns: Boolean = true, q: ByteArray = question): ByteArray {
        val opt = if (edns) byteArrayOf(0, 0, 41, 0x10, 0, 0, 0, 0, 0, 0, 0) else ByteArray(0)
        val d = ByteArray(12 + q.size + opt.size)
        put16(d, 0, id); put16(d, 2, flags); put16(d, 4, qd); put16(d, 10, if (edns) 1 else 0)
        System.arraycopy(q, 0, d, 12, q.size)
        System.arraycopy(opt, 0, d, 12 + q.size, opt.size)
        return d
    }

    private fun transportValid(reply: ByteArray, v6: Boolean, proto: Int): Boolean {
        val off = if (v6) 40 else 20
        val src = reply.copyOfRange(if (v6) 8 else 12, if (v6) 24 else 16)
        val dst = reply.copyOfRange(if (v6) 24 else 16, if (v6) 40 else 20)
        val seg = reply.copyOfRange(off, reply.size)
        return Blackhole.fold(Blackhole.pseudo(src, dst, proto, seg.size) + Blackhole.sum16(seg)) == 0
    }

    // ---- TCP ----

    @Test fun ipv4SynGetsResetAck() {
        val pkt = ipv4(6, tcp(40000, 443, 1000, 0, 0x02))
        val r = assertNotNull(Blackhole.respond(pkt, pkt.size))
        assertEquals(BlackholeKind.TCP_RESET, r.kind)
        val p = r.packet
        assertEquals(40, p.size)
        assertEquals(40, u16(p, 2))
        assertContentEquals(v4Dst, p.copyOfRange(12, 16))
        assertContentEquals(v4Src, p.copyOfRange(16, 20))
        assertEquals(0, Blackhole.fold(Blackhole.sum16(p, 0, 20)), "IPv4 header checksum")
        assertEquals(443, u16(p, 20))
        assertEquals(40000, u16(p, 22))
        assertEquals(0x14, p[33].toInt() and 0xff) // RST|ACK
        assertEquals(1001L, u32(p, 28))
        assertEquals(0L, u32(p, 24))
        assertEquals(true, transportValid(p, v6 = false, proto = 6), "TCP checksum")
    }

    @Test fun ipv4AckSegmentGetsPlainReset() {
        val pkt = ipv4(6, tcp(40000, 443, 7777, 5555, 0x18, payload = 10))
        val p = assertNotNull(Blackhole.respond(pkt, pkt.size)).packet
        assertEquals(5555L, u32(p, 24))
        assertEquals(0x04, p[33].toInt() and 0xff)
        assertEquals(true, transportValid(p, v6 = false, proto = 6))
    }

    @Test fun dataWithoutAckCountsPayload() {
        val pkt = ipv4(6, tcp(40000, 443, 0xFFFFFFFFL, 0, 0x01, payload = 4)) // FIN + 4 bytes, seq wraps
        val p = assertNotNull(Blackhole.respond(pkt, pkt.size)).packet
        assertEquals(4L, u32(p, 28))
    }

    @Test fun resetIsNeverAnswered() {
        val pkt = ipv4(6, tcp(40000, 443, 1, 1, 0x04))
        assertNull(Blackhole.respond(pkt, pkt.size))
    }

    @Test fun ipv6SynGetsReset() {
        val pkt = ipv6(6, tcp(40000, 443, 1000, 0, 0x02))
        val p = assertNotNull(Blackhole.respond(pkt, pkt.size)).packet
        assertEquals(6, (p[0].toInt() and 0xff) ushr 4)
        assertEquals(20, u16(p, 4))
        assertEquals(6, p[6].toInt())
        assertContentEquals(v6Dst, p.copyOfRange(8, 24))
        assertContentEquals(v6Src, p.copyOfRange(24, 40))
        assertEquals(true, transportValid(p, v6 = true, proto = 6))
    }

    // ---- DNS ----

    @Test fun ipv4DnsQueryGetsNxdomain() {
        val query = dnsQuery()
        val pkt = ipv4(17, udp(51000, 53, query))
        val r = assertNotNull(Blackhole.respond(pkt, pkt.size))
        assertEquals(BlackholeKind.DNS_NXDOMAIN, r.kind)
        val p = r.packet
        assertEquals(0, Blackhole.fold(Blackhole.sum16(p, 0, 20)))
        assertEquals(53, u16(p, 20))
        assertEquals(51000, u16(p, 22))
        assertEquals(p.size - 20, u16(p, 24))
        val d = 28
        assertEquals(0x1234, u16(p, d))
        val flags = u16(p, d + 2)
        assertEquals(0x8000, flags and 0x8000, "QR")
        assertEquals(0x0100, flags and 0x0100, "RD copied")
        assertEquals(0x0080, flags and 0x0080, "RA")
        assertEquals(3, flags and 0x000f, "NXDOMAIN")
        assertEquals(1, u16(p, d + 4))
        assertEquals(0, u16(p, d + 6))
        assertEquals(0, u16(p, d + 8))
        assertEquals(0, u16(p, d + 10))
        assertContentEquals(question, p.copyOfRange(d + 12, p.size))
        assertNotEquals(0, u16(p, 26))
        assertEquals(true, transportValid(p, v6 = false, proto = 17), "UDP checksum")
    }

    @Test fun ipv6DnsQueryGetsNxdomain() {
        val pkt = ipv6(17, udp(51000, 53, dnsQuery(edns = false)))
        val p = assertNotNull(Blackhole.respond(pkt, pkt.size)).packet
        assertNotEquals(0, u16(p, 46))
        assertEquals(true, transportValid(p, v6 = true, proto = 17))
        assertEquals(3, u16(p, 50) and 0x000f)
    }

    // ---- dropped ----

    @Test fun dropsEverythingElse() {
        val quic = ipv4(17, udp(51000, 443, ByteArray(30)))
        assertNull(Blackhole.respond(quic, quic.size), "QUIC")
        val icmp = ipv4(1, ByteArray(16))
        assertNull(Blackhole.respond(icmp, icmp.size), "ICMP")
        val frag = ipv4(17, udp(51000, 53, dnsQuery()), flagsFrag = 0x2000)
        assertNull(Blackhole.respond(frag, frag.size), "MF set")
        val response = ipv4(17, udp(51000, 53, dnsQuery(flags = 0x8180)))
        assertNull(Blackhole.respond(response, response.size), "DNS response")
        val two = ipv4(17, udp(51000, 53, dnsQuery(qd = 2)))
        assertNull(Blackhole.respond(two, two.size), "QDCOUNT 2")
        val longLabel = question.copyOf().also { it[0] = 60 }
        val runaway = ipv4(17, udp(51000, 53, dnsQuery(edns = false, q = longLabel)))
        assertNull(Blackhole.respond(runaway, runaway.size), "label runs past the end")
        val syn = ipv4(6, tcp(40000, 443, 1000, 0, 0x02))
        assertNull(Blackhole.respond(syn, syn.size + 1), "len > array size")
        assertNull(Blackhole.respond(syn.copyOf(19), 19), "19 bytes")
        val lying = syn.copyOf().also { put16(it, 2, 200) }
        assertNull(Blackhole.respond(lying, lying.size), "total length > len")
        val v5 = syn.copyOf().also { it[0] = 0x55 }
        assertNull(Blackhole.respond(v5, v5.size), "unknown IP version")
        val v6ext = ipv6(0, ByteArray(8))
        assertNull(Blackhole.respond(v6ext, v6ext.size), "IPv6 extension header")
    }

    @Test fun neverThrowsOnRandomBytes() {
        val rnd = java.util.Random(42)
        repeat(5_000) {
            val b = ByteArray(20 + rnd.nextInt(80)).also(rnd::nextBytes)
            b[0] = (if (rnd.nextBoolean()) 0x45 else 0x60).toByte()
            Blackhole.respond(b, b.size)
        }
    }
}
