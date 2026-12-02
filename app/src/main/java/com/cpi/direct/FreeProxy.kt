package com.cpi.direct

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 免流代理核心 v2（全功能，对齐 iOS 版）。
 * protectSocket 由 TunnelVpnService 注入 —— 所有出站连接必须调用它绕过 tun，否则死循环。
 */
object FreeProxy {
    const val SOCKS5_PORT = 7079
    const val HTTP_PORT = 7078

    private const val AUTH = "683556433"
    private val DIRECT = listOf("apple.com", "icloud.com", "mzstatic.com")
    private const val SKIP_MS = 60_000L

    @Volatile var gatewayBytes = 0L
    @Volatile var directBytes = 0L
    @Volatile var lanShare = false
    @Volatile var takeOverAll = true
    @Volatile var dropQuic = false
    @Volatile var running = false
    @Volatile var config: FreeConfig = FreeConfig.pan()

    // 由 TunnelVpnService 注入
    @Volatile var protectSocket: ((java.net.Socket) -> Unit)? = null
    @Volatile var protectDatagramSocket: ((DatagramSocket) -> Unit)? = null
    @Volatile var resolveHost: ((String) -> java.net.InetAddress?)? = null

    private val skip = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val logBuf = ArrayDeque<String>()
    private const val LOG_MAX = 3000

    private val servers = mutableListOf<ServerSocket>()
    private val udpSockets = mutableListOf<DatagramSocket>()

    fun log(level: String, msg: String) {
        synchronized(logBuf) {
            val ts = java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())
            logBuf.addLast("$ts $level ${msg.replace("\n", " ⏎ ")}")
            while (logBuf.size > LOG_MAX) logBuf.removeFirst()
        }
        println("[$level] $msg")
    }

    fun recentLog(limit: Int = 15): List<String> =
        synchronized(logBuf) { logBuf.takeLast(limit).reversed() }

    fun fullLog(): List<String> = synchronized(logBuf) { logBuf.toList() }

    fun clearLog() = synchronized(logBuf) { logBuf.clear() }

    fun resetTraffic() { gatewayBytes = 0; directBytes = 0 }

    private fun gwSkipped(host: String): Boolean {
        val until = skip[host] ?: return false
        if (System.currentTimeMillis() > until) { skip.remove(host); return false }
        return true
    }

    fun start(lan: Boolean) {
        if (running) return
        lanShare = lan
        running = true
        thread(name = "socks5") { serve(SOCKS5_PORT, true) }
        thread(name = "http-loopback") { serve(HTTP_PORT, true) }
        if (lan) thread(name = "http-lan") { serve(HTTP_PORT, false) }
        log("I", "免流代理已启动：隧道=${config.name} · 热点共享=${if (lan) "开" else "关"} · QUIC丢弃=${if (dropQuic) "开" else "关"}")
    }

    fun stop() {
        running = false
        synchronized(servers) {
            for (s in servers) try { s.close() } catch (_: Exception) {}
            servers.clear()
        }
        synchronized(udpSockets) {
            for (s in udpSockets) try { s.close() } catch (_: Exception) {}
            udpSockets.clear()
        }
    }

    /** 创建受保护的出站 Socket（不被 tun 捕获）。域名先经 DnsKit 解析（系统解析器在 VPN 内会死循环）。 */
    private fun newSocket(host: String, port: Int): Socket {
        val addr = if (host.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")))
            InetAddress.getByName(host)
        else resolveHost?.invoke(host) ?: InetAddress.getByName(host)
        val s = Socket()
        protectSocket?.invoke(s)
        s.connect(InetSocketAddress(addr, port), 15000)
        return s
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
            log("E", "会话异常：${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    // ---------- SOCKS5 ----------
    private fun handleSocks5(client: Socket) {
        val inp = DataInputStream(client.getInputStream())
        val out = DataOutputStream(client.getOutputStream())
        inp.readUnsignedByte()
        val n = inp.readUnsignedByte()
        readN(inp, n)
        out.write(byteArrayOf(5, 0)); out.flush()
        inp.readUnsignedByte()
        val cmd = inp.readUnsignedByte()
        inp.readUnsignedByte()
        val atyp = inp.readUnsignedByte()
        val host: String = when (atyp) {
            1 -> InetAddress.getByAddress(readN(inp, 4)).hostAddress
            3 -> String(readN(inp, inp.readUnsignedByte()))
            4 -> InetAddress.getByAddress(readN(inp, 16)).hostAddress
            else -> { client.close(); return }
        }
        val port = inp.readUnsignedShort()

        when (cmd) {
            1 -> {
                out.write(byteArrayOf(5, 0, 0, 4) + ByteArray(16) + byteArrayOf(0, 0)); out.flush()
                freeFlow(client, host, port)
            }
            3 -> udpAssociate(client, out)
            else -> client.close()
        }
    }

    /** UDP ASSOCIATE：DNS/UDP 转发；QUIC 丢弃开关生效处。
     *  单接收线程：hev 发来的包（00 00 开头）解析后转发到目标并记录 client UDP 地址；
     *  目标的应答包包装 SOCKS5 头发回 clientAddr（修复 DNS 应答发错地址的 bug）。 */
    private fun udpAssociate(client: Socket, out: DataOutputStream) {
        val relay = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        relay.reuseAddress = true
        protectDatagramSocket?.invoke(relay)
        val relayPort = relay.localPort
        synchronized(udpSockets) { udpSockets.add(relay) }
        out.write(byteArrayOf(5, 0, 0, 4) + InetAddress.getByName("127.0.0.1").address +
                  byteArrayOf((relayPort shr 8).toByte(), relayPort.toByte()))
        out.flush()

        val clientAddr = arrayOf<InetSocketAddress?>(null)

        thread {
            val buf = ByteArray(65535)
            try {
                while (running) {
                    val pkt = DatagramPacket(buf, buf.size)
                    relay.receive(pkt)
                    val d = pkt.data
                    val len = pkt.length
                    // hev 客户端包：RSV(0) FRAG(0) ATYP ...
                    if (len >= 4 && d[0].toInt() == 0 && d[1].toInt() == 0 && d[2].toInt() == 0) {
                        clientAddr[0] = InetSocketAddress(pkt.address, pkt.port)
                        val atyp = d[3].toInt()
                        var off = 4
                        val addr: InetAddress = when (atyp) {
                            1 -> InetAddress.getByAddress(d.copyOfRange(4, 8)).also { off = 8 }
                            3 -> { val l = d[4].toInt(); InetAddress.getByName(String(d, 5, l)).also { off = 5 + l } }
                            4 -> InetAddress.getByAddress(d.copyOfRange(5, 21)).also { off = 21 }
                            else -> continue
                        }
                        val p = ((d[off].toInt() and 0xff) shl 8) or (d[off + 1].toInt() and 0xff)
                        off += 2
                        if (dropQuic && p == 443) continue
                        val payload = d.copyOfRange(off, len)
                        relay.send(DatagramPacket(payload, payload.size, addr, p))
                    } else {
                        // 目标应答：包装成 SOCKS5 UDP 包发回 hev 的 UDP 地址
                        val ca = clientAddr[0] ?: continue
                        val wrap = ByteArrayOutputStream()
                        wrap.write(byteArrayOf(0, 0, 0))
                        val a = pkt.address.address
                        if (a.size == 4) { wrap.write(byteArrayOf(1)); wrap.write(a) }
                        else { wrap.write(byteArrayOf(4)); wrap.write(a) }
                        wrap.write(byteArrayOf((pkt.port shr 8).toByte(), pkt.port.toByte()))
                        wrap.write(d, 0, len)
                        val out2 = wrap.toByteArray()
                        relay.send(DatagramPacket(out2, out2.size, ca.address, ca.port))
                    }
                }
            } catch (_: Exception) { }
            relay.close()
            synchronized(udpSockets) { udpSockets.remove(relay) }
        }
    }

    // ---------- HTTP 代理 ----------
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
            freeFlow(client, h, p)
            return
        }
        val host = lines.firstOrNull { it.lowercase().startsWith("host:") }
            ?.substringAfter(":")?.trim()?.substringBefore(":") ?: hostOf(target)
        freeFlow(client, host, portOf(target, lines, 80))
    }

    // ---------- 免流分流决策 ----------
    private fun freeFlow(client: Socket, host: String, port: Int) {
        if (DIRECT.any { host.endsWith(it) }) { directRaw(client, host, port); return }

        val matched = config.matchHosts.any { host.endsWith(it) || host == it }
        if (!matched && !takeOverAll) { directRaw(client, host, port); return }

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

    /** 走免流网关（池内轮换 + 失败跳过 60s + 回退直连）。uri == null 表示 CONNECT 透传。 */
    private fun gatewayConnect(client: Socket, host: String, port: Int,
                               uri: String?, ver: String, headers: List<String>, rest: ByteArray) {
        for (endpoint in config.gateways) {
            if (gwSkipped(endpoint.host)) continue
            val gw = try { newSocket(endpoint.host, 443) } catch (_: Exception) {
                skip[endpoint.host] = System.currentTimeMillis() + SKIP_MS
                continue
            }
            try {
                val req = StringBuilder()
                req.append(if (uri != null) "CONNECT $host:80@${config.pathHost} $ver\r\n"
                           else "CONNECT $host:$port@${config.pathHost} $ver\r\n")
                req.append("Host: ${endpoint.host}\r\n")
                for (l in headers) {
                    val lower = l.lowercase()
                    if (uri == null && (lower.startsWith("host:") || lower.startsWith("x-online-host"))) continue
                    if (lower.startsWith("x-online-host") || lower.startsWith("proxy-")) continue
                    req.append(l).append("\r\n")
                }
                req.append("\r\n")
                gw.getOutputStream().write(req.toString().toByteArray(Charsets.ISO_8859_1)); gw.getOutputStream().flush()
                val status = readStatusLine(gw) ?: ""
                if (!status.contains(" 200")) {
                    log("E", "网关 ${endpoint.name} 拒绝（$status）$host:$port")
                    skip[endpoint.host] = System.currentTimeMillis() + SKIP_MS
                    continue
                }
                gatewayBytes++
                if (uri != null) {
                    val sb = StringBuilder("GET $uri $ver\r\n")
                    for (l in headers) {
                        val lower = l.lowercase()
                        if (lower.startsWith("x-online-host") || lower.startsWith("proxy-")) continue
                        sb.append(l).append("\r\n")
                    }
                    sb.append("\r\n")
                    gw.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1) + rest)
                } else {
                    client.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                }
                log("I", "SESSION $host:$port → 网关 ${endpoint.name}")
                pipe(client, gw)
                return
            } catch (e: Exception) {
                try { gw.close() } catch (_: Exception) {}
                skip[endpoint.host] = System.currentTimeMillis() + SKIP_MS
            }
        }
        log("E", "所有网关不可用，回退直连 $host:$port")
        fallbackDirect(client, host, port, uri, ver, headers, rest)
    }

    private fun fallbackDirect(client: Socket, host: String, port: Int,
                               uri: String?, ver: String, headers: List<String>, rest: ByteArray) {
        val up = try { newSocket(host, port) } catch (_: Exception) { return }
        try {
            if (uri != null) {
                val sb = StringBuilder("GET $uri $ver\r\n")
                for (l in headers) {
                    if (l.lowercase().startsWith("x-online-host") || l.lowercase().startsWith("proxy-")) continue
                    sb.append(l).append("\r\n")
                }
                sb.append("\r\n")
                up.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1) + rest)
            } else {
                up.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                up.getOutputStream().flush()
            }
            directBytes++
            pipe(client, up)
        } catch (_: Exception) { }
    }

    private fun directRaw(client: Socket, host: String, port: Int) {
        directBytes++
        val up = try { newSocket(host, port) } catch (_: Exception) { return }
        pipe(client, up)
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
