package com.easytier.special

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.easytier.jni.EasyTierJNI
import kotlin.concurrent.thread

/** Android VpnService：建立 TUN 并把 fd 交给 EasyTier JNI，无需 root */
class EtVpnService : VpnService() {
    companion object {
        private const val TAG = "EtVpnService"
        const val EXTRA_IPV4 = "ipv4_address"
        const val EXTRA_CIDRS = "proxy_cidrs"
        const val EXTRA_INSTANCE = "instance_name"
        private const val ACTION_CLOSE = "et_vpn_close"
        private const val CHANNEL_ID = "easytier_car_vpn"
        private const val NOTIFY_ID = 2001

        /**
         * VpnService 会被系统 Vpn 组件绑定，单纯 stopService() 不会触发 onDestroy()，
         * TUN 因此留着不关。必须显式发一个动作给 onStartCommand，在其中关闭 fd。
         */
        fun close(ctx: Context) {
            try {
                val i = Intent(ctx, EtVpnService::class.java).setAction(ACTION_CLOSE)
                ctx.startService(i)
            } catch (t: Throwable) {
                Log.w(TAG, "下发 VPN 关闭指令失败: ${t.message}")
            }
        }
    }

    private var vpnInterface: ParcelFileDescriptor? = null
    private var running = false

    /** 防止"正在 establish 时被要求关闭"的竞态：关闭请求后即使 TUN 刚建好也要立刻撤销 */
    @Volatile
    private var closeRequested = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        CrashLog.install(this)
        if (intent?.action == ACTION_CLOSE) {
            CrashLog.i("VPN 收到显式关闭指令，立即关闭 TUN")
            closeVpn()
            try {
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
            } catch (t: Throwable) {
                CrashLog.w("VPN 移除前台通知失败: ${t.message}")
            }
            stopSelf()
            return START_NOT_STICKY
        }
        // 新建 TUN：重置上一轮的关闭标记
        closeRequested = false
        val ipv4 = intent?.getStringExtra(EXTRA_IPV4)
        val cidrs = intent?.getStringArrayListExtra(EXTRA_CIDRS) ?: arrayListOf()
        val inst = intent?.getStringExtra(EXTRA_INSTANCE) ?: ConfigStore.INSTANCE_NAME

        CrashLog.i("VPN onStartCommand ipv4=$ipv4 cidrs=$cidrs inst=$inst")
        if (ipv4.isNullOrBlank()) {
            CrashLog.w("VPN 缺少 IPv4 参数，不启动")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // 车机 ROM 常裁剪通知服务，startForeground 抛异常会直接闪退 → 必须兜住
        try {
            startAsForeground()
        } catch (t: Throwable) {
            CrashLog.e("VPN startForeground 失败（不影响 TUN）: ${t.message}")
        }

        thread(name = "et-vpn-setup") {
            try {
                CrashLog.flowBegin("VPN_SETUP")
                setup(ipv4, cidrs, inst)
                CrashLog.flowEnd("VPN_SETUP")
            } catch (t: Throwable) {
                val sw = java.io.StringWriter()
                t.printStackTrace(java.io.PrintWriter(sw))
                CrashLog.e("建立 VPN 失败: ${t.message}\n$sw")
                stopSelf(startId)
            }
        }
        return START_STICKY
    }

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "EasyTier 特别版", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle("EasyTier 已连接")
            .setContentText("虚拟组网运行中")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        startForeground(NOTIFY_ID, n)
        CrashLog.i("VPN 前台服务已启动")
    }

    private fun setup(ipv4: String, cidrs: List<String>, inst: String) {
        val parts = ipv4.split("/")
        val ip = parts[0]
        val prefix = if (parts.size == 2) parts[1].toInt() else 24
        CrashLog.i("VPN builder: ip=$ip prefix=$prefix mtu=1400")

        val magicDns = try { ConfigStore(this).magicDns } catch (t: Throwable) { false }
        val b = Builder()
            .setSession("EasyTier")
            .setMtu(1400)
            .addAddress(ip, prefix)
        // 魔法 DNS 必须让系统解析器把 *.et.net 的查询送到 100.100.100.101；
        // 排在公共 DNS 前面（部分 ROM 只用首个），公共 DNS 留作兜底，不影响普通域名解析。
        if (magicDns) {
            b.addDnsServer("100.100.100.101")
            CrashLog.i("VPN 魔法 DNS 已启用，首选 DNS=100.100.100.101")
        }
        // 只做 IPv4；车机 ROM 对 allowFamily(AF_INET6) 支持不一，去掉降低兼容风险
        b.addDnsServer("223.5.5.5")
        b.addDnsServer("114.114.114.114")

        // 只把组网代理网段加入路由，避免劫持车机全部流量
        val safeCidrs = cidrs.filter { it.contains("/") }
        if (safeCidrs.isEmpty()) {
            b.addRoute("10.126.126.0", 24)
        } else {
            safeCidrs.forEach { c ->
                val p = c.split("/")
                if (p.size == 2) {
                    try {
                        val plen = p[1].toInt()
                        val norm = networkAddress(p[0], plen)
                        b.addRoute(norm, plen)
                        CrashLog.i("VPN 添加路由 $norm/$plen")
                    } catch (e: Exception) {
                        CrashLog.w("VPN 无效路由 $c: ${e.message}")
                    }
                }
            }
        }

        CrashLog.i("VPN establish() 调用前")
        vpnInterface = b.establish()
        if (vpnInterface == null) {
            CrashLog.e("VPN establish() 返回 null：VPN 权限未授予/被撤销/车机已有其他 VPN")
            return
        }
        val fd = vpnInterface!!.fd
        CrashLog.i("VPN TUN 建立成功 fd=$fd ip=$ipv4")
        if (closeRequested) {
            CrashLog.w("TUN 建立期间收到关闭指令，立刻撤销 fd=$fd")
            vpnInterface?.close()
            vpnInterface = null
            return
        }

        // 关键：setTunFd 是 JNI 调用，native panic 会 abort 进程，打点便于定位
        CrashLog.i("VPN setTunFd 调用前 inst=$inst fd=$fd")
        val r = EasyTierJNI.setTunFd(inst, fd)
        CrashLog.i("VPN setTunFd($inst, $fd) => $r")
        running = true

        while (running) {
            Thread.sleep(2000)
        }
        CrashLog.i("VPN TUN 循环结束")
    }

    /** Android addRoute 只接受网络地址：10.126.126.88 -> 10.126.126.0 */
    private fun networkAddress(ip: String, prefix: Int): String {
        val seg = ip.split(".").map { it.toIntOrNull() ?: 0 }
        if (seg.size != 4) return ip
        val addr = (seg[0] shl 24) or (seg[1] shl 16) or (seg[2] shl 8) or seg[3]
        val mask = if (prefix <= 0) 0 else (0xFFFFFFFF.toInt() shl (32 - prefix))
        val net = addr and mask
        return "${(net shr 24) and 0xFF}.${(net shr 16) and 0xFF}.${(net shr 8) and 0xFF}.${net and 0xFF}"
    }

    private fun closeVpn() {
        closeRequested = true
        running = false
        try {
            vpnInterface?.close()
        } catch (e: Exception) {
            CrashLog.w("关闭 TUN 异常: ${e.message}")
        }
        vpnInterface = null
    }

    override fun onDestroy() {
        CrashLog.i("VPN onDestroy")
        closeVpn()
        super.onDestroy()
    }

    override fun onRevoke() {
        CrashLog.w("VPN 权限被撤销 onRevoke")
        closeVpn()
        stopSelf()
        super.onRevoke()
    }
}
