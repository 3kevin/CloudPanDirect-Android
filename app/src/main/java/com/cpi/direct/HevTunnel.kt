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

    /** @return 是否成功拉起（拉起后会阻塞在 hev 内部循环，所以放在独立线程）。 */
    fun start(ctx: Context, tunFd: Int, mtu: Int = 1500): Boolean {
        if (running) return true
        return try {
            val cfg = File(ctx.filesDir, "hev.yaml")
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
                  log-level: warn
                """.trimIndent()
            )
            thread(name = "hev-main") {
                try {
                    val ok = hev.htproxy.TProxyService.TProxyStartService(cfg.absolutePath, tunFd)
                    running = false
                    FreeProxy.log(if (ok) "I" else "E", "hev 主循环退出（${if (ok) "正常" else "异常"}）")
                } catch (t: Throwable) {
                    running = false
                    FreeProxy.log("E", "hev 运行失败：${t.javaClass.simpleName}: ${t.message}")
                }
            }
            Thread.sleep(400)
            val ok = try { hev.htproxy.TProxyService.TProxyIsRunning() } catch (_: Throwable) { false }
            running = ok
            FreeProxy.log(
                if (ok) "I" else "E",
                if (ok) "hev tun2socks 已启动：tun → SOCKS5 127.0.0.1:${FreeProxy.SOCKS5_PORT} → 规则分流"
                else "hev tun2socks 未就绪，回退为「只处理 DNS」模式（非代理 App 仍会断网）"
            )
            ok
        } catch (t: Throwable) {
            FreeProxy.log("E", "hev 动态库不可用（${t.javaClass.simpleName}: ${t.message}），回退为「只处理 DNS」模式")
            false
        }
    }

    fun stop() {
        if (!running) return
        try { hev.htproxy.TProxyService.TProxyStopService() } catch (_: Throwable) {}
        running = false
        FreeProxy.log("I", "hev 已停止")
    }
}
