package com.cpi.direct

import android.content.Context
import java.io.File
import kotlin.concurrent.thread

/**
 * v106：整机接管模式下的 tun2socks 执行器。
 *
 * 架构：tun（本服务持有）→ hev-socks5-tunnel 把每个 TCP/UDP 流拆出来 → 转给本地 SOCKS5
 * （127.0.0.1:7079，就是 FreeProxy 的 socks5 入口）→ FreeProxy 按规则决定走联通网关还是直连。
 *
 * 这样不认系统代理的 App（云盘、微信等）也能被接管；之前把它们直接丢包，所以表现为「连上没网」。
 * hev 的 native 库由 CI 解包 AAR 放进 jniLibs；本地缺库时这里只会抛错并回退到「只处理 DNS」。
 */
object HevTunnel {

    @Volatile
    private var running = false

    fun isRunning(): Boolean = try {
        running && hev.htproxy.TProxyService.TProxyIsRunning()
    } catch (_: Throwable) {
        false
    }

    /** @return 是否成功拉起（hev 内部起 work 线程后立刻返回，IsRunning 才是真状态）。 */
    fun start(ctx: Context, tunFd: Int, mtu: Int = 1500): Boolean {
        if (running) return true
        return try {
            // v133：先清残留 —— 上一个会话的 hev 线程可能还占着 is_running=1，
            // 新会话 TProxyStartService 会直接返回 false（日志里的 ok=false）且不写任何日志。
            runCatching { hev.htproxy.TProxyService.TProxyStopService() }
            var wait = 0
            while (wait < 10 && runCatching { hev.htproxy.TProxyService.TProxyIsRunning() }.getOrDefault(false)) {
                Thread.sleep(120); wait++
            }
            val cfg = File(ctx.filesDir, "hev.yaml")
            val logF = File(ctx.filesDir, "hev.log")
            // v133：不删日志文件（旧线程会继续写已删除 inode，导致永远看不到 hev: 行），改追加分隔
            runCatching {
                logF.appendText("\n---- ${java.text.SimpleDateFormat("HH:mm:ss").format(java.util.Date())} 新会话 ----\n")
            }
            cfg.writeText(
                """
                tunnel:
                  mtu: $mtu
                  ipv4: 198.18.0.1
                socks5:
                  port: ${FreeProxy.SOCKS5_PORT}
                  address: 127.0.0.1
                  udp: 'udp'
                misc:
                  log-file: ${logF.absolutePath}
                  log-level: debug
                """.trimIndent()
            )
            thread(name = "hev-main") {
                try {
                    val ok = hev.htproxy.TProxyService.TProxyStartService(cfg.absolutePath, tunFd)
                    running = false
                    FreeProxy.log(if (ok) "I" else "E",
                        "hev 服务接口返回（ok=$ok）—— 注意：这是 JNI 异步返回，不代表隧道退出")
                    // v122：hev 退出后把它自己的日志搬进 App 日志 —— 秒退原因一目了然
                    val lines = runCatching { logF.readLines().takeLast(30) }.getOrDefault(emptyList())
                    lines.forEach { FreeProxy.log("D", "hev: $it") }
                } catch (t: Throwable) {
                    running = false
                    FreeProxy.log("E", "hev 运行失败：${t.javaClass.simpleName}: ${t.message}")
                }
            }
            // v127：hev 是异步起线程的 —— 轮询 2 秒确认它真的活着（秒退 = 配置/环境问题）
            var alive = false
            for (i in 1..8) {
                Thread.sleep(250)
                alive = try { hev.htproxy.TProxyService.TProxyIsRunning() } catch (_: Throwable) { false }
                if (!alive) break
            }
            FreeProxy.log(
                if (alive) "I" else "E",
                if (alive) "hev tun2socks 已启动：tun → SOCKS5 127.0.0.1:${FreeProxy.SOCKS5_PORT} → 规则分流"
                else "hev tun2socks 秒退（原因见上方 hev: 行）—— 回退为「只处理 DNS」模式"
            )
            alive
        } catch (t: Throwable) {
            FreeProxy.log("E", "hev 动态库不可用（${t.javaClass.simpleName}: ${t.message}），回退为「只处理 DNS」模式")
            false
        }
    }

    /** v131：hev 自己的日志快照 —— 由看门狗在判定退出时调用，避免只在启动瞬间 dump 到空日志。 */
    fun dumpLog(ctx: android.content.Context, tag: String = "hev") {
        try {
            val f = File(ctx.filesDir, "hev.log")
            if (!f.exists()) { FreeProxy.log("E", "$tag: 无日志文件（hev 未写入）"); return }
            val lines = f.readLines().takeLast(40)
            lines.forEach { FreeProxy.log("D", "$tag: $it") }
        } catch (t: Throwable) {
            FreeProxy.log("E", "$tag 日志读取失败：${t.message}")
        }
    }

    fun stop() {
        if (!running) return
        try { hev.htproxy.TProxyService.TProxyStopService() } catch (_: Throwable) {}
        running = false
        FreeProxy.log("I", "hev 已停止")
    }
}
