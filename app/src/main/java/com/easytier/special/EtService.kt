package com.easytier.special

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.LinkedHashSet
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import com.easytier.jni.EasyTierJNI
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

/**
 * 特别版核心服务：
 *  - 前台保活（无 WebView）
 *  - 内嵌 HTTP 服务，浏览器直接操作
 *  - JNI 启停 EasyTier 实例，自动把 TUN 交给 VpnService
 */
class EtService : Service() {
    companion object {
        private const val TAG = "EtService"
        const val PORT = 9090
        private const val CHANNEL_ID = "easytier_car_main"
        private const val NOTIFY_ID = 2000
        private const val ACTION_START = "et_start"
        private const val ACTION_STOP = "et_stop"
        private const val ACTION_CONNECT = "et_connect"
        private const val ACTION_DISCONNECT = "et_disconnect"
        private const val ACTION_RESTART = "et_restart"

        private fun send(ctx: Context, action: String) {
            val i = Intent(ctx, EtService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        /**
         * 路由表：字段与 easytier-cli `route list` 一致，从 collectNetworkInfos 的原始 JSON 解析。
         * 返回 JSONArray，每行一个对象，key 见 MainActivity.showRoutes() 的 keys。
         */
        fun routeTable(): JSONArray {
            val out = JSONArray()
            val svc = instance ?: return out
            val raw = try {
                EasyTierJNI.collectNetworkInfos(16)
            } catch (_: Throwable) {
                null
            }
            if (raw.isNullOrBlank()) return out
            try {
                val root = JSONObject(raw)
                val map = root.optJSONObject("map") ?: return out
                val names = map.keys()
                if (!names.hasNext()) return out
                val inst = map.optJSONObject(names.next()) ?: return out

                // route(peer_id -> route) 与 peer(peer_id -> latency ms)，供下一跳查表
                val routeById = HashMap<Long, JSONObject>()
                val latById = HashMap<Long, Int>()
                val pairs = inst.optJSONArray("peer_route_pairs") ?: inst.optJSONArray("peerRoutePairs")
                if (pairs != null) {
                    for (i in 0 until pairs.length()) {
                        val pair = pairs.optJSONObject(i) ?: continue
                        val r = pair.optJSONObject("route") ?: pair.optJSONObject("peerRoute") ?: continue
                        val pid = jLong(r.opt("peer_id") ?: r.opt("peerId"))
                        routeById[pid] = r
                        val lat = latMs(pair.optJSONObject("peer"))
                        if (lat >= 0) latById[pid] = lat
                    }
                }

                fun ipv4Of(r: JSONObject?): String = if (r == null) "" else inetIp(
                    r.optJSONObject("ipv4_addr") ?: r.optJSONObject("ipv4Addr")
                )
                fun hostOf(r: JSONObject?): String = r?.optString("hostname").takeUnless { it.isNullOrBlank() }
                    ?: "unknown"

                // 本机一行（与 CLI 一致：Local / 延迟 0 / 路径长度 0）
                val my = inst.optJSONObject("my_node_info") ?: inst.optJSONObject("myNodeInfo")
                val selfIp = my?.let {
                    inetIp(it.optJSONObject("virtual_ipv4") ?: it.optJSONObject("virtualIpv4"))
                }
                if (my != null) {
                    val row = JSONObject()
                    row.put("ipv4", selfIp ?: "")
                    row.put("hostname", my.optString("hostname").ifBlank { "Local" })
                    row.put("proxy_cidrs", (my.optJSONArray("proxy_cidrs") ?: my.optJSONArray("proxyCidrs"))?.joinStr(", ") ?: "")
                    row.put("next_hop_ipv4", "-")
                    row.put("next_hop_hostname", "Local")
                    row.put("next_hop_lat", "0")
                    row.put("path_len", "0")
                    row.put("path_latency", "0")
                    row.put("next_hop_ipv4_lat_first", "-")
                    row.put("next_hop_hostname_lat_first", "Local")
                    row.put("path_len_lat_first", "0")
                    row.put("path_latency_lat_first", "0")
                    row.put("version", my.optString("version"))
                    out.put(row)
                }

                val routes = inst.optJSONArray("routes")
                if (routes != null) {
                    for (i in 0 until routes.length()) {
                        val r = routes.optJSONObject(i) ?: continue
                        val pid = jLong(r.opt("peer_id") ?: r.opt("peerId"))
                        val row = JSONObject()
                        row.put("ipv4", ipv4Of(r))
                        row.put("hostname", hostOf(r))
                        row.put(
                            "proxy_cidrs",
                            (r.optJSONArray("proxy_cidrs") ?: r.optJSONArray("proxyCidrs"))?.joinStr(", ") ?: ""
                        )
                        val cost = jLong(r.opt("cost")).toInt()
                        val nextPid = jLong(r.opt("next_hop_peer_id") ?: r.opt("nextHopPeerId"))
                        val next = routeById[nextPid]
                        row.put("next_hop_ipv4", if (cost == 1) "DIRECT" else ipv4Of(next))
                        row.put("next_hop_hostname", if (cost == 1) "DIRECT" else hostOf(next))
                        row.put("next_hop_lat", (latById[nextPid] ?: 0).toString())
                        row.put("path_len", cost.toString())
                        row.put("path_latency", jLong(r.opt("path_latency") ?: r.opt("pathLatency")).toString())

                        val costLat = jLong(r.opt("cost_latency_first") ?: r.opt("costLatencyFirst")).toInt()
                        val nextPidLat = jLong(
                            r.opt("next_hop_peer_id_latency_first") ?: r.opt("nextHopPeerIdLatencyFirst")
                        )
                        val nextLat = routeById[nextPidLat]
                        row.put(
                            "next_hop_ipv4_lat_first",
                            if (costLat == 1) "DIRECT" else ipv4Of(nextLat)
                        )
                        row.put(
                            "next_hop_hostname_lat_first",
                            if (costLat == 1) "DIRECT" else hostOf(nextLat)
                        )
                        row.put("path_len_lat_first", costLat.toString())
                        row.put(
                            "path_latency_lat_first",
                            jLong(
                                r.opt("path_latency_latency_first") ?: r.opt("pathLatencyLatencyFirst")
                            ).toString()
                        )
                        row.put("version", r.optString("version").ifBlank { "unknown" })
                        out.put(row)
                    }
                }
            } catch (t: Throwable) {
                CrashLog.w("解析路由表失败: ${t.message}")
            }
            return out
        }

        private fun JSONArray.joinStr(sep: String): String {
            val parts = ArrayList<String>()
            for (i in 0 until length()) parts.add(optString(i))
            return parts.joinToString(sep)
        }

        // 以下三个为 companion 内的解析副本（成员方法在同伴对象里不可见）
        private fun jLong(v: Any?): Long = when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: 0L
            else -> 0L
        }

        private fun inetIp(o: JSONObject?): String {
            if (o == null) return ""
            val addrObj = o.optJSONObject("address") ?: o
            val num = jLong(addrObj.opt("addr") ?: addrObj.opt("address"))
            if (num == 0L) return ""
            return "${(num shr 24) and 0xFF}.${(num shr 16) and 0xFF}.${(num shr 8) and 0xFF}.${num and 0xFF}"
        }

        private fun latMs(peer: JSONObject?): Int {
            val conns = peer?.optJSONArray("conns") ?: return -1
            var min = Long.MAX_VALUE
            for (i in 0 until conns.length()) {
                val stats = conns.optJSONObject(i)?.optJSONObject("stats") ?: continue
                val us = jLong(stats.opt("latency_us") ?: stats.opt("latencyUs"))
                if (us in 1 until min) min = us
            }
            return if (min == Long.MAX_VALUE) -1 else (min / 1000).toInt()
        }

        /** 自动拉起（Activity 重建 / 保活广播 / 开机）：用户主动停止过就一律不再拉起 */
        fun start(ctx: Context) {
            if (ConfigStore(ctx).userStopped) {
                Log.i(TAG, "用户已主动停止服务，跳过自动拉起")
                return
            }
            send(ctx, ACTION_START)
        }

        /**
         * 用户主动点「停止服务」：必须带 ACTION_STOP 交给 onStartCommand，
         * 直接 stopService 不会执行 doStop()，VPN/JNI 和用户停止标志都不会处理。
         */
        fun stop(ctx: Context) = send(ctx, ACTION_STOP)

        /** App 主页按钮：连接 / 断开 / 重启，只动组网，不杀 HTTP 服务 */
        fun connect(ctx: Context) = send(ctx, ACTION_CONNECT)
        fun disconnect(ctx: Context) = send(ctx, ACTION_DISCONNECT)
        fun restart(ctx: Context) = send(ctx, ACTION_RESTART)

        /** App 主页实时状态（不走 HTTP，直接读运行中服务的内存状态） */
        @Volatile
        private var instance: EtService? = null

        /** 服务是否还活着（供保活广播判断，不依赖内存单例是否被 GC） */
        fun isServiceRunningStatic(): Boolean = instance != null

        fun liveStatus(): JSONObject {
            val svc = instance
            val s = svc?.queryStatus() ?: JSONObject()
            if (!s.has("running")) s.put("running", false)
            if (!s.has("ipv4")) s.put("ipv4", "")
            if (!s.has("peers")) s.put("peers", 0)
            if (!s.has("network_name")) s.put("network_name", "")
            s.put("service_running", svc != null)
            s.put("running", svc?.running == true && s.optBoolean("running", false))
            s.put("vpn", svc?.lastIpv4 != null)
            s.put("configured", svc?.cfg?.isConfigured ?: false)
            s.put(
                "config_hint",
                if (svc?.cfg?.isConfigured == true) "" else (svc?.cfg?.configHint ?: "服务未启动")
            )
            s.put("http_ready", svc?.httpReady ?: false)
            s.put("http_error", svc?.httpError ?: "")
            s.put("local_ip", svc?.getLocalIp() ?: "")
            s.put("uptime_ms", if (svc != null && svc.startedAt > 0) System.currentTimeMillis() - svc.startedAt else 0)
            val err = s.optString("error").ifBlank { svc?.lastError ?: "" }
            s.put("error", err)
            return s
        }

        /** 开机自启时用户没盯着界面，用 toast 告知"已开始自启"，连接结果由服务内再提示一次 */
        private var bootToastPending = false

        /** 开机自启：已授权 VPN 且配置了自动连接才拉起 */
        fun autoStartIfNeeded(ctx: Context) {
            val cfg = ConfigStore(ctx)
            if (cfg.userStopped) {
                Log.i(TAG, "用户曾主动停止服务，开机/升级不自启")
                return
            }
            if (!cfg.autoConnect) {
                Log.i(TAG, "auto_connect=false，跳过自启")
                return
            }
            if (cfg.networkName.isBlank() && cfg.rawToml.isBlank()) {
                Log.i(TAG, "未配置网络，跳过自启")
                return
            }
            // 车机 ROM 可能没有 vpndialogs，prepare() 找不到授权界面。
            // 这里不因 prepare 非 null 就放弃，改为尝试启动，让 establish() 自己判断。
            try {
                val p = VpnService.prepare(ctx)
                if (p != null) Log.w(TAG, "VPN prepare 返回 Intent（可能无授权界面），仍尝试自启")
            } catch (t: Throwable) {
                Log.w(TAG, "VPN prepare 异常，仍尝试自启: ${t.message}")
            }
            bootToastPending = true
            showToast(ctx, "EasyTier 开机自启中，正在连接…")
            start(ctx)
        }

        /** 开机阶段没有界面，用 toast 直接告知用户；Service 起来后由 monitor 补一条连接结果 */
        private fun showToast(ctx: Context, msg: String) {
            try {
                Toast.makeText(ctx.applicationContext, msg, Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                Log.w(TAG, "自启 toast 失败: ${t.message}")
            }
        }
    }

    private lateinit var cfg: ConfigStore
    private var serverSocket: ServerSocket? = null
    private var monitorThread: Thread? = null
    private var running = false
    private var lastIpv4: String? = null
    private var lastCidrs: List<String> = emptyList()
    private var lastError: String? = null
    private var httpError: String? = null
    private var httpReady = false
    private var startedAt = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastSampleRx = 0L
    private var lastSampleTx = 0L
    private var lastSampleAt = 0L
    private var rxSpeed = 0L
    private var txSpeed = 0L

    @Volatile
    private var stopping = false

    // 断网自动重连：健康检查 + 系统网络恢复回调，双重保险
    private val mainHandler = Handler(Looper.getMainLooper())
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var callbackSilenceUntil = 0L
    private var lastReconnectAt = 0L
    private var unhealthyCount = 0
    /** 实例启动时间：组网握手要几秒，这段时间内不做健康检查，避免误判后反复重连 */
    private var instanceStartedAt = 0L
    /** 串行化重启：monitor 线程与网络回调线程可能同时要求重连 */
    private val restartLock = Any()
    @Volatile
    private var restarting = false
    /** 开机自启的连接结果只提示一次：连上显示虚拟 IP，超时显示失败原因 */
    private var bootResultNotified = false
    private var bootResultAt = 0L

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        cfg = ConfigStore(this)
        instance = this
        CrashLog.i("==== EtService onCreate ====")
        startAsForeground()
        // 控制页必须与服务同生命周期：服务一创建就监听端口，
        // 哪怕还没配置、还没连上网络，用户也能进网页填写配置。
        startHttpServer()
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                doStop()
                // 用户主动停止：不要 STICKY，避免系统把服务重新拉起来
                return START_NOT_STICKY
            }
            ACTION_DISCONNECT -> stopEasyTierOnly()
            ACTION_CONNECT -> {
                cfg.userStopped = false
                if (!running) doStart() else startEasyTierInstance()
            }
            ACTION_RESTART -> {
                cfg.userStopped = false
                if (!running) doStart() else restartEasyTier()
            }
            else -> {
                if (cfg.userStopped) {
                    CrashLog.i("用户已主动停止服务，本次自动启动被拦截")
                    stopSelf()
                    // 故意返回 NOT_STICKY：避免刚拦下来又被系统重建
                    return START_NOT_STICKY
                }
                doStart()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "EasyTier 特别版", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val n = builder
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle("EasyTier 特别版")
            .setContentText("控制页 http://127.0.0.1:$PORT")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        startForeground(NOTIFY_ID, n)
    }

    // ---------- 生命周期 ----------

    private fun doStart() {
        if (running) return
        stopping = false
        startedAt = System.currentTimeMillis()
        instanceStartedAt = startedAt
        acquireWakeLock()
        // 承接开机自启的 toast：把 bootToastPending 转为"待提示连接结果"
        if (bootToastPending) {
            bootToastPending = false
            bootResultNotified = false
            bootResultAt = System.currentTimeMillis()
        }
        startMonitor()
        running = true
        CrashLog.i("服务已启动，HTTP 端口 $PORT")
    }

    /**
     * 持有一把不超时的 Partial WakeLock：车机息屏/待机时 CPU 不休眠，
     * 否则 EasyTier 的心跳和 TUN 转发会停，回来就断线。
     * 服务被销毁时必须释放，否则会一直耗电。
     */
    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "easytier:keepalive").apply {
                setReferenceCounted(false)
                acquire()
            }
            CrashLog.i("已持有 WakeLock，防止待机断连")
        } catch (t: Throwable) {
            CrashLog.w("获取 WakeLock 失败: ${t.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun doStop() {
        stopping = true
        CrashLog.i("用户主动停止服务：断开 TUN / JNI 实例并关闭控制服务")
        // 先持久化用户意图，再拆 VPN / 实例，防止 onDestroy 或保活广播在这一瞬间把服务拉回来
        cfg.userStopped = true
        running = false
        // 取消已排队的网络恢复重连，否则服务停掉后 2.5 秒又会被拉起
        mainHandler.removeCallbacksAndMessages(null)
        stopVpn()
        try {
            EasyTierJNI.stopAllInstances()
        } catch (t: Throwable) {
            Log.e(TAG, "停止实例异常", t)
        }
        lastIpv4 = null
        lastCidrs = emptyList()
        monitorThread?.interrupt()
        monitorThread = null
        releaseWakeLock()
        stopSelf()
    }

    /** 只断开 EasyTier 与 VPN，保留控制服务与 HTTP 端口，网页开关可反复切换 */
    private fun stopEasyTierOnly() {
        stopVpn()
        try {
            EasyTierJNI.stopAllInstances()
        } catch (t: Throwable) {
            Log.w(TAG, "停止实例异常", t)
        }
        lastIpv4 = null
        lastCidrs = emptyList()
        lastError = null
    }

    /**
     * 重启实例。要点：
     *  - 串行化，多个触发源同时来时只重启一次；
     *  - JNI stopAllInstances 是异步的，必须等旧实例真的消失再启动，
     *    否则 runNetworkInstance 报 "instance name xxx already exists"，实例起不来又被判不健康。
     */
    private fun restartEasyTier(reason: String = "手动") {
        synchronized(restartLock) {
            if (restarting || stopping || cfg.userStopped) return
            restarting = true
        }
        thread(name = "et-restart") {
            try {
                CrashLog.i("重启 EasyTier（$reason）：停止旧实例")
                try {
                    EasyTierJNI.stopAllInstances()
                } catch (t: Throwable) {
                    Log.w(TAG, "stopAll 异常", t)
                }
                // 轮询等实例真的停掉，最多 4 秒
                val deadline = System.currentTimeMillis() + 4000
                var name: String? = null
                while (System.currentTimeMillis() < deadline) {
                    name = try {
                        val s = EasyTierJNI.listInstances(8)
                        if (s.isNullOrBlank()) null
                        else JSONObject(s).keys().let { k -> if (k.hasNext()) k.next() else null }
                    } catch (t: Throwable) {
                        null
                    }
                    if (name == null) break
                    try {
                        Thread.sleep(200)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
                if (name != null) CrashLog.w("旧实例 $name 4 秒内未停止，仍尝试启动")
                stopVpn()
                lastIpv4 = null
                lastCidrs = emptyList()
                // 重启后重新给一段健康检查宽限期
                instanceStartedAt = System.currentTimeMillis()
                startEasyTierInstance()
            } finally {
                synchronized(restartLock) {
                    restarting = false
                }
            }
        }
    }

    /** JNI 里是否还有实例在跑（启动前查一次，避免重复 runNetworkInstance 报 already exists） */
    private fun anyInstanceAlive(): Boolean {
        return try {
            val s = EasyTierJNI.listInstances(8) ?: return false
            if (s.isBlank()) return false
            val keys = JSONObject(s).keys()
            val alive = keys.hasNext()
            if (alive) CrashLog.i("JNI 已有实例在跑，跳过重复启动")
            alive
        } catch (_: Throwable) {
            false
        }
    }

    private fun startEasyTierInstance(): Boolean {
        // 关键防线：未配置时绝不调用 JNI。Rust core 对空 network_name 会 panic，
        // 跨 extern "C" 边界直接 abort 整个进程，Kotlin 捕获不到 → 表现为闪退。
        if (!cfg.isConfigured) {
            lastError = cfg.configHint.ifBlank { "配置不完整" }
            Log.w(TAG, "配置不完整，跳过实例启动: $lastError")
            return false
        }
        val toml = try {
            cfg.toToml()
        } catch (t: Throwable) {
            lastError = "配置生成失败: ${t.message}"
            Log.e(TAG, lastError!!, t)
            return false
        }
        if (toml.isBlank()) {
            lastError = cfg.configHint.ifBlank { "配置为空" }
            return false
        }
        if (anyInstanceAlive()) {
            lastError = null
            instanceStartedAt = System.currentTimeMillis()
            return true
        }
        try {
            // parseConfig 校验一次；失败时 JNI 会抛异常，这里统一转成状态提示
            CrashLog.i("JNI parseConfig 调用前")
            val pr = EasyTierJNI.parseConfig(toml)
            if (pr != 0) {
                lastError = EasyTierJNI.getLastError() ?: "配置校验失败"
                CrashLog.w("parseConfig => $pr, err=$lastError")
                return false
            }
            CrashLog.i("JNI runNetworkInstance 调用前")
            val r = EasyTierJNI.runNetworkInstance(toml)
            lastError = if (r == 0) null else EasyTierJNI.getLastError()
            CrashLog.i("runNetworkInstance => $r, err=$lastError")
            if (r == 0) instanceStartedAt = System.currentTimeMillis()
            return r == 0
        } catch (t: Throwable) {
            lastError = t.message ?: "启动实例异常"
            CrashLog.e("启动实例异常: ${t.message}")
            return false
        }
    }

    // ---------- 状态监控 ----------

    private fun startMonitor() {
        monitorThread = thread(name = "et-monitor") {
            startEasyTierInstance()
            while (!stopping && !Thread.currentThread().isInterrupted) {
                try {
                    val st = queryStatus()
                    val ip = st.optString("ipv4", "").ifBlank { null }
                    val finalCidrs = LinkedHashSet<String>()
                    // 虚拟网段必须始终加入，否则只有 proxy_cidrs 时 TUN 反而到不了 10.126.126.0/24
                    if (ip != null) cidrFromIpPrefix(ip)?.let { finalCidrs.add(it) }
                    if (cfg.manualRoutesOn) {
                        val mr = cfg.manualRoutes
                        if (mr.isNotEmpty()) {
                            CrashLog.i("使用手动路由网段: $mr")
                            finalCidrs.addAll(mr)
                        }
                    } else {
                        // 自动发现的 proxy_cidrs 里可能包含车机自己的 WiFi/以太网网段，
                        // 这个网段要「宣告出去给别的节点」，但不能再加进本机 TUN 路由，否则会断本地网。
                        val local = localNetworkCidrs()
                        val auto = st.optJSONArray("proxy_cidrs")?.let { arr ->
                            (0 until arr.length()).map { arr.optString(it) }
                        } ?: emptyList()
                        auto.filterNot { c -> local.any { it == c } }.forEach { finalCidrs.add(it) }
                    }
                    val cidrs = finalCidrs.toList()
                    // 穿透模式（no_tun）：不建 TUN、不调 setTunFd，本机流量靠 SOCKS5 代理。
                    // 绝不能在这里 startVpn()，否则又会去申请 VPN 权限，把降级模式打回死循环。
                    val passThrough = cfg.passThroughMode
                    if (!passThrough && ip != null && (ip != lastIpv4 || cidrs != lastCidrs)) {
                        CrashLog.i("网络变化 ipv4=$ip cidrs=$cidrs，重启 VpnService")
                        lastIpv4 = ip
                        lastCidrs = cidrs
                        startVpn(ip, cidrs)
                    }

                    // 健康判定：只看实例在跑且拿到虚拟 IP。
                    // 关键：实例刚启动时 JNI 状态要几秒才同步出来，急于判不健康会反复重启，
                    // 而且 stopAllInstances 是异步的，没停干净就再启动会报 "already exists"，越重启越糟。
                    // 穿透模式没有 TUN，不强求拿到虚拟 IP（smoltcp 栈下 DHCP 分配可能不体现在这里），
                    // 只要实例 running 就视为健康，避免反复重启把组网打断。
                    val runningNow = st.optBoolean("running", false)
                    val now = System.currentTimeMillis()
                    val inGrace = now - instanceStartedAt < 15000L
                    if (runningNow && (ip != null || passThrough)) {
                        unhealthyCount = 0
                    } else if (cfg.autoConnect && cfg.isConfigured && !cfg.userStopped && !inGrace) {
                        unhealthyCount++
                        if (unhealthyCount >= 4 && now - lastReconnectAt > 20000L && !restarting) {
                            val why = when {
                                !runningNow -> "实例未运行"
                                else -> "未获取虚拟 IP"
                            }
                            lastReconnectAt = now
                            unhealthyCount = 0
                            CrashLog.w("健康检查失败（$why），自动重连")
                            restartEasyTier("健康检查")
                        }
                    }
                    if (!st.optBoolean("running", false)) {
                        lastError = st.optString("error").ifBlank { "实例未运行" }
                    }

                    // 开机自启只提示一次结果：连上(有虚拟IP) 或 超过 40 秒仍未连上
                    if (!bootResultNotified && bootResultAt > 0L) {
                        val elapsed = System.currentTimeMillis() - bootResultAt
                        when {
                            runningNow && ip != null -> {
                                bootResultNotified = true
                                showToast("EasyTier 自启成功，虚拟 IP ${ip!!.substringBefore('/')}")
                            }
                            elapsed > 40_000L -> {
                                bootResultNotified = true
                                val why = lastError?.takeIf { it.isNotBlank() } ?: "尚未连上"
                                showToast("EasyTier 自启未连接：$why")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "监控异常", t)
                }
                try {
                    Thread.sleep(2500)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun startVpn(ip: String, cidrs: List<String>) {
        // 不能用 prepare()!=null 拦截：车机 ROM 无 vpndialogs 时 prepare 永远非 null，
        // 但 establish() 在 appops 允许时仍能建 TUN。直接启动，让 EtVpnService 处理。
        try {
            val p = VpnService.prepare(this)
            if (p != null) CrashLog.i("VPN prepare 非 null（无授权界面 ROM），仍启动 VpnService 尝试建 TUN")
        } catch (t: Throwable) {
            CrashLog.w("VPN prepare 异常，仍启动 VpnService: ${t.message}")
        }
        val i = Intent(this, EtVpnService::class.java)
            .putExtra(EtVpnService.EXTRA_IPV4, ip)
            .putStringArrayListExtra(EtVpnService.EXTRA_CIDRS, ArrayList(cidrs))
            .putExtra(EtVpnService.EXTRA_INSTANCE, cfg.instanceName())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i)
        else startService(i)
    }

    private fun stopVpn() {
        // 不能只靠 stopService()：VpnService 被系统绑定，onDestroy() 不一定触发，
        // TUN fd 就不会关闭，界面看着"停了"但 tun0/路由仍在。显式下发关闭动作。
        EtVpnService.close(this)
        try {
            stopService(Intent(this, EtVpnService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "停止 VPN 异常", t)
        }
    }

    /** 服务内提示（monitor 线程调用，须切回主线程弹 toast） */
    private fun showToast(msg: String) {
        mainHandler.post {
            try {
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                Log.w(TAG, "toast 失败: ${t.message}")
            }
        }
    }

    /** 从 JNI 返回的 protobuf-JSON 中解析出网页需要的字段 */
    private fun queryStatus(): JSONObject {
        val out = JSONObject()
        out.put("running", false)
        out.put("error", lastError)
        out.put("version", "2.7.1")
        out.put("network_name", cfg.networkName)
        out.put("peers", 0)
        out.put("rx", 0)
        out.put("tx", 0)
        out.put("peer_list", JSONArray())
        out.put("proxy_cidrs", JSONArray())
        var myIpWithPrefix: String? = null
        var myPeerId = 0L

        val json = try {
            EasyTierJNI.collectNetworkInfos(10)
        } catch (t: Throwable) {
            lastError = t.message ?: "读取状态异常"
            return out
        }
        if (json.isNullOrBlank()) return out

        try {
            val root = JSONObject(json)
            val map = root.optJSONObject("map") ?: return out
            val names = map.keys()
            if (!names.hasNext()) return out
            val inst = map.getJSONObject(names.next())
            val runningInfo = inst.optBoolean("running", false)
            out.put("running", runningInfo)
            if (!runningInfo) {
                out.put("error", inst.optString("error_msg").ifBlank { lastError })
                return out
            }
            lastError = null

            // protobuf-JSON 序列化默认 camelCase，但也可能收到 snake_case，两者都兼容
            val my = inst.optJSONObject("my_node_info") ?: inst.optJSONObject("myNodeInfo")
            my?.let {
                myPeerId = jsonLong(it.opt("peer_id") ?: it.opt("peerId"))
                out.put("hostname", it.optString("hostname"))
                val v = it.optString("version")
                if (v.isNotBlank()) out.put("version", v)
                val vip = it.optJSONObject("virtual_ipv4") ?: it.optJSONObject("virtualIpv4")
                vip?.let { o ->
                    val addrObj = o.optJSONObject("address")
                    val addr = addrObj?.opt("addr")
                    val num = when (addr) {
                        is Number -> addr.toLong()
                        is String -> addr.toLongOrNull() ?: 0L
                        else -> 0L
                    }
                    if (num != 0L) {
                        val ip = "${(num shr 24) and 0xFF}.${(num shr 16) and 0xFF}.${(num shr 8) and 0xFF}.${num and 0xFF}"
                        val plen = o.opt("network_length") ?: o.opt("networkLength")
                        val prefix = when (plen) {
                            is Number -> plen.toInt()
                            is String -> plen.toIntOrNull() ?: 24
                            else -> 24
                        }
                        out.put("ipv4", "$ip/$prefix")
                        myIpWithPrefix = "$ip/$prefix"
                    }
                }
            }

            // 代理路由来自 routes[].proxy_cidrs，不是虚拟 IP 自身网段
            val cidrs = LinkedHashSet<String>()
            val routes = inst.optJSONArray("routes")
            if (routes != null) {
                for (i in 0 until routes.length()) {
                    val r = routes.optJSONObject(i) ?: continue
                    val arr = r.optJSONArray("proxy_cidrs") ?: r.optJSONArray("proxyCidrs")
                    if (arr != null) {
                        for (j in 0 until arr.length()) {
                            val c = arr.optString(j)
                            if (c.isNotBlank()) cidrs.add(c)
                        }
                    }
                }
            }
            if (cidrs.isEmpty() && myIpWithPrefix != null) {
                val p = myIpWithPrefix!!.split("/")
                if (p.size == 2) {
                    val prefix = p[1].toIntOrNull() ?: 24
                    cidrs.add(networkAddress(p[0], prefix))
                }
            }
            out.put("proxy_cidrs", JSONArray(cidrs))

            // 关键：JNI 的 peers[] 只有 peer_id / conns，没有 hostname/IP。
            // 节点信息在 peer_route_pairs[].route，延迟和流量在 peer_route_pairs[].peer.conns[].stats。
            val peers = inst.optJSONArray("peers")
            out.put("peers", peers?.length() ?: 0)
            val list = JSONArray()
            val pairs = inst.optJSONArray("peer_route_pairs") ?: inst.optJSONArray("peerRoutePairs")
            if (pairs != null && pairs.length() > 0) {
                for (i in 0 until pairs.length()) {
                    val pair = pairs.optJSONObject(i) ?: continue
                    val node = nodeObject(
                        pair.optJSONObject("route") ?: continue,
                        pair.optJSONObject("peer"),
                        myPeerId
                    )
                    if (node != null) list.put(node)
                }
            } else if (routes != null) {
                for (i in 0 until routes.length()) {
                    val node = nodeObject(routes.optJSONObject(i) ?: continue, null, myPeerId)
                    if (node != null) list.put(node)
                }
            }
            var totalRx = 0L
            var totalTx = 0L
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                totalRx += jsonLong(o.opt("rx"))
                totalTx += jsonLong(o.opt("tx"))
            }
            out.put("rx", totalRx)
            out.put("tx", totalTx)
            // 实时速度：至少间隔 1 秒采样，UI 刷新和监控线程重复调用也不会乱跳
            val now = System.currentTimeMillis()
            if (lastSampleAt == 0L) {
                lastSampleAt = now
                lastSampleRx = totalRx
                lastSampleTx = totalTx
            } else if (now - lastSampleAt >= 1000) {
                val sec = (now - lastSampleAt) / 1000.0
                val dr = totalRx - lastSampleRx
                val dt = totalTx - lastSampleTx
                rxSpeed = if (dr >= 0) (dr / sec).toLong() else 0L
                txSpeed = if (dt >= 0) (dt / sec).toLong() else 0L
                lastSampleAt = now
                lastSampleRx = totalRx
                lastSampleTx = totalTx
            }
            out.put("rx_speed", rxSpeed)
            out.put("tx_speed", txSpeed)
            out.put("peer_list", list)
        } catch (t: Throwable) {
            Log.w(TAG, "解析状态 JSON 失败", t)
            out.put("error", "解析状态失败: ${t.message}")
        }
        return out
    }

    /** 车机局域网 IP，方便同网段手机/电脑直接访问 9090（WiFi / 以太网都适用） */
    private fun getLocalIp(): String {
        return try {
            val enums = java.net.NetworkInterface.getNetworkInterfaces() ?: return ""
            while (enums.hasMoreElements()) {
                val ni = enums.nextElement()
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val addrs = ni.inetAddresses ?: continue
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is java.net.Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val h = a.hostAddress ?: continue
                        // 跳过 EasyTier 虚拟网卡网段
                        if (!h.startsWith("10.126.") && !h.startsWith("172.31.")) return h
                    }
                }
            }
            ""
        } catch (_: Throwable) {
            ""
        }
    }

    /** 把 10.126.126.88/24 规范化为 10.126.126.0/24，Android addRoute 只接受网络地址 */
    private fun networkAddress(ip: String, prefix: Int): String {
        val seg = ip.split(".").map { it.toIntOrNull() ?: 0 }
        if (seg.size != 4) return ip
        val addr = (seg[0] shl 24) or (seg[1] shl 16) or (seg[2] shl 8) or seg[3]
        val mask = if (prefix <= 0) 0 else (0xFFFFFFFF.toInt() shl (32 - prefix))
        val net = addr and mask
        return "${(net shr 24) and 0xFF}.${(net shr 16) and 0xFF}.${(net shr 8) and 0xFF}.${net and 0xFF}/$prefix"
    }

    private fun cidrFromIpPrefix(s: String): String? {
        val p = s.split("/")
        if (p.size != 2) return null
        val prefix = p[1].toIntOrNull() ?: 24
        return networkAddress(p[0], prefix)
    }

    /** 本机真实网卡网段（WiFi/以太网），用来避免把代理网段重复加进本机 TUN 路由 */
    private fun localNetworkCidrs(): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val enums = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (enums.hasMoreElements()) {
                val ni = enums.nextElement()
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val h = a.hostAddress ?: continue
                        if (h.startsWith("10.126.") || h.startsWith("172.31.")) continue
                        val prefix = ia.networkPrefixLength.toInt()
                        out.add(networkAddress(h, prefix))
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return out.toList()
    }

    private fun jsonLong(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0L
        else -> 0L
    }

    /** 从 Route.ipv4_addr 里取 10.126.126.x */
    private fun ipv4FromInet(o: JSONObject?): String {
        if (o == null) return ""
        val addrObj = o.optJSONObject("address") ?: o
        val num = jsonLong(addrObj.opt("addr") ?: addrObj.opt("address"))
        if (num == 0L) return ""
        return "${(num shr 24) and 0xFF}.${(num shr 16) and 0xFF}.${(num shr 8) and 0xFF}.${num and 0xFF}"
    }

    /** 从 peer.conns[].stats 里取最低延迟（us -> ms） */
    private fun peerLatencyMs(peer: JSONObject?): Int {
        val conns = peer?.optJSONArray("conns") ?: return -1
        var min = Long.MAX_VALUE
        for (i in 0 until conns.length()) {
            val stats = conns.optJSONObject(i)?.optJSONObject("stats") ?: continue
            val us = jsonLong(stats.opt("latency_us") ?: stats.opt("latencyUs"))
            if (us in 1 until min) min = us
        }
        return if (min == Long.MAX_VALUE) -1 else (min / 1000).toInt()
    }

    private fun peerTraffic(peer: JSONObject?, snake: String, camel: String): Long {
        val conns = peer?.optJSONArray("conns") ?: return 0L
        var total = 0L
        for (i in 0 until conns.length()) {
            val stats = conns.optJSONObject(i)?.optJSONObject("stats") ?: continue
            total += jsonLong(stats.opt(snake) ?: stats.opt(camel))
        }
        return total
    }

    private fun nodeObject(route: JSONObject, peer: JSONObject?, myPeerId: Long): JSONObject? {
        val pid = jsonLong(route.opt("peer_id") ?: route.opt("peerId"))
        if (myPeerId > 0 && pid == myPeerId) return null
        val o = JSONObject()
        val host = route.optString("hostname").ifBlank { "peer-$pid" }
        o.put("hostname", host)
        o.put("ip", ipv4FromInet(route.optJSONObject("ipv4_addr") ?: route.optJSONObject("ipv4Addr")))
        val cost = jsonLong(route.opt("cost"))
        o.put("protocol", if (cost == 1L) "直连" else "中继")
        o.put("lat_ms", peerLatencyMs(peer).let { if (it < 0) null else it })
        o.put("rx", peerTraffic(peer, "rx_bytes", "rxBytes"))
        o.put("tx", peerTraffic(peer, "tx_bytes", "txBytes"))
        val v = route.optString("version")
        if (v.isNotBlank()) o.put("version", v)
        return o
    }

    // ---------- HTTP 服务 ----------

    private fun startHttpServer() {
        try {
            serverSocket = ServerSocket()
            serverSocket?.reuseAddress = true
            serverSocket?.bind(InetSocketAddress("0.0.0.0", PORT))
            httpReady = true
            httpError = null
            Log.i(TAG, "HTTP 服务已监听 0.0.0.0:$PORT")
        } catch (t: Throwable) {
            httpReady = false
            httpError = "端口 $PORT 绑定失败: ${t.message}"
            Log.e(TAG, httpError!!, t)
            return
        }
        thread(name = "et-http") {
            while (!stopping) {
                try {
                    val s = serverSocket?.accept() ?: break
                    thread(name = "et-http-req") { handleSocket(s) }
                } catch (e: Exception) {
                    if (stopping) break
                }
            }
        }
    }

    private fun handleSocket(socket: Socket) {
        try {
            socket.soTimeout = 15000
            val input = socket.getInputStream()
            // 必须按「字节」读请求体：以前用 BufferedReader 按字符读，
            // 中文 TOML 一个字符多字节，Content-Length 与字符数不一致 → 请求体被截断，
            // 网页保存配置「点了没反应」就是这么来的。
            val head = readHttpHead(input) ?: return
            val lines = head.split("\r\n")
            val parts = lines.firstOrNull()?.split(" ") ?: return
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')

            var len = 0
            for (i in 1 until lines.size) {
                val h = lines[i]
                if (h.startsWith("Content-Length:", ignoreCase = true)) {
                    len = h.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            val body = if (len > 0) {
                val buf = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(buf, read, len - read)
                    if (n <= 0) break
                    read += n
                }
                String(buf, 0, read, StandardCharsets.UTF_8)
            } else ""

            // CORS 预检：浏览器跨源 POST(JSON) 前会先发 OPTIONS
            if (method == "OPTIONS") {
                val out0 = socket.getOutputStream()
                out0.write((
                    "HTTP/1.1 204 No Content\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                        "Access-Control-Allow-Headers: Content-Type, Accept\r\n" +
                        "Access-Control-Max-Age: 86400\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(StandardCharsets.US_ASCII))
                out0.flush()
                return
            }

            val result = dispatch(method, path, body)
            val bytes = result.first.toByteArray(StandardCharsets.UTF_8)
            val out: OutputStream = socket.getOutputStream()
            val header = (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: ${result.second}; charset=utf-8\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                    "Access-Control-Allow-Headers: Content-Type, Accept\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
                )
            out.write(header.toByteArray(StandardCharsets.US_ASCII))
            out.write(bytes)
            out.flush()
        } catch (t: Throwable) {
            Log.w(TAG, "HTTP 请求处理异常", t)
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    /** 逐字节读到 \r\n\r\n 为止，按 ISO-8859-1 解（HTTP 头是 ASCII，避免多字节被吃掉） */
    private fun readHttpHead(input: java.io.InputStream): String? {
        val sb = java.io.ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.size() == 0) null else String(sb.toByteArray(), StandardCharsets.ISO_8859_1)
            sb.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return String(sb.toByteArray(), StandardCharsets.ISO_8859_1)
                else -> if (b == '\r'.code) 1 else 0
            }
            if (sb.size() > 64 * 1024) return String(sb.toByteArray(), StandardCharsets.ISO_8859_1)
        }
    }

    private fun dispatch(method: String, path: String, body: String): Pair<String, String> {
        return when {
            path == "/" || path == "/index.html" ->
                Pair(assets.open("web/index.html").bufferedReader().use { it.readText() }, "text/html")
            path == "/api/status" && method == "GET" -> {
                val s = queryStatus()
                s.put("running", running && s.optBoolean("running", false))
                s.put("service_running", running)
                s.put("configured", cfg.isConfigured)
                s.put("config_hint", if (cfg.isConfigured) "" else cfg.configHint)
                s.put("vpn", lastIpv4 != null)
                s.put("http_ready", httpReady)
                s.put("http_error", httpError)
                s.put("local_ip", getLocalIp())
                // VPN 授权状态：null = 已授权；非 null = 需要授权。
                // 供网页端展示"已授权/未授权"并给出可复制的授权命令。
                val vpnAuthorized = try {
                    VpnService.prepare(applicationContext) == null
                } catch (t: Throwable) {
                    CrashLog.w("查询 VPN 授权状态失败: ${t.message}")
                    false
                }
                s.put("vpn_authorized", vpnAuthorized)
                // 穿透模式：无 VPN 权限时的降级状态，界面/web 用来展示 SOCKS5 代理提示
                s.put("pass_through", cfg.passThroughMode)
                s.put("socks5_endpoint", cfg.socks5Endpoint)
                s.put("socks5_port", cfg.socks5Port)
                // 高级可选项：端口转发 / 发现地址 / 安全模式，便于网页核对 App 里的配置
                val pf = org.json.JSONArray()
                cfg.portForwards.forEach { r ->
                    val ro = org.json.JSONObject()
                    ro.put("proto", r.proto); ro.put("bind_addr", r.bindAddr); ro.put("dst_addr", r.dstAddr)
                    pf.put(ro)
                }
                s.put("port_forwards", pf)
                s.put("discovery_urls", org.json.JSONArray(cfg.discoveryUrls))
                s.put("secure_mode", cfg.secureMode)
                s.put("magic_dns", cfg.magicDns)
                s.put("magic_dns_domain", cfg.magicDnsDomain.trim().trimEnd('.').ifBlank { "${cfg.instanceNameValue()}.et.net" })
                // 静态虚拟 IP（非空时代替 DHCP）与核心可选项，便于网页核对 App 里的配置
                s.put("static_ipv4", cfg.staticIpv4)
                val core = org.json.JSONObject()
                cfg.coreParams.forEach { (k, v) -> core.put(k, v) }
                s.put("core_params", core)
                s.put("uptime_ms", if (startedAt > 0) System.currentTimeMillis() - startedAt else 0)
                // 注意：这里不再调用 JNI collectNetworkInfos 做 DEBUG 输出。
                // 车机上该调用很慢（每 5 秒刷新一次会把 HTTP 线程拖住），
                // 表现就是网页按钮点了没反应、日志也加载不出来。
                Pair(s.toString(), "application/json")
            }

            path == "/api/start" && method == "POST" -> {
                if (!cfg.isConfigured) {
                    Pair(
                        JSONObject().apply {
                            put("ok", false)
                            put("error", cfg.configHint.ifBlank { "配置不完整" })
                        }.toString(),
                        "application/json"
                    )
                } else {
                    // 网页点「启动」也是用户主动恢复，清掉手动停止标志
                    cfg.userStopped = false
                    // doStart 里的 monitor 线程会拉起实例，避免这里重复 runNetworkInstance
                    if (!running) doStart() else startEasyTierInstance()
                    Pair("{\"ok\":true}", "application/json")
                }
            }

            path == "/api/stop" && method == "POST" -> {
                stopEasyTierOnly()
                Pair("{\"ok\":true}", "application/json")
            }

            path == "/api/restart" && method == "POST" -> {
                restartEasyTier()
                Pair("{\"ok\":true}", "application/json")
            }

            // 直接粘贴标准 EasyTier TOML（iOS/OpenWrt/PC 通用），自动标准化
            path == "/api/import" && method == "POST" -> {
                try {
                    val bodyObj = JSONObject(body)
                    val toml = bodyObj.optString("toml", "")
                    if (toml.isBlank()) {
                        Pair("{\"ok\":false,\"error\":\"TOML 为空\"}", "application/json")
                    } else {
                        // 手动编辑/粘贴跨端配置 = 用户要完全控制：文件为准，
                        // 组网名/密码从文件里读出来，再同步回界面两项。
                        cfg.saveManualToml(toml)
                        cfg.autoConnect = true
                        syncBootReceiver()
                        restartEasyTier()
                        val o = JSONObject()
                        o.put("ok", true)
                        o.put("manual_mode", true)
                        o.put("network_name", cfg.networkName)
                        // 回传真正下发的配置，网页可直接核对「到底生效了什么」
                        o.put("effective_toml", cfg.toToml())
                        Pair(o.toString(), "application/json")
                    }
                } catch (t: Throwable) {
                    Pair("{\"ok\":false,\"error\":\"${t.message}\"}", "application/json")
                }
            }

            path == "/api/log" && method == "GET" -> {
                // 用 JSON 包裹，网页直接展示；也可以另存为文本文件
                val obj = org.json.JSONObject()
                obj.put("path", CrashLog.logPath)
                obj.put("text", CrashLog.read())
                Pair(obj.toString(), "application/json")
            }

            path == "/api/log/raw" && method == "GET" ->
                Pair(CrashLog.read(), "text/plain")

            path == "/api/log/clear" && method == "POST" -> {
                CrashLog.clear()
                Pair("{\"ok\":true}", "application/json")
            }

            // 快速开始：单独设置组网名 + 密码，其余用内置默认节点
            path == "/api/quick" && method == "POST" -> {
                try {
                    val o = JSONObject(body)
                    val name = o.optString("network_name", "").trim()
                    val secret = o.optString("network_secret", "").trim()
                    if (name.isBlank() || secret.isBlank()) {
                        Pair("{\"ok\":false,\"error\":\"组网名称和密码都要填\"}", "application/json")
                    } else {
                        cfg.applyQuick(name, secret)
                        restartEasyTier()
                        Pair("{\"ok\":true}", "application/json")
                    }
                } catch (t: Throwable) {
                    Pair("{\"ok\":false,\"error\":\"${t.message}\"}", "application/json")
                }
            }

            // 真正下发给核心的配置（已净化：去掉 instance_id、/32→/24、hostname=instance_name）
            path == "/api/effective" && method == "GET" -> {
                val o = JSONObject()
                o.put("configured", cfg.isConfigured)
                o.put("manual_mode", cfg.manualMode)
                o.put("hint", cfg.configHint)
                o.put("toml", cfg.toToml())
                Pair(o.toString(), "application/json")
            }

            path == "/api/config" && method == "GET" ->
                Pair(cfg.toJson().toString(), "application/json")

            path == "/api/config" && method == "POST" -> {
                try {
                    cfg.applyJson(JSONObject(body))
                    syncBootReceiver()
                    restartEasyTier()
                    Pair("{\"ok\":true}", "application/json")
                } catch (t: Throwable) {
                    Pair("{\"error\":\"${t.message}\"}", "application/json")
                }
            }

            path == "/api/openconsole" && method == "POST" -> {
                val i = Intent(this, MainActivity::class.java).apply {
                    putExtra("open_console", true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(i)
                Pair("{\"ok\":true}", "application/json")
            }

            else -> Pair("{\"error\":\"not found\"}", "application/json")
        }
    }

    /** 网页改开机自启开关时，同步真正启用/禁用 BootReceiver 组件 */
    private fun syncBootReceiver() {
        try {
            val comp = ComponentName(this, BootReceiver::class.java)
            val target = if (cfg.bootAutoStart) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (packageManager.getComponentEnabledSetting(comp) != target) {
                packageManager.setComponentEnabledSetting(comp, target, PackageManager.DONT_KILL_APP)
            }
        } catch (t: Throwable) {
            CrashLog.w("网页设置开机自启失败: ${t.message}")
        }
    }

    /** 网络恢复 / 切换 WiFi 与以太网时，重建 EasyTier 实例和 TUN 路由 */
    private fun registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (isVpnNetwork(network)) return
                scheduleReconnect("网络恢复")
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                // 我们自己建立的 VPN 也会带 INTERNET 能力并触发默认网络回调，
                // 不排除的话：连接成功 → 回调 → 重连 → 再回调，无限循环。
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    scheduleReconnect("网络能力变化")
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
            // 注册时会立刻回调一次 onAvailable，忽略刚启动时的这次，避免无谓重连
            callbackSilenceUntil = System.currentTimeMillis() + 5000
            CrashLog.i("网络变化监听已注册")
        } catch (t: Throwable) {
            CrashLog.w("网络变化监听注册失败: ${t.message}")
        }
    }

    /** 判断回调的网络是不是 VPN 自身（含我们刚建立的 TUN） */
    private fun isVpnNetwork(network: Network): Boolean {
        return try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Throwable) {
            false
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (cfg.userStopped || !cfg.autoConnect || !cfg.isConfigured) return
        val now = System.currentTimeMillis()
        if (now < callbackSilenceUntil || now - lastReconnectAt < 10000L) return
        // 实例已经在跑就不重连：正常联网时底层网络抖动不该把好端端的隧道拆掉
        val st = try {
            queryStatus()
        } catch (_: Throwable) {
            null
        }
        if (st != null && st.optBoolean("running", false) && st.optString("ipv4").isNotBlank()) {
            CrashLog.i("网络变化（$reason）但实例正常，跳过重连")
            return
        }
        lastReconnectAt = now
        mainHandler.postDelayed({
            if (instance === this && !stopping && !cfg.userStopped && cfg.autoConnect && cfg.isConfigured) {
                CrashLog.i("网络变化触发自动重连: $reason")
                restartEasyTier(reason)
            }
        }, 2500)
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
        networkCallback = null
    }

    override fun onDestroy() {
        stopping = true
        unregisterNetworkCallback()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        stopVpn()
        releaseWakeLock()
        if (instance === this) instance = null
        super.onDestroy()
        // 被系统杀掉后尽量自恢复；用户主动「停止服务」的标志是持久化的，进程重启也有效
        if (cfg.isConfigured && cfg.autoConnect && !cfg.userStopped) {
            try {
                start(applicationContext)
            } catch (t: Throwable) {
                CrashLog.w("onDestroy 重启服务失败: ${t.message}")
            }
        }
    }
}
