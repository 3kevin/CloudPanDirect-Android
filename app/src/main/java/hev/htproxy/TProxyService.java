package hev.htproxy;

/**
 * 纯壳类：hev-socks5-tunnel 的 .so 在 JNI_OnLoad 里用 RegisterNatives 绑定到
 * 「hev.htproxy.TProxyService」这个固定类名与方法签名上，所以包名/类名/方法名一个都不能改，
 * 否则运行期会抛 UnsatisfiedLinkError。
 *
 * 只用到：TProxyStartService(config 路径, tun fd)（内部阻塞跑循环）、TProxyStopService、TProxyIsRunning。
 */
public final class TProxyService {
    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    private TProxyService() {}

    public static native boolean TProxyStartService(String config_path, int fd);

    public static native boolean TProxyStopService();

    public static native boolean TProxyIsRunning();

    public static native long[] TProxyGetStats();
}
