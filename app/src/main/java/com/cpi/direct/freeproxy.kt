package com.cpi.direct

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 免流代理核心（规则自 iOS CloudPanDirect 提取）：
 *  - 明文 HTTP → 153.3.236.22:443 网关（绝对 URI + X-T5-Auth: 683556433）
 *  - 443/其他 TCP → 220.181.7.1:443 CONNECT host:port@hydownload.pan.wo.cn
 *  - 苹果域名直连不免流；网关拒绝自动回退直连
 * 监听：
 *  - SOCKS5 127.0.0.1:7079（VpnService tun 隧道）
 *  - HTTP 代理 127.0.0.1:7078（本机系统代理）
 *  - LAN 共享开启时额外 0.0.0.0:7078（热点设备代理填 手机IP:7078）
 */
object FreeProxy {
    const val SOCKS5_PORT = 7079
    const val HTTP_PORT = 7078

    private const val GW_IP = "153.3.236.22"
    private const val GW_PORT = 443
    private const val CDN_IP = "220.181.7.1"
    private const val CDN_PORT = 443
    private const val AUTH = "683556433"
    private const val SUFFIX = "hydownload.pan.wo.cn"
    private val DIRECT = listOf("apple.com", "icloud.com", "mzstatic.com")

    @Volatile var gatewayBytes = 0L
    @Volatile var directBytes = 0L
    @Volatile var lanShare = false
    @Volatile var running = false

    private val servers = mutableListOf<ServerSocket>()

    fun start(lan: Boolean) {
        if (running) return
        lanShare = lan
        running = true
        thread(name = "socks5") { serve(SOCKS5_PORT, true) }
        thread(name = "http-loopback") { serve(HTTP_PORT, true) }
        if (lan) thread(name = "http-lan") { serve(HTTP_PORT, false) }
    }

    fun stop() {
        running = false
        synchronized(servers) {
            for (s in servers) try { s.close() } catch (_: Exception) {}
            servers.clear()
        }
    }

    private fun serve(port: Int, loopbackOnly: Boolean) {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName(if (loopbackOnly) "127.0.0.1" else "0.0.0.0"), port))
            synchronized(servers) { servers.add(ss) }
            while (running) {
                val client = try { ss.accept() } catch (_: Exception) { return }
                thread { handle(client, loopbackOnly) }
            }
        } catch (_: Exception) { }
    }

    private fun handle(client: Socket, lanHttp: Boolean) {
        try {
            if (lanHttp) handleHttpProxy(client) else handleSocks5(client)
        } catch (e: Exception) {
            System.err.println("[proxy] ${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    // ---------- SOCKS5（tun 隧道） ----------
    private fun handleSocks5(client: Socket) {
        val inp = DataInputStream(client.getInputStream())
        val out = DataOutputStream(client.getOutputStream())
        inp.readUnsignedByte() // ver
        val n = inp.readUnsignedByte()
        readN(inp, n)
        out.write(byteArrayOf(5, 0)); out.flush()
        inp.readUnsignedByte() // ver
        val cmd = inp.readUnsignedByte()
        inp.readUnsignedByte() // rsv
        val atyp = inp.readUnsignedByte()
        val host: String = when (atyp) {
            1 -> InetAddress.getByAddress(readN(inp, 4)).hostAddress
            3 -> String(readN(inp, inp.readUnsignedByte()))
            4 -> InetAddress.getByAddress(readN(inp, 16)).hostAddress
            else -> { client.close(); return }
        }
        val port = inp.readUnsignedShort()
        out.write(byteArrayOf(5, 0, 0, 4) + ByteArray(16) + byteArrayOf(0, 0)); out.flush()
        if (cmd != 1) { client.close(); return }
        freeFlow(client, host, port)
    }

    // ---------- HTTP 代理（本机系统代理 / 热点设备） ----------
    private fun handleHttpProxy(client: Socket) {
        val (head, rest) = readHead(client) ?: return
        val lines = String(head, Charsets.ISO_8859_1).split("\r\n")
        val first = lines.firstOrNull()?.split(" ") ?: return
        if (first.size < 3) return
        val method = first[0].uppercase()
        val target = first[1]
        val ver = first[2]
        if (method == "CONNECT") {
            val (h, p) = splitAuthority(target, 443)
            gatewayConnect(client, h, p, null, ver, lines.drop(1), rest)
            return
        }
        val host = lines.firstOrNull { it.lowercase().startsWith("host:") }
            ?.substringAfter(":")?.trim()?.substringBefore(":") ?: hostOf(target)
        if (isDirect(host)) { directRelay(client, host, portOf(target, lines, 80), lines, rest); return }
        gatewayConnect(client, host, portOf(target, lines, 80), target, ver, lines.drop(1), rest)
    }

    // ---------- 免流决策 ----------
    private fun freeFlow(client: Socket, host: String, port: Int) {
        if (isDirect(host)) { directRaw(client, host, port); return }
        if (port == 80) {
            val (head, rest) = readHead(client) ?: return
            val lines = String(head, Charsets.ISO_8859_1).split("\r\n")
            val first = lines.firstOrNull()?.split(" ") ?: return
            if (first.size < 3) return
            val realHost = lines.firstOrNull { it.lowercase().startsWith("host:") }
                ?.substringAfter(":")?.trim()?.substringBefore(":") ?: host
            gatewayConnect(client, realHost, 80, first[1], first[2], lines.drop(1), rest)
            return
        }
        gatewayConnect(client, host, port, null, "HTTP/1.1", emptyList(), ByteArray(0))
    }

    /** 走免流网关；网关拒绝/不可达自动回退直连。uri == null 表示 CONNECT 透传。 */
    private fun gatewayConnect(client: Socket, host: String, port: Int,
                               uri: String?, ver: String, headers: List<String>, rest: ByteArray) {
        val gw = try { Socket(CDN_IP, CDN_PORT) } catch (_: Exception) { return fallbackDirect(client, host, port, uri, ver, headers, rest) }
        try {
            val req = StringBuilder()
            req.append(if (uri != null) "CONNECT $host:80@$SUFFIX $ver\r\n" else "CONNECT $host:$port@$SUFFIX $ver\r\n")
            req.append("Host: $CDN_IP\r\n")
            for (l in headers) {
                val lower = l.lowercase()
                if (lower.startsWith("host:") || lower.startsWith("x-online-host") || lower.startsWith("proxy-")) continue
                req.append(l).append("\r\n")
            }
            req.append("\r\n")
            gw.getOutputStream().write(req.toString().toByteArray(Charsets.ISO_8859_1)); gw.getOutputStream().flush()
            val status = readStatusLine(gw) ?: ""
            if (!status.contains(" 200")) {
                System.err.println("[gw] reject $status $host:$port")
                return fallbackDirect(client, host, port, uri, ver, headers, rest)
            }
            gatewayBytes++
            if (uri != null) {
                val sb = StringBuilder("${uri2method(uri)} $uri $ver\r\n")
                for (l in headers) {
                    if (l.lowercase().startsWith("host:")) continue
                    sb.append(l).append("\r\n")
                }
                sb.append("\r\n")
                gw.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1) + rest)
            } else {
                client.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
            }
            pipe(client, gw)
        } catch (e: Exception) {
            try { gw.close() } catch (_: Exception) {}
            fallbackDirect(client, host, port, uri, ver, headers, rest)
        }
    }

    private fun uri2method(uri: String): String = if (uri.startsWith("CONNECT")) "CONNECT" else "GET"

    private fun fallbackDirect(client: Socket, host: String, port: Int,
                               uri: String?, ver: String, headers: List<String>, rest: ByteArray) {
        val up = try { Socket(host, port) } catch (_: Exception) { return }
        try {
            if (uri != null) {
                val sb = StringBuilder("${uri2method(uri)} $uri $ver\r\n")
                for (l in headers) sb.append(l).append("\r\n")
                sb.append("\r\n")
                up.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1) + rest)
            } else {
                up.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                up.getOutputStream().flush()
            }
            pipe(client, up)
        } catch (_: Exception) { }
    }

    private fun directRaw(client: Socket, host: String, port: Int) {
        directBytes++
        val up = try { Socket(host, port) } catch (_: Exception) { return }
        pipe(client, up)
    }

    private fun directRelay(client: Socket, host: String, port: Int, headers: List<String>, rest: ByteArray) {
        directBytes++
        val up = try { Socket(host, port) } catch (_: Exception) { return }
        try {
            val sb = StringBuilder()
            sb.append(headers.firstOrNull() ?: "GET / HTTP/1.1").append("\r\n")
            for (l in headers.drop(1)) sb.append(l).append("\r\n")
            sb.append("\r\n")
            up.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1) + rest)
            pipe(client, up)
        } catch (_: Exception) { }
    }

    // ---------- 工具 ----------
    private fun readHead(client: Socket): Pair<ByteArray, ByteArray>? {
        val buf = ByteArrayOutputStream()
        val tmp = ByteArray(8192)
        while (!String(buf.toByteArray(), Charsets.ISO_8859_1).contains("\r\n\r\n")) {
            val n = try { client.getInputStream().read(tmp) } catch (_: Exception) { return null }
            if (n <= 0) return null
            buf.write(tmp, 0, n)
            if (buf.size() > 64 * 1024) return null
        }
        val all = buf.toByteArray()
        val i = indexOfDoubleCrlf(all) ?: return null
        return all.copyOfRange(0, i) to all.copyOfRange(i + 4, all.size)
    }

    private fun indexOfDoubleCrlf(all: ByteArray): Int? {
        for (i in 0 until all.size - 3) {
            if (all[i] == 13.toByte() && all[i + 1] == 10.toByte() && all[i + 2] == 13.toByte() && all[i + 3] == 10.toByte()) return i
        }
        return null
    }

    private fun readStatusLine(sock: Socket): String? {
        val buf = ByteArray(1024)
        val n = try { sock.getInputStream().read(buf) } catch (_: Exception) { return null }
        if (n <= 0) return null
        return String(buf, 0, n, Charsets.ISO_8859_1).split("\r\n").firstOrNull()
    }

    private fun readN(inp: DataInputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var read = 0
        while (read < n) {
            val k = inp.read(out, read, n - read)
            if (k <= 0) break
            read += k
        }
        return out
    }

    private fun hostOf(target: String): String {
        if (target.lowercase().startsWith("http://")) {
            return target.substringAfter("://").substringBefore('/').substringBefore(':')
        }
        return target.substringBefore(':')
    }

    private fun portOf(target: String, headers: List<String>, default: Int): Int {
        if (target.lowercase().startsWith("http://")) return 80
        if (target.contains(":")) return target.substringAfter(':').toIntOrNull() ?: default
        return default
    }

    private fun splitAuthority(authority: String, defaultPort: Int): Pair<String, Int> {
        val noSuffix = authority.substringBefore('@')
        val h = noSuffix.substringBefore(':')
        val p = noSuffix.substringAfter(':', defaultPort.toString())
        return h to (p.toIntOrNull() ?: defaultPort)
    }

    private fun isDirect(host: String) = DIRECT.any { host.endsWith(it) }

    private fun pipe(a: Socket, b: Socket) {
        val t1 = thread { copy(a, b) }
        copy(b, a)
        try { t1.join(500) } catch (_: InterruptedException) {}
        try { a.close() } catch (_: Exception) {}
        try { b.close() } catch (_: Exception) {}
    }

    private fun copy(src: Socket, dst: Socket) {
        try {
            val inp = src.getInputStream()
            val out = dst.getOutputStream()
            val buf = ByteArray(65536)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            try { dst.shutdownOutput() } catch (_: Exception) {}
        } catch (_: Exception) { }
    }
}
