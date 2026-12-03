package com.cpi.direct

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger

/** 极简 DNS 工具：转发器（tun 内 UDP53 → 真实 DNS）+ 解析器（给代理自身用）。 */
object DnsKit {
    /** v104：主用腾讯 119.29.29.29，失败依次换阿里 / 114 —— 单一 DNS 超时会让整机看起来「没有网」。 */
    val DNS_LIST = listOf("119.29.29.29", "223.5.5.5", "114.114.114.114").map { InetAddress.getByName(it) }
    val DNS_IP = DNS_LIST[0]
    private val queryId = AtomicInteger(1)
    @Volatile var protectDatagram: ((DatagramSocket) -> Unit)? = null

    // ---------- 解析器：给 FreeProxy 出站连接用 ----------
    fun resolve(host: String): InetAddress? {
        if (host.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"))) return InetAddress.getByName(host)
        val qid = queryId.incrementAndGet() and 0xffff
        val q = buildQuery(qid, host)
        for (dns in DNS_LIST) {
            try {
                val sock = DatagramSocket(0)
                protectDatagram?.invoke(sock)
                sock.soTimeout = 3000
                sock.send(DatagramPacket(q, q.size, dns, 53))
                val buf = ByteArray(4096)
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                sock.close()
                val a = parseARecord(buf, pkt.length, qid, host)
                if (a != null) return a
            } catch (_: Exception) { }
        }
        // 兜底：系统解析
        return try { InetAddress.getByName(host) } catch (_: Exception) { null }
    }

    private fun buildQuery(qid: Int, host: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf((qid shr 8).toByte(), qid.toByte(), 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in host.split(".")) {
            if (label.isEmpty() || label.length > 63) continue
            out.write(label.length)
            out.write(label.toByteArray(Charsets.ISO_8859_1))
        }
        out.write(0)
        out.write(byteArrayOf(0, 1, 0, 1)) // A, IN
        return out.toByteArray()
    }

    private fun parseARecord(buf: ByteArray, len: Int, qid: Int, host: String): InetAddress? {
        if (len < 12) return null
        if (((buf[0].toInt() and 0xff) shl 8) or (buf[1].toInt() and 0xff) != qid) return null
        val qdCount = ((buf[4].toInt() and 0xff) shl 8) or (buf[5].toInt() and 0xff)
        val anCount = ((buf[6].toInt() and 0xff) shl 8) or (buf[7].toInt() and 0xff)
        var off = 12
        // skip questions
        repeat(qdCount) {
            off = skipName(buf, off)
            off += 4
        }
        // scan answers for A record
        repeat(anCount) {
            if (off >= len) return@repeat
            off = skipName(buf, off)
            if (off + 10 > len) return@repeat
            val type = ((buf[off].toInt() and 0xff) shl 8) or (buf[off + 1].toInt() and 0xff)
            val rdLen = ((buf[off + 8].toInt() and 0xff) shl 8) or (buf[off + 9].toInt() and 0xff)
            off += 10
            if (type == 1 && rdLen == 4 && off + 4 <= len) {
                return InetAddress.getByAddress(buf.copyOfRange(off, off + 4))
            }
            off += rdLen
        }
        return null
    }

    private fun skipName(buf: ByteArray, start: Int): Int {
        var off = start
        while (off < buf.size) {
            val b = buf[off].toInt() and 0xff
            if (b == 0) return off + 1
            if (b and 0xc0 == 0xc0) return off + 2
            off += 1 + b
        }
        return off
    }

    // ---------- 转发器：处理 tun 里的 DNS 查询 ----------
    /** 输入：tun 读到的原始 IPv4 包（DNS 查询 UDP dst=53）。返回应答 IP 包或 null。 */
    fun forwardQuery(ipPacket: ByteArray, pktLen: Int, sock: DatagramSocket): ByteArray? {
        try {
            if (pktLen < 28) return null
            val ihl = (ipPacket[0].toInt() and 0x0f) * 4
            if (ipPacket[0].toInt() and 0xf0 != 0x40) return null
            val proto = ipPacket[9].toInt() and 0xff
            if (proto != 17) return null
            val srcIp = ipPacket.copyOfRange(12, 16)
            val dstIp = ipPacket.copyOfRange(16, 20)
            val udpOff = ihl
            val srcPort = ((ipPacket[udpOff].toInt() and 0xff) shl 8) or (ipPacket[udpOff + 1].toInt() and 0xff)
            val dstPort = ((ipPacket[udpOff + 2].toInt() and 0xff) shl 8) or (ipPacket[udpOff + 3].toInt() and 0xff)
            if (dstPort != 53) return null
            val udpLen = ((ipPacket[udpOff + 4].toInt() and 0xff) shl 8) or (ipPacket[udpOff + 5].toInt() and 0xff)
            val dnsLen = udpLen - 8
            if (dnsLen <= 0 || udpOff + 8 + dnsLen > pktLen) return null
            val dnsQuery = ipPacket.copyOfRange(udpOff + 8, udpOff + 8 + dnsLen)

            // 转发到真实 DNS（sock 已 protect），主 DNS 超时依次换备用
            var dnsResp: ByteArray? = null
            var usedDns: InetAddress? = null
            for (dns in DNS_LIST) {
                try {
                    sock.send(DatagramPacket(dnsQuery, dnsLen, dns, 53))
                    val rbuf = ByteArray(4096)
                    val rpkt = DatagramPacket(rbuf, rbuf.size)
                    sock.receive(rpkt)
                    dnsResp = rbuf.copyOfRange(0, rpkt.length)
                    usedDns = dns
                    break
                } catch (_: Exception) { }
            }
            val answer = dnsResp ?: return null
            val dnsIp = usedDns ?: DNS_IP

            // 组应答 IP 包：src=真实DNS, dst=原src
            val respUdpLen = 8 + answer.size
            val totalLen = ihl + respUdpLen
            val out = ByteArray(totalLen)
            // IP 头
            out[0] = 0x45
            out[1] = 0
            out[2] = (totalLen shr 8).toByte(); out[3] = totalLen.toByte()
            out[4] = 0; out[5] = 0
            out[6] = 0x40; out[7] = 0     // DF
            out[8] = 64; out[9] = 17
            System.arraycopy(dnsIp.address, 0, out, 12, 4)
            System.arraycopy(srcIp, 0, out, 16, 4)
            val ipSum = checksum(out, 0, ihl)
            out[10] = (ipSum shr 8).toByte(); out[11] = ipSum.toByte()
            // UDP 头
            out[ihl] = 53.toByte(); out[ihl + 1] = 0
            out[ihl + 2] = srcPort.shr(8).toByte(); out[ihl + 3] = srcPort.toByte()
            out[ihl + 4] = (respUdpLen shr 8).toByte(); out[ihl + 5] = respUdpLen.toByte()
            out[ihl + 6] = 0; out[ihl + 7] = 0   // UDP checksum 0 (IPv4 允许)
            System.arraycopy(answer, 0, out, ihl + 8, answer.size)
            return out
        } catch (_: Exception) {
            return null
        }
    }

    private fun checksum(data: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = off
        while (i < off + len - 1) {
            sum += ((data[i].toInt() and 0xff) shl 8) or (data[i + 1].toInt() and 0xff)
            i += 2
        }
        if (len and 1 == 1) sum += (data[off + len - 1].toInt() and 0xff) shl 8
        while (sum > 0xffff) sum = (sum and 0xffff) + (sum shr 16)
        return (sum.toInt().inv()) and 0xffff
    }
}
