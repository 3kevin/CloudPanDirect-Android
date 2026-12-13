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
 * 免流代理核心（忠实移植 iOS RuleEngine 模型，v24 审计修复版）：
 *  - HTTP(80)：命中规则 → TCP 连 http 网关 153.3.236.22:443，首行改写绝对 URI +
 *    Host: 153.3.236.22 + X-T5-Auth，删除 Host/X-Online-Host/X-T5-Auth（iOS core.http）
 *  - HTTPS(CONNECT)：命中规则 → CONNECT host:port@pathHost → 网关池轮换（iOS core.https + 网关池）
 *  - 未命中 / 苹果域名 → passthrough 直连（iOS passthrough；CONNECT 直连前先回 200）
 *  - 网关 200 应答完整读取到 \r\n\r\n；管道前清除 soTimeout（长连接不被误杀）
 *  - 字节按 pipe 实际转发量计数
 */
object FreeProxy {
    /** v120：构建标记 —— 打进日志里，用于确认设备上跑的到底是哪一版代码。 */
    const val BUILD_TAG = "v120"
    const val SOCKS5_PORT = 7079
    /** v115：HTTP 代理端口可降级（7078 被占时依次试 7080/7081），实际值在 start 后确定。 */
    var HTTP_PORT = 7078

    private val DIRECT = listOf("apple.com", "icloud.com", "mzstatic.com")
    private const val SKIP_MS = 60_000L

    @Volatile var lanShare = false
    @Volatile var takeOverAll = true
    @Volatile var dropQuic = false
    @Volatile var running = false
    @Volatile var config: FreeConfig = FreeConfig.pan()

    // 流量计数：多 pipe 线程并发累加，必须原子（移植 v98 的 connectionCount 修复）
    val gatewayBytes = java.util.concurrent.atomic.AtomicLong(0)
    val directBytes = java.util.concurrent.atomic.AtomicLong(0)

    @Volatile var protectSocket: ((java.net.Socket) -> Unit)? = null
    @Volatile var protectDatagramSocket: ((DatagramSocket) -> Unit)? = null
    @Volatile var resolveHost: ((String) -> java.net.InetAddress?)? = null

    private val skip = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** v116：目标级网关失败缓存（对齐 iOS GatewaySkipCache）——某目标被网关拒过，5 分钟内不再白等。 */
    private val targetSkip = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun targetSkipped(host: String, port: Int): Boolean {
        val until = targetSkip["$host:$port"] ?: return false
        if (System.currentTimeMillis() > until) { targetSkip.remove("$host:$port"); return false }
        return true
    }

    /** v116：对齐 iOS GatewayPortPolicy —— 443、80、8000-8999 可借网关，其余端口直连。 */
    private fun gatewayPortAllowed(port: Int): Boolean =
        port == 443 || port == 80 || port in 8000..8999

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

    fun resetTraffic() { gatewayBytes.set(0); directBytes.set(0); hostStats.clear() }

    /** v129：探测本机所有 IPv4 地址（含热点网卡）—— 热点客户端的代理地址按这个填，
     *  不再写死 172.20.10.1（安卓各 ROM 热点网段不同：192.168.112.x / 172.20.10.x 都有）。 */
    fun lanAddresses(): List<String> {
        val out = mutableListOf<String>()
        try {
            val en = java.net.NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is java.net.Inet4Address && !a.isLoopbackAddress) {
                        out.add("${ni.name} ${a.hostAddress}")
                    }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    /** v105：四步自检，把「到底断在哪」直接写进日志。
     *  1=DNS 2=直连出网 3=本地代理端口 4=网关 CONNECT 握手（deep=true 时逐个网关试） */
    fun selfTest(deep: Boolean = false) {
        thread(name = "selftest") {
            try { Thread.sleep(800) } catch (_: InterruptedException) {}
            log("I", "自检开始（1=DNS 2=直连 3=本地代理 4=网关握手）")
            val ip = try { DnsKit.resolve("www.baidu.com") } catch (_: Exception) { null }
            log(if (ip != null) "I" else "E", "自检1 DNS：www.baidu.com → ${ip?.hostAddress ?: "失败"}")
            if (ip != null) {
                try {
                    val s = Socket(); protectSocket?.invoke(s)
                    s.connect(InetSocketAddress(ip, 443), 6000); s.close()
                    log("I", "自检2 直连：${ip.hostAddress}:443 ✔")
                } catch (e: Exception) {
                    log("E", "自检2 直连：${ip.hostAddress}:443 ✘ ${e.message}")
                }
            }
            try {
                val s = Socket(); s.connect(InetSocketAddress("127.0.0.1", HTTP_PORT), 2000); s.close()
                log("I", "自检3 本地代理 127.0.0.1:$HTTP_PORT ✔")
            } catch (e: Exception) {
                log("E", "自检3 本地代理 127.0.0.1:$HTTP_PORT ✘ ${e.message}")
            }
            val host = config.matchHosts.firstOrNull()
            if (host == null) {
                log("E", "自检4 跳过：规则表为空")
            } else if (!deep) {
                log("I", "自检4 跳过：点「自检」按钮才会逐个网关握手")
            } else {
                var ok = 0
                for (ep in config.gateways) {
                    try {
                        val gw = Socket(); protectSocket?.invoke(gw)
                        gw.connect(InetSocketAddress(InetAddress.getByName(ep.host), 443), 5000)
                        gw.soTimeout = 5000
                        // v131：自检握手必须和正式路径一致（裸请求行，零客户端头）——
                // 旧版带了 Host 头，而网关见非空 Host 必 403（iOS GatewayHandshake 注释明写），
                // 于是自检永远显示 0/6 网关可用，实际正式路径 39 次成功，自检一直在骗人。
                val suffix = config.suffixes.firstOrNull() ?: config.pathHost
                val idh0 = config.identityHeaders
                val req = if (idh0.isNullOrEmpty()) {
                    "CONNECT $host:443@$suffix HTTP/1.1\r\n\r\n"
                } else {
                    "CONNECT $host:443 HTTP/1.1\r\n" +
                        idh0.joinToString("") { if (it.endsWith("\r\n")) it else "$it\r\n" } + "\r\n"
                }
                        gw.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1)); gw.getOutputStream().flush()
                        val line = java.io.BufferedReader(java.io.InputStreamReader(gw.getInputStream())).readLine()
                        gw.close()
                        val good = line?.contains(" 200") == true
                        if (good) ok++
                        log(if (good) "I" else "E", "自检4 ${ep.name}(${ep.host}) → ${line ?: "无响应"}")
                    } catch (e: Exception) {
                        log("E", "自检4 ${ep.name}(${ep.host}) ✘ ${e.message}")
                    }
                }
                log(if (ok > 0) "I" else "E", "自检4 小计：$ok/${config.gateways.size} 个网关可握手")
            }
            log("I", "自检结束")
        }
    }

    private fun gwSkipped(host: String): Boolean {
        val until = skip[host] ?: return false
        if (System.currentTimeMillis() > until) { skip.remove(host); return false }
        return true
    }

    /** v110：域名直连名单（按方案存 SharedPreferences），网关 403 自动收录。 */
    @Volatile var activeKind = "pan"
    @Volatile var scopeMatchedOnly = false
    @Volatile var appContext: android.content.Context? = null

    fun allowlist(): Set<String> {
        val c = appContext ?: return emptySet()
        return c.getSharedPreferences("allowlist", 0).getStringSet(activeKind, emptySet()) ?: emptySet()
    }

    private fun editAllowlist(domain: String, add: Boolean): Boolean {
        val c = appContext ?: return false
        val p = c.getSharedPreferences("allowlist", 0)
        val set = LinkedHashSet(p.getStringSet(activeKind, emptySet()) ?: emptySet())
        val d = domain.trim().removePrefix("*.").lowercase()
        val ok = if (add) set.add(d) else set.remove(d)
        if (ok) p.edit().putStringSet(activeKind, set).apply()
        return ok
    }

    fun allowlistAdd(domain: String) = editAllowlist(domain, true)
    fun allowlistRemove(domain: String) = editAllowlist(domain, false)

    fun allowlistAutoAdd(host: String) {
        if (editAllowlist(host, true)) {
            log("I", "GATEWAY403 已把 $host 记入直连名单（下次直接走直连）")
        }
    }

    /** v110：TCP 握手延迟（毫秒），「测延迟」按钮写入；选路时把延迟低的排前面。 */
    fun measureAllGateways() {
        thread(name = "gw-latency") {
            log("I", "延迟测试开始（${config.gateways.size} 个网关，每个最多等 5 秒）")
            for (ep in config.gateways) {
                val t0 = System.currentTimeMillis()
                try {
                    val s = Socket(); protectSocket?.invoke(s)
                    s.connect(InetSocketAddress(InetAddress.getByName(ep.host), 443), 5000)
                    s.close()
                    val ms = (System.currentTimeMillis() - t0).toInt()
                    gatewayLatency[ep.host] = ms
                    log("I", "延迟 ${ep.name}(${ep.host}) = ${ms}ms")
                } catch (e: Exception) {
                    gatewayLatency[ep.host] = -1
                    log("E", "延迟 ${ep.name}(${ep.host}) ✘ ${e.message}")
                }
            }
            log("I", "延迟测试完成")
        }
    }

    /** v121：按域名统计免流/直连的连接数与字节 —— 让「哪些域名网关真的收」一目了然。 */
    class HostStat {
        val gwCount = java.util.concurrent.atomic.AtomicInteger()
        val gwBytes = java.util.concurrent.atomic.AtomicLong()
        val dirCount = java.util.concurrent.atomic.AtomicInteger()
        val dirBytes = java.util.concurrent.atomic.AtomicLong()
    }
    val hostStats = java.util.concurrent.ConcurrentHashMap<String, HostStat>()

    private fun stat(host: String): HostStat = hostStats.getOrPut(host.lowercase()) { HostStat() }
    fun statGwStart(host: String) { stat(host).gwCount.incrementAndGet() }
    fun statGwBytes(host: String, n: Int) { stat(host).gwBytes.addAndGet(n.toLong()) }
    fun statDirStart(host: String) { stat(host).dirCount.incrementAndGet() }
    fun statDirBytes(host: String, n: Int) { stat(host).dirBytes.addAndGet(n.toLong()) }
    fun resetHostStats() { hostStats.clear() }

    /** v128：监听协议显式化 —— 旧版用 loopbackOnly 参数既控制绑定地址又控制协议解析，
     *  导致局域网监听（false）错走 SOCKS5 解析，HTTP 代理请求全成乱码；热点共享从来没真正工作过。 */
    private enum class Proto { HTTP, SOCKS5 }

    fun start(lan: Boolean) {
        if (running) return
        lanShare = lan
        running = true
        // v128：SOCKS5 固定回环；HTTP 代理 lanShare 开 → 绑 0.0.0.0（覆盖回环+局域网），
        // 关 → 仅 127.0.0.1。单监听，不再出现双绑 EADDRINUSE 静默失败。
        thread(name = "socks5") { serve(SOCKS5_PORT, "127.0.0.1", Proto.SOCKS5) }
        thread(name = "http") { serveWithFallback() }
        log("I", "免流代理已启动：隧道=${config.name} · 热点共享=${if (lan) "开（0.0.0.0:$HTTP_PORT）" else "关"}")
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

    /** 出站 Socket：域名经 DnsKit 解析；connect 前尝试 protect；读超时 15s（握手期），管道前清零。
     *  v104：IPv4 优先、逐个地址重试 —— 旧版只连第一个地址，拿到失效 A 记录或 IPv6 就整条会话失败。 */
    private fun newSocket(host: String, port: Int): Socket {
        val list: List<InetAddress> = if (host.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"))) {
            listOf(InetAddress.getByName(host))
        } else {
            val one = resolveHost?.invoke(host)
            if (one != null) listOf(one)
            else InetAddress.getAllByName(host).sortedBy { if (it is java.net.Inet4Address) 0 else 1 }
        }
        var last: Exception? = null
        for (addr in list) {
            val s = Socket()
            try {
                protectSocket?.invoke(s)
                s.connect(InetSocketAddress(addr, port), 8000)
                s.soTimeout = 15000
                return s
            } catch (e: Exception) {
                last = e
                try { s.close() } catch (_: Exception) {}
            }
        }
        throw last ?: java.net.ConnectException("无法连接 $host:$port")
    }

    /** v128：监听协议显式化。旧版两个致命问题：
     *  ① loopback(127.0.0.1:7078) 与局域网(0.0.0.0:7078) 双绑同一端口 —— 第二个 EADDRINUSE 被静默吞掉；
     *  ② 局域网监听的 loopbackOnly=false 被当成 lanHttp=false → 错走 SOCKS5 解析。
     *  结果：热点共享从来没真正工作过。现在单监听 + 显式协议。 */
    private fun serve(port: Int, bindHost: String, proto: Proto) {
        serveBindLoop(port, bindHost, proto)
    }

    private fun serveWithFallback() {
        val bind = if (lanShare) "0.0.0.0" else "127.0.0.1"
        for (p in intArrayOf(HTTP_PORT, 7080, 7081)) {
            if (p == SOCKS5_PORT) continue
            if (serveBindLoop(p, bind, Proto.HTTP)) {
                if (p != HTTP_PORT) {
                    HTTP_PORT = p
                    log("I", "端口 7078 被占用，HTTP 代理改用 $p（系统代理同步更新）")
                }
                return
            }
        }
        log("E", "7078/7080/7081 全部监听失败，HTTP 代理没起来 —— 走系统代理的 App 会断网")
    }

    private fun serveBindLoop(port: Int, bindHost: String, proto: Proto): Boolean {
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName(bindHost), port))
            synchronized(servers) { servers.add(ss) }
            while (running) {
                val client = try { ss.accept() } catch (_: Exception) { return true }
                thread { handle(client, proto) }
            }
            return true
        } catch (e: Exception) {
            log("E", "端口 $port 监听失败：${e.message}")
            return false
        }
    }

    private fun handle(client: Socket, proto: Proto) {
        try {
            when (proto) {
                Proto.HTTP -> handleHttpProxy(client)
                Proto.SOCKS5 -> handleSocks5(client)
            }
        } catch (e: Exception) {
            log("E", "会话异常：${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    // ---------- SOCKS5（备用入口） ----------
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
                // v113：整机接管下 App 连的是 IP —— 443 先嗅 TLS ClientHello 的 SNI 还原域名再分流
                var host2 = host
                var sniffed: ByteArray? = null
                if (host.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) && port == 443) {
                    val sni = sniffSni(client)
                    if (sni != null) { host2 = sni.first; sniffed = sni.second }
                }
                route(client, host2, port, isConnect = true, uri = null, ver = "HTTP/1.1",
                      headers = emptyList(), rest = sniffed ?: ByteArray(0), head = ByteArray(0))
            }
            3 -> udpAssociate(client, out)
            else -> client.close()
        }
    }

    /** UDP ASSOCIATE 转发（DNS 等）。 */
    private fun udpAssociate(client: Socket, out: DataOutputStream) {
        val relay = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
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

    // ---------- HTTP 代理入口 ----------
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
            route(client, h, p, isConnect = true, uri = null, ver = ver,
                  headers = lines.drop(1), rest = rest, head = head)
            return
        }
        val host = lines.firstOrNull { it.lowercase().startsWith("host:") }
            ?.substringAfter(":")?.trim()?.substringBefore(":") ?: hostOf(target)
        val port = portOf(target, 80)
        val uri = if (target.lowercase().startsWith("http://"))
            "/" + target.substringAfter("://").substringAfter('/', missingDelimiterValue = "")
        else target
        route(client, host, port, isConnect = false, uri = uri, ver = ver,
              headers = lines.drop(1), rest = rest, head = head)
    }

    // ---------- 分流决策（对应 iOS RuleEngine.decide） ----------
    private fun route(client: Socket, host: String, port: Int, isConnect: Boolean,
                      uri: String?, ver: String, headers: List<String>, rest: ByteArray,
                      head: ByteArray = ByteArray(0)) {
        // v113：域名归一化 —— 去尾部点、转小写、剔除不可见字符；代理/隧道送来的主机名形态不定
        val h = host.trim().trimEnd('.').lowercase().filter { it.code in 0x21..0x7e }
        // 苹果域名直连（iOS passthrough 白名单）
        if (DIRECT.any { h.endsWith(it) }) {
            log("I", "SESSION $h:$port → 直连（苹果域名）")
            directFlow(client, h, port, isConnect, rest)
            return
        }
        // v110：域名直连名单优先于一切（对齐 iOS DirectAllowlist）。
        if (allowlist().any { h == it || h.endsWith(".$it") }) {
            log("I", "SESSION $h:$port → 直连（直连名单）")
            directFlow(client, h, port, isConnect, rest)
            return
        }
        // v120.1：逐条规则打印判定结果 —— 域名明明在表里却未命中时，这里必然露馅
        var matched = false
        for (raw in config.matchHosts) {
            val r = raw.trim().trimEnd('.').lowercase().filter { c -> c.code in 0x21..0x7e }
            if (h.contains("pan.wo.cn") || h.contains("mijia") || h.contains("baidu")) {
                log("I", "MATCH h.len=${h.length} r='$r' r.len=${r.length} eq=${h == r} ends=${h.endsWith(r)}")
            }
            if (h.endsWith(r) || h == r) { matched = true; break }
        }
        if (!matched) {
            // v116：对齐 iOS gatewayForAll —— 「全部网页流量」下未命中也先借网关试（CONNECT / 明文 HTTP），
            // 网关拒绝（403 等）才回退直连 + 记直连名单 + 目标级 SkipCache 5 分钟。
            // 旧版未命中直接 passthrough，从不试网关 —— 免流占比恒为 0% 的根因。
            if (takeOverAll && !targetSkipped(h, port) && gatewayPortAllowed(port)) {
                log("I", "SESSION $h:$port → 试网关（全部网页流量，未命中也借道）")
                gatewayConnect(client, h, port, headers, rest,
                               plainHead = if (isConnect) null else head,
                               fallbackUri = if (isConnect) null else uri,
                               borrowed = true)
                return
            }
            if (scopeMatchedOnly) {
                // v110：代理范围=仅规则域名 —— 未命中快速拒绝（对齐 iOS 三档语义里的「仅命中规则」）
                log("I", "SESSION $h:$port → 拒绝（代理范围=仅规则域名，未命中）")
                try {
                    client.getOutputStream().write(
                        (if (isConnect) "HTTP/1.1 403 Forbidden\r\n\r\n"
                        else "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    client.getOutputStream().flush()
                } catch (_: Exception) {}
                return
            }
            // iOS：未命中规则 → passthrough 直连（规则表见「生效规则」；云盘默认只 3 个域名）
            log("I", "SESSION $h:$port → 直连（未命中规则 $BUILD_TAG）")
            directFlow(client, h, port, isConnect, rest)
            return
        }
        if (isConnect || port != 80) {
            gatewayConnect(client, h, port, headers, rest)
        } else {
            httpGatewayFlow(client, h, uri ?: "/", ver, headers, rest)
        }
    }

    /** HTTP 免流（iOS core.http 模板）：连 http 网关，首行改写绝对 URI + Host/X-T5-Auth。 */
    private fun httpGatewayFlow(client: Socket, host: String, uri: String, ver: String,
                                headers: List<String>, rest: ByteArray) {
        val gw = try { newSocket(config.httpGateway, config.httpPort) } catch (e: Exception) {
            log("E", "HTTP 网关连接失败：${e.message} → 回退直连 $host:80")
            fallbackDirect(client, host, 80, uri, ver, headers, rest)
            return
        }
        try {
            val sb = StringBuilder()
            sb.append("GET http://").append(host).append(uri).append(" ").append(ver).append("\r\n")
            sb.append("Host: ").append(config.httpGateway).append("\r\n")
            sb.append("X-T5-Auth: ").append(config.auth).append("\r\n")
            for (l in headers) {
                val lower = l.lowercase()
                if (lower.startsWith("host:") || lower.startsWith("x-online-host") ||
                    lower.startsWith("x-t5-auth") || lower.startsWith("proxy-") ||
                    lower.startsWith("connection:") || lower.startsWith("keep-alive:")) continue
                sb.append(l).append("\r\n")
            }
            sb.append("\r\n")
            gw.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1) + rest)
            gw.getOutputStream().flush()
            gw.soTimeout = 0
            log("I", "SESSION http://$host$uri → HTTP网关 ${config.httpGateway}")
            statGwStart(host)
            pipe(client, gw) { n ->
                gatewayBytes.addAndGet(n.toLong())
                statGwBytes(host, n)
            }
        } catch (e: Exception) {
            try { gw.close() } catch (_: Exception) {}
            fallbackDirect(client, host, 80, uri, ver, headers, rest)
        }
    }

    /** HTTPS 免流（iOS core.https + 网关池）：CONNECT host:port@pathHost，删 Host/X-Online-Host。
     *  v116：plainHead/fallbackUri 支持「未命中明文 HTTP 借网关隧道」（对齐 iOS silentTunnel）。
     *  v130：网关轮换 + 后缀轮换（对齐 iOS）——
     *    · 网页端口最多试 3 个网关（非网页端口只试 1 个），403 不立即放弃，换下一个网关再试；
     *    · 每次尝试轮换免流身份后缀（hydownload / h5 / pan.wo.cn），不同网关 ACL 不同，轮换提命中。 */
    private fun gatewayConnect(client: Socket, host: String, port: Int,
                               headers: List<String>, rest: ByteArray,
                               plainHead: ByteArray? = null, fallbackUri: String? = null,
                               borrowed: Boolean = false) {
        val maxAttempts = if (gatewayPortAllowed(port)) minOf(config.gateways.size, 3) else 1
        var attempt = 0
        for (endpoint in config.gateways) {
            if (attempt >= maxAttempts) break
            if (gwSkipped(endpoint.host)) continue
            attempt++
            val gw = try { newSocket(endpoint.host, 443) } catch (_: Exception) {
                skip[endpoint.host] = System.currentTimeMillis() + SKIP_MS
                log("E", "网关 ${endpoint.name} 连接失败，跳过")
                continue
            }
            try {
                // v124：握手字节对齐 iOS GatewayHandshake.connectRequest ——
                //   云盘/反诈：`CONNECT h:p@白名单域名` 裸请求行（DPI 读 @后缀 判免流）
                //   百度：`CONNECT h:p` + Host:153.3.236.22:443 + X-T5-Auth 身份头
                // 关键：**不转发任何客户端头**（UA/Accept 等）——旧版把整个浏览器头塞进 CONNECT，
                // DPI 模式匹配失败 → 403 → 全部直连；iOS 是裸请求行，任意域名网关都收。
                val req = StringBuilder()
                req.append("CONNECT ").append(host).append(":").append(port)
                // v130：身份后缀按尝试次数轮换（各网关 ACL 不同）
                val suffix = config.suffixes.takeIf { it.isNotEmpty() }
                    ?.let { it[(attempt - 1) % it.size] } ?: config.pathHost
                val idh = config.identityHeaders
                if (idh.isNullOrEmpty() && suffix.isNotEmpty()) {
                    req.append("@").append(suffix)
                }
                req.append(" HTTP/1.1\r\n")
                idh?.forEach { h ->
                    if (h.isNotEmpty()) req.append(if (h.endsWith("\r\n")) h else "$h\r\n")
                }
                req.append("\r\n")
                gw.soTimeout = 5000   // v130：单次网关尝试最多等 5 秒，轮换 3 个也不至于卡死
                gw.getOutputStream().write(req.toString().toByteArray(Charsets.ISO_8859_1)); gw.getOutputStream().flush()
                // 完整读取网关 200 应答头（到 \r\n\r\n），分片到达也不会污染 TLS 流
                val status = readHeadFrom(gw) ?: ""
                if (!status.contains(" 200")) {
                    val line = status.split("\r\n").firstOrNull() ?: "无响应"
                    log("E", "网关 ${endpoint.name} 拒绝（$line）$host:$port（第 $attempt/$maxAttempts 个，后缀 @$suffix）")
                    // v120.2：403 是「目标不在白名单」，网关本身是好的 —— 绝不拉黑网关。
                    // v130：403 也不立即放弃，换下一个网关换后缀再试（iOS 同款轮换）。
                    try { gw.close() } catch (_: Exception) {}
                    if (status.contains("403")) allowlistAutoAdd(host)
                    targetSkip["$host:$port"] = System.currentTimeMillis() + 120_000L
                    continue
                }
                if (plainHead != null) {
                    // v116：明文 HTTP 借网关隧道 —— 隧道建好后把原始请求递进去（对齐 iOS silentTunnel），不能回 200
                    gw.getOutputStream().write(plainHead)
                    if (rest.isNotEmpty()) gw.getOutputStream().write(rest)
                    gw.soTimeout = 0
                    log("I", "SESSION $host:$port → 网关 ${endpoint.name}（明文借道，后缀 @$suffix）")
                    pipe(client, gw) { n -> gatewayBytes.addAndGet(n.toLong()) }
                    return
                }
                client.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
                gw.soTimeout = 0
                // v113：嗅探到的 TLS 首包（ClientHello）要补发给网关，否则 TLS 握手残缺
                if (rest.isNotEmpty()) gw.getOutputStream().write(rest)
                log("I", "SESSION $host:$port → 网关 ${endpoint.name}（第 $attempt 个，后缀 @$suffix）")
                statGwStart(host)
                var gotData = false
                pipe(client, gw) { n ->
                    gotData = true
                    gatewayBytes.addAndGet(n.toLong())
                    statGwBytes(host, n)
                }
                // v126：借道连接 0 字节 = 网关收了 CONNECT 却转不动（如苏州A 对微信目标，
                // 延迟实测 3.4 秒且建立后死掉）。拉黑目标 30 分钟，客户端重连时直接直连 → 有网。
                if (borrowed && !gotData) {
                    targetSkip["$host:$port"] = System.currentTimeMillis() + 30 * 60_000L
                    log("E", "借道 $host:$port 经网关 0 字节传输 —— 已拉黑目标 30 分钟（重连将直连）")
                }
                return
            } catch (e: Exception) {
                try { gw.close() } catch (_: Exception) {}
                skip[endpoint.host] = System.currentTimeMillis() + SKIP_MS
            }
        }
        log("E", "网关轮换完（$maxAttempts 个）仍不通，回退直连 $host:$port")
        fallbackDirect(client, host, port, fallbackUri, "HTTP/1.1", headers, rest)
    }

    private fun fallbackDirect(client: Socket, host: String, port: Int,
                               uri: String?, ver: String, headers: List<String>, rest: ByteArray) {
        val up = try { newSocket(host, port) } catch (_: Exception) {
            log("E", "回退直连失败 $host:$port")
            return
        }
        try {
            if (uri != null) {
                val sb = StringBuilder("GET http://").append(host).append(uri).append(" ").append(ver).append("\r\n")
                for (l in headers) {
                    val lower = l.lowercase()
                    if (lower.startsWith("x-online-host") || lower.startsWith("proxy-")) continue
                    sb.append(l).append("\r\n")
                }
                sb.append("\r\n")
                up.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1) + rest)
            } else {
                up.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                up.getOutputStream().flush()
                if (rest.isNotEmpty()) up.getOutputStream().write(rest)
            }
            up.soTimeout = 0
            statDirStart(host)
            pipe(client, up) { n ->
                directBytes.addAndGet(n.toLong())
                statDirBytes(host, n)
            }
        } catch (_: Exception) { }
    }

    /** passthrough 直连；CONNECT 形态必须先回 200 再管道。rest 是 CONNECT 后已嗅探到的首包（TLS ClientHello），不能丢。 */
    private fun directFlow(client: Socket, host: String, port: Int, isConnect: Boolean, rest: ByteArray) {
        val up = try { newSocket(host, port) } catch (_: Exception) {
            log("E", "直连失败 $host:$port")
            return
        }
        try {
            if (isConnect) {
                client.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                client.getOutputStream().flush()
            }
            if (rest.isNotEmpty()) up.getOutputStream().write(rest)
            up.soTimeout = 0
            statDirStart(host)
            pipe(client, up) { n ->
                directBytes.addAndGet(n.toLong())
                statDirBytes(host, n)
            }
        } catch (_: Exception) { }
    }

    // ---------- 工具 ----------

    /** v113：从 TLS ClientHello 嗅探 SNI。整机接管下 App 连的是 IP，域名只有这里能拿回来。
     *  返回 (SNI 域名, 已读出的首包字节)；读不到/不是 TLS 返回 null。 */
    private fun sniffSni(client: Socket): Pair<String, ByteArray>? {
        try {
            client.soTimeout = 2000
            val buf = java.io.ByteArrayOutputStream()
            val tmp = ByteArray(4096)
            var total = 0
            var need = 5
            while (total < need && total < 16384) {
                val n = try { client.getInputStream().read(tmp) } catch (_: Exception) { return null }
                if (n <= 0) return null
                buf.write(tmp, 0, n); total += n
                val data = buf.toByteArray()
                if (data.size >= 5 && data[0].toInt() == 0x16) {
                    val recLen = ((data[3].toInt() and 0xff) shl 8) or (data[4].toInt() and 0xff)
                    need = 5 + recLen
                }
            }
            val data = buf.toByteArray()
            if (data.size < 11 || data[5].toInt() != 0x01) return null   // 不是 ClientHello
            val hsLen = ((data[6].toInt() and 0xff) shl 16) or
                        ((data[7].toInt() and 0xff) shl 8) or (data[8].toInt() and 0xff)
            var p = 9
            val end = minOf(data.size, 9 + hsLen)
            p += 2 + 32                                                  // client version + random
            if (p >= end) return null
            val sidLen = data[p].toInt() and 0xff; p += 1 + sidLen
            if (p + 2 > end) return null
            val csLen = ((data[p].toInt() and 0xff) shl 8) or (data[p + 1].toInt() and 0xff); p += 2 + csLen
            if (p >= end) return null
            val compLen = data[p].toInt() and 0xff; p += 1 + compLen
            if (p + 2 > end) return null
            val extLen = ((data[p].toInt() and 0xff) shl 8) or (data[p + 1].toInt() and 0xff); p += 2
            val extEnd = minOf(end, p + extLen)
            while (p + 4 <= extEnd) {
                val t = ((data[p].toInt() and 0xff) shl 8) or (data[p + 1].toInt() and 0xff)
                val l = ((data[p + 2].toInt() and 0xff) shl 8) or (data[p + 3].toInt() and 0xff)
                val d0 = p + 4
                if (t == 0x0000 && d0 + 5 <= extEnd) {                    // server_name
                    val nl = ((data[d0 + 3].toInt() and 0xff) shl 8) or (data[d0 + 4].toInt() and 0xff)
                    if (d0 + 5 + nl <= extEnd) {
                        val name = String(data, d0 + 5, nl, Charsets.US_ASCII)
                        // v114：有的客户端 server_name 末尾带 \0 或含大写——不清洗 endsWith 永远失败
                        val clean = name.replace("\u0000", "").trim().lowercase()
                            .filter { it.code in 0x21..0x7e }
                        if (clean.contains('.')) {
                            return clean to data.copyOfRange(0, total)
                        }
                    }
                }
                p = d0 + l
            }
            return null
        } catch (_: Exception) { return null }
    }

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

    /** 从 socket 读完整头部块（到 \r\n\r\n），返回状态行。 */
    private fun readHeadFrom(sock: Socket): String? {
        val buf = ByteArrayOutputStream()
        val tmp = ByteArray(4096)
        while (!String(buf.toByteArray(), Charsets.ISO_8859_1).contains("\r\n\r\n")) {
            val n = try { sock.getInputStream().read(tmp) } catch (_: Exception) { return null }
            if (n <= 0) return null
            buf.write(tmp, 0, n)
            if (buf.size() > 32 * 1024) return null
        }
        return String(buf.toByteArray(), Charsets.ISO_8859_1).split("\r\n").firstOrNull()
    }

    private fun indexOfDoubleCrlf(all: ByteArray): Int? {
        for (i in 0 until all.size - 3) {
            if (all[i] == 13.toByte() && all[i + 1] == 10.toByte() && all[i + 2] == 13.toByte() && all[i + 3] == 10.toByte()) return i
        }
        return null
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

    private fun portOf(target: String, default: Int): Int {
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

    private fun pipe(a: Socket, b: Socket, onBytes: (Int) -> Unit) {
        val t1 = thread { copy(a, b, onBytes) }
        copy(b, a, onBytes)
        try { t1.join(500) } catch (_: InterruptedException) {}
        try { a.close() } catch (_: Exception) {}
        try { b.close() } catch (_: Exception) {}
    }

    private fun copy(src: Socket, dst: Socket, onBytes: (Int) -> Unit) {
        try {
            val inp = src.getInputStream()
            val out = dst.getOutputStream()
            val buf = ByteArray(65536)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                onBytes(n)
            }
            try { dst.shutdownOutput() } catch (_: Exception) {}
        } catch (_: Exception) { }
    }
}
