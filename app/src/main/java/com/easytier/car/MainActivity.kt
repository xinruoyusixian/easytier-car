package com.easytier.car

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.HashSet

/** 车机主控中心：左侧预留 80dp 系统工具栏安全区，主页直接看状态并操作。 */
class MainActivity : Activity() {
    companion object {
        private const val TAG = "MainActivity"
        private const val REQ_VPN = 1001
        private const val CONTROL_URL = "http://127.0.0.1:${EtService.PORT}/"
        private const val LEFT_SAFE_DP = 80
    }

    private data class NetChoice(val iface: String, val cidr: String, val label: String)

    private lateinit var cfg: ConfigStore
    private lateinit var statusText: TextView
    private lateinit var netSpinner: Spinner
    private lateinit var autoBox: CheckBox
    private lateinit var bootBox: CheckBox
    private lateinit var dhcpBox: CheckBox
    private lateinit var quickName: EditText
    private lateinit var quickSecret: EditText
    private lateinit var quickCardHint: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val choices = mutableListOf<NetChoice>()
    private var spinnerReady = false

    private val refreshLoop = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2000)
        }
    }

    private var activeLogText: TextView? = null
    private var activeLogScroll: ScrollView? = null
    private var logAutoScroll = true
    private val logRefreshLoop = object : Runnable {
        override fun run() {
            val tv = activeLogText
            val sv = activeLogScroll
            if (tv != null && sv != null) {
                // 刷新前记位置：setText 会把 ScrollView 拉回顶部，刷新后必须恢复，
                // 否则「跳到顶 → 又 fullScroll 到底」来回跳。
                val oldY = sv.scrollY
                tv.text = coloredLog()
                sv.post {
                    if (logAutoScroll) {
                        val child = sv.getChildAt(0)
                        if (child != null) sv.scrollTo(0, maxOf(0, child.height - sv.height))
                    } else {
                        sv.scrollTo(0, oldY)
                    }
                }
                handler.postDelayed(this, 3000)
            }
        }
    }

    /**
     * 把「文件日志 + EasyTier 原生日志」按等级染色：
     * V 灰 / D 青 / I 白 / W 黄 / E 红 / 分节标题 绿。
     * 文件日志形如 `... [I] msg`，原生日志形如 `... D/EasyTier-JNI(pid): msg`。
     */
    private fun coloredLog(): SpannableString {
        val raw = CrashLog.readAll()
        val sp = SpannableString(raw)
        var pos = 0
        for (line in raw.split('\n')) {
            val end = pos + line.length
            val level = when {
                line.contains("[V]") || line.contains(" V/") -> "V"
                line.contains("[D]") || line.contains(" D/") -> "D"
                line.contains("[I]") || line.contains(" I/") -> "I"
                line.contains("[W]") || line.contains(" W/") -> "W"
                line.contains("[E]") || line.contains(" E/") -> "E"
                line.contains("FATAL") || line.contains(" A/") || line.contains(" F/") -> "E"
                line.startsWith("====") -> "TITLE"
                else -> ""
            }
            if (level.isNotEmpty()) {
                val color = when (level) {
                    "V" -> "#8A97A8"
                    "D" -> "#5BC8EC"
                    "I" -> "#D8E2EE"
                    "W" -> "#FFC94D"
                    "E" -> "#FF6B6B"
                    "TITLE" -> "#6FD08C"
                    else -> "#D8E2EE"
                }
                sp.setSpan(
                    ForegroundColorSpan(Color.parseColor(color)),
                    pos, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            pos = end + 1
        }
        return sp
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        cfg = ConfigStore(this)
        // 老版本升级：把历史 TOML 里的真实组网名/密码迁移到独立字段
        try {
            cfg.migrateIdentityFromToml()
        } catch (t: Throwable) {
            CrashLog.w("迁移配置身份失败: ${t.message}")
        }
        syncBootReceiver(cfg.bootAutoStart)
        CrashLog.i("MainActivity onCreate, leftSafe=${LEFT_SAFE_DP}dp")

        if (intent?.getBooleanExtra("open_console", false) == true) {
            EtService.start(this)
            openConsole()
            finish()
            return
        }

        buildUi()
        EtService.start(this)
        loadNetworks()
        refresh()
        handler.postDelayed(refreshLoop, 2000)
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshLoop)
        super.onDestroy()
    }

    // ---------- 界面 ----------

    private fun buildUi() {
        val bg = Color.parseColor("#F4F7FA")
        val cfgNow = resources.configuration
        // 车机：1920x720 / density 160 / 横屏，左边 80dp 留给系统工具栏。
        val carLandscape = cfgNow.orientation == Configuration.ORIENTATION_LANDSCAPE &&
            cfgNow.screenWidthDp >= 900

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(bg)
        }
        // 左侧 80dp 只在车机横屏留（避开系统工具栏）；手机/平板上不浪费这块宽度
        if (carLandscape) {
            shell.addView(View(this).apply {
                setBackgroundColor(bg)
                layoutParams = LinearLayout.LayoutParams(dp(LEFT_SAFE_DP), ViewGroup.LayoutParams.MATCH_PARENT)
            })
        }

        val title = TextView(this).apply {
            text = "EasyTier 车机版"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22f)
            setTextColor(Color.parseColor("#16233A"))
            setPadding(0, 0, 0, dp(12))
        }

        statusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Color.parseColor("#26364C"))
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        val statusCard = card("运行状态").apply { addView(statusText, matchWrap()) }

        netSpinner = Spinner(this)
        autoBox = CheckBox(this).apply {
            text = "启动后自动连接"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Color.parseColor("#26364C"))
            setOnCheckedChangeListener { _, checked -> cfg.autoConnect = checked }
        }
        bootBox = CheckBox(this).apply {
            text = "开机自启动"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Color.parseColor("#26364C"))
            setOnCheckedChangeListener { _, checked ->
                cfg.bootAutoStart = checked
                syncBootReceiver(checked)
            }
        }
        dhcpBox = CheckBox(this).apply {
            text = "DHCP 自动分配 IP"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Color.parseColor("#26364C"))
            setOnCheckedChangeListener { _, checked ->
                cfg.dhcpEnabled = checked
                if (cfg.isConfigured) EtService.restart(this@MainActivity)
            }
        }
        val netCard = card("子网代理网卡").apply {
            addView(TextView(this@MainActivity).apply {
                text = "选择车机真实网卡；下次启动默认用该网段做子网代理。"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                setTextColor(Color.parseColor("#718096"))
            }, matchWrap())
            addView(netSpinner, matchWrap().apply { topMargin = dp(8) })
            addView(autoBox, matchWrap().apply { topMargin = dp(6) })
            addView(bootBox, matchWrap().apply { topMargin = dp(2) })
            addView(dhcpBox, matchWrap().apply { topMargin = dp(2) })
        }

        val quickCard = buildQuickCard()

        val opCard = card("操作").apply {
            addView(row(
                btn("连接") { connect() },
                btn("停止服务") { stopServiceByUser() }
            ), matchWrap())
            addView(row(
                btn("调试授权") { showDebugPanel() },
                btn("刷新") { refresh(); toast("已刷新") }
            ), matchWrap().apply { topMargin = dp(8) })
            addView(row(
                btn("网页控制") { openConsole() },
                btn("编辑配置") { showConfigEditor() }
            ), matchWrap().apply { topMargin = dp(8) })
            addView(row(
                btn("查看日志") { showLogs() },
                btn("路由信息") { showRoutes() }
            ), matchWrap().apply { topMargin = dp(8) })
        }

        if (carLandscape) {
            // 车机专用：一屏两栏，左边状态与快速开始、右边网卡与操作，不需要上下滚。
            val left = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(18), dp(10), dp(18))
            }
            left.addView(title, matchWrap())
            left.addView(statusCard, matchWrap())
            left.addView(quickCard, matchWrap().apply { topMargin = dp(10) })

            val right = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(18), dp(18), dp(18))
            }
            right.addView(netCard, matchWrap().apply { bottomMargin = dp(10) })
            right.addView(opCard, matchWrap())

            val columns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            columns.addView(left, LinearLayout.LayoutParams(dp(360), ViewGroup.LayoutParams.MATCH_PARENT))
            columns.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            shell.addView(columns, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        } else {
            val scroll = ScrollView(this).apply {
                setBackgroundColor(bg)
                isFillViewport = true
            }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                // 手机 / 平板竖屏：统一手机模式，边距一致
                setPadding(dp(20), dp(24), dp(20), dp(48))
            }
            box.addView(title, matchWrap())
            box.addView(statusCard, matchWrap().apply { bottomMargin = dp(14) })
            box.addView(quickCard, matchWrap().apply { bottomMargin = dp(14) })
            box.addView(netCard, matchWrap().apply { bottomMargin = dp(14) })
            box.addView(opCard, matchWrap())
            scroll.addView(box, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            shell.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        setContentView(shell)
        // 主界面同样避开系统状态栏 / 导航栏（车机通常没有，平板手机有）
        shell.setOnApplyWindowInsetsListener { v, insets ->
            val top = insets.systemWindowInsetTop
            val bottom = insets.systemWindowInsetBottom
            v.setPadding(v.paddingLeft, top, v.paddingRight, bottom)
            insets
        }
        shell.requestApplyInsets()
    }

    /**
     * 快速开始：只填组网名 + 组网密码即可连通，节点用内置默认列表。
     * 这两个值是权威来源，套用默认模板/粘贴 TOML 都不会覆盖它们。
     */
    private fun buildQuickCard(): LinearLayout {
        val hint = TextView(this).apply {
            text = "跟着填两项就能用，节点已内置 ${ConfigStore.DEFAULT_PEERS.size} 个公共服务器。"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#718096"))
        }
        quickCardHint = hint
        quickName = quickInput("组网名称", false)
        quickSecret = quickInput("组网密码", true)
        return card("快速开始 · 两步连通").apply {
            addView(hint, matchWrap())
            addView(quickName, matchWrap().apply { topMargin = dp(8) })
            addView(quickSecret, matchWrap().apply { topMargin = dp(8) })
            addView(row(
                btn("保存并连接") { saveQuickAndConnect() },
                btn("高级配置") { showConfigEditor() }
            ), matchWrap().apply { topMargin = dp(10) })
        }
    }

    private fun quickInput(hintText: String, password: Boolean): EditText = EditText(this).apply {
        hint = hintText
        minHeight = dp(44)
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT or
            if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setPadding(dp(10), dp(6), dp(10), dp(6))
    }

    private fun saveQuickAndConnect() {
        val name = quickName.text.toString().trim()
        val secret = quickSecret.text.toString().trim()
        if (name.isEmpty() || secret.isEmpty()) {
            toast("请填写组网名称和组网密码")
            return
        }
        cfg.applyQuick(name, secret)
        quickSecret.setText(cfg.networkSecret)
        toast("已保存组网「$name」，开始连接")
        connect()
        refresh()
    }

    private fun card(title: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }
        card.addView(TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTextColor(Color.parseColor("#718096"))
            setPadding(0, 0, 0, dp(10))
        }, matchWrap())
        return card
    }

    private fun btn(label: String, click: () -> Unit): Button = Button(this).apply {
        text = label
        minHeight = dp(46)
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
        setTextColor(Color.parseColor("#173E32"))
        setBackgroundColor(Color.parseColor("#E4F3EC"))
        setOnClickListener { click() }
    }

    private fun row(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEachIndexed { i, v ->
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (i > 0) lp.leftMargin = dp(8)
            addView(v, lp)
        }
    }

    private fun matchWrap(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    // ---------- 网卡选择 ----------

    private fun loadNetworks() {
        choices.clear()
        choices.add(NetChoice("", "", "不指定（自动）"))
        val seen = HashSet<String>()
        try {
            val enums = NetworkInterface.getNetworkInterfaces() ?: return
            while (enums.hasMoreElements()) {
                val ni = enums.nextElement()
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val iface = ni.name ?: continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a !is Inet4Address || a.isLoopbackAddress || a.isLinkLocalAddress) continue
                    val ip = a.hostAddress ?: continue
                    if (ip.startsWith("10.126.") || ip.startsWith("172.31.")) continue
                    val prefix = ia.networkPrefixLength.toInt()
                    val cidr = cidrOf(ip, prefix)
                    val key = "$iface|$cidr"
                    if (!seen.add(key)) continue
                    choices.add(NetChoice(iface, cidr, "$iface · $ip/$prefix  →  $cidr"))
                }
            }
        } catch (t: Throwable) {
            CrashLog.w("枚举网卡失败: ${t.message}")
        }

        spinnerReady = false
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, choices.map { it.label })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        netSpinner.adapter = adapter
        val saved = choices.indexOfFirst {
            it.cidr == cfg.selectedIfaceCidr && (cfg.selectedIface.isBlank() || it.iface == cfg.selectedIface)
        }
        netSpinner.setSelection(if (saved >= 0) saved else 0, false)
        netSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>) {}
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                if (!spinnerReady) return
                val picked = choices[position]
                cfg.selectNetwork(picked.iface, picked.cidr)
                if (picked.cidr.isBlank()) {
                    toast("已恢复自动，不指定子网代理")
                } else {
                    toast("已选择 ${picked.iface} · ${picked.cidr}，下次启动生效")
                }
                if (cfg.isConfigured) EtService.connect(this@MainActivity) else showConfigEditor()
            }
        }
        spinnerReady = true
    }

    private fun cidrOf(ip: String, prefix: Int): String {
        val seg = ip.split(".").map { it.toIntOrNull() ?: 0 }
        if (seg.size != 4) return "$ip/$prefix"
        val addr = (seg[0] shl 24) or (seg[1] shl 16) or (seg[2] shl 8) or seg[3]
        val mask = if (prefix <= 0) 0 else (0xFFFFFFFF.toInt() shl (32 - prefix))
        val net = addr and mask
        return "${(net shr 24) and 0xFF}.${(net shr 16) and 0xFF}.${(net shr 8) and 0xFF}.${net and 0xFF}/$prefix"
    }

    // ---------- 状态 ----------

    private fun refresh() {
        val st = EtService.liveStatus()
        val running = st.optBoolean("running", false)
        val vpn = st.optBoolean("vpn", false)
        val configured = cfg.isConfigured
        val ip = st.optString("ipv4", "")
        val peers = st.optInt("peers", 0)
        val net = st.optString("network_name", "").ifBlank { cfg.networkName }
        val err = st.optString("error", "")
        val http = if (st.optBoolean("http_ready", false)) {
            CONTROL_URL
        } else {
            st.optString("http_error", "").ifBlank { "未启动" }
        }
        statusText.text = buildString {
            append("状态：").append(if (!configured) "未配置" else if (running) "已连接" else "未连接").append("\n")
            append("配置模式：").append(if (cfg.manualMode) "手动（以配置文件为准）" else "简单（组网名 + 密码）").append("\n")
            append("组网：").append(net.ifBlank { "—" }).append("\n")
            append("虚拟 IP：").append(ip.ifBlank { "—" }).append("\n")
            append("在线节点：").append(peers)
                .append("　·　TUN：").append(if (vpn) "已建立" else "未建立").append("\n")
            append("累计：↓ ").append(fmtBytes(st.optLong("rx", 0)))
                .append("  ↑ ").append(fmtBytes(st.optLong("tx", 0))).append("\n")
            append("速度：↓ ").append(fmtSpeed(st.optLong("rx_speed", 0)))
                .append("  ↑ ").append(fmtSpeed(st.optLong("tx_speed", 0))).append("\n")
            append("控制页：").append(http).append("\n")
            if (err.isNotBlank()) append("提示：").append(err)
            if (cfg.userStopped && !st.optBoolean("service_running", false)) {
                append("提示：已手动停止，保活不会自动连回；点「连接」才会重新组网\n")
            }
        }
        // 手动模式下首页两项只读展示，避免改了不生效造成困惑
        val manual = cfg.manualMode
        quickName.isEnabled = !manual
        quickSecret.isEnabled = !manual
        quickCardHint.text = if (manual) {
            "当前为手动模式，组网名/密码以配置文件为准。清空「编辑配置」即可回到这里改。"
        } else {
            "跟着填两项就能用，节点已内置 ${ConfigStore.DEFAULT_PEERS.size} 个公共服务器。"
        }
        autoBox.isChecked = cfg.autoConnect
        bootBox.isChecked = cfg.bootAutoStart
        dhcpBox.isChecked = cfg.dhcpEnabled
        // 快速开始回填：只在用户没有正在编辑时同步，避免打字被打断
        if (quickName.text.isNullOrBlank() && cfg.networkName.isNotBlank()) {
            quickName.setText(cfg.networkName)
        }
        if (quickSecret.text.isNullOrBlank() && cfg.networkSecret.isNotBlank()) {
            quickSecret.setText(cfg.networkSecret)
        }
    }

    private fun fmtBytes(v: Long): String = when {
        v < 1024 -> "$v B"
        v < 1024 * 1024 -> String.format("%.1f K", v / 1024.0)
        v < 1024L * 1024 * 1024 -> String.format("%.1f M", v / (1024.0 * 1024))
        else -> String.format("%.2f G", v / (1024.0 * 1024 * 1024))
    }

    private fun fmtSpeed(v: Long): String = fmtBytes(v) + "/s"

    // ---------- 操作 ----------

    /**
     * 连接分级授权（面向"新用户没电脑、车机没对话框"的死循环）：
     *  1. prepare() 返回 null → 已授权，直接建 TUN
     *  2. 返回有效 Intent（有授权框）→ 弹系统对话框，走 onActivityResult
     *  3. 返回空 Intent（车机裁了对话框）→ 有 root 就自动 su 授权再连；没 root 弹引导页
     */
    private fun connect() {
        if (!cfg.isConfigured) {
            toast("请先填写标准配置")
            showConfigEditor()
            return
        }
        val intent = try {
            VpnService.prepare(this)
        } catch (t: Throwable) {
            CrashLog.w("VpnService.prepare 异常: ${t.message}")
            null
        }
        when {
            intent == null -> {
                CrashLog.i("VPN 已授权，直接连接")
                EtService.connect(this)
                toast("VPN 已授权，正在连接")
            }
            intent.component != null || !intent.action.isNullOrBlank() ||
                intent.resolveActivity(packageManager) != null -> {
                // 有系统授权对话框，正常走弹窗
                try {
                    startActivityForResult(intent, REQ_VPN)
                    return
                } catch (t: Throwable) {
                    CrashLog.w("VPN 授权界面不可用（${t.javaClass.simpleName}），转入无对话框处理")
                    connectWithoutDialog()
                }
            }
            else -> {
                // 空 Intent：车机没有授权对话框
                CrashLog.i("车机无 VPN 授权对话框，进入分级授权")
                connectWithoutDialog()
            }
        }
    }

    /** 无系统授权对话框时：有 root 自动 su 授权；没 root 弹引导页 */
    private fun connectWithoutDialog() {
        if (hasRoot()) {
            val out = execShell("appops set com.easytier.car ACTIVATE_VPN allow", true)
            CrashLog.i("自动 su 授权 VPN：$out")
            EtService.connect(this)
            toast("已自动授权 VPN，正在连接")
        } else {
            showVpnGuide()
        }
    }

    /** 首次授权引导：没 root、没对话框时，告诉用户怎么一次性授权，避免死循环 */
    private fun showVpnGuide() {
        val ips = localIps()
        val guide = TextView(this).apply {
            text = buildString {
                append("这台设备没有 VPN 授权弹窗，App 也没有 root，无法自动授权。\n")
                append("请选一种方式授权一次（之后永久生效）：\n\n")
                append("① 系统设置：设置 → 应用 → EasyTier → 特殊权限 → VPN 连接 → 允许\n\n")
                append("② 用另一台安卓手机（无需电脑）：装 Termux 或 ADB 工具，依次执行下面两条命令\n\n")
                append("③ 找设备安装/集成方开通 VPN 权限\n")
            }
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#26364C"))
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
            addView(guide, matchWrap())
        }
        if (ips.isNotEmpty()) {
            for (ip in ips) {
                val cmd = "adb connect $ip:5555"
                inner.addView(btn(cmd) { copyText(cmd, "adb") }.apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                }, matchWrap().apply { topMargin = dp(4) })
            }
            inner.addView(btn("复制授权命令：appops set com.easytier.car ACTIVATE_VPN allow") {
                copyText("appops set com.easytier.car ACTIVATE_VPN allow", "appops")
            }.apply { setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f) }, matchWrap().apply { topMargin = dp(6) })
        }
        val content = ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(inner, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        lateinit var dlg: AlertDialog
        val actions = row(
            btn("我已授权，重试") { dlg.dismiss(); connect() },
            btn("关闭") { dlg.dismiss() }
        )
        dlg = dialogFrame("VPN 授权引导", content, actions)
        dlg.show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_VPN) return
        if (resultCode == RESULT_OK) {
            EtService.connect(this)
            toast("授权成功，正在连接")
        } else {
            // 用户在系统对话框点了拒绝/返回。仍尝试一次建 TUN（兼容个别 ROM 返回异常），
            // 失败则由引导页兜底。
            CrashLog.w("VPN 授权对话框未确认（resultCode=$resultCode），尝试直连")
            EtService.connect(this)
            toast("未收到授权确认，已尝试直连；连不上请点「调试授权」查看引导")
        }
        refresh()
    }

    private fun showConfigEditor() {
        val edit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setSingleLine(false)
            gravity = Gravity.TOP
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.WHITE)
            setTextColor(Color.parseColor("#1B2B3A"))
            isFocusable = true
            isFocusableInTouchMode = true
            setTextIsSelectable(true)
            setText(cfg.rawToml)
            setHint(cfg.defaultTomlTemplate())
        }
        val tip = TextView(this).apply {
            text = "手动模式：这里写什么就按什么连，组网名/密码也以文件为准；" +
                "保存后首页两项会跟着文件更新。想回到简单模式就清空这里。"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#718096"))
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(edit, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), 0)
            addView(tip, matchWrap())
            addView(scroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        }
        lateinit var dlg: AlertDialog
        val save: () -> Unit = {
            val text = edit.text.toString()
            if (text.isBlank()) {
                cfg.saveManualToml("")
                toast("已回到简单模式，使用内置默认节点")
            } else {
                cfg.saveManualToml(text)
            }
            if (cfg.isConfigured) {
                EtService.connect(this)
                toast("已保存，正在重连")
            } else {
                toast(cfg.configHint)
            }
            refresh()
        }
        val paste: () -> Unit = {
            val text = try {
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .primaryClip?.getItemAt(0)?.text?.toString()
            } catch (_: Throwable) { null }
            if (text.isNullOrBlank()) toast("剪贴板为空")
            else {
                edit.setText(text)
                toast("已粘贴，可继续编辑")
            }
        }
        // 车机没有输入法时，用「粘贴剪贴板 + 套用默认模板」也能改配置；
        // 所有按钮走同一条底部固定按钮条，不再依赖系统对话框按钮。
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(row(
                btn("保存并连接") { save() },
                btn("粘贴剪贴板") { paste() }
            ), matchWrap())
            addView(row(
                btn("套用默认模板") {
                    edit.setText(cfg.defaultTomlTemplate())
                    toast("已套用模板（组网名/密码/虚拟IP 已保留）")
                },
                btn("取消") { dlg.dismiss() }
            ).apply { setPadding(0, dp(6), 0, 0) }, matchWrap())
        }
        dlg = dialogFrame("高级配置（TOML，跨端通用）", content, actions, onShow = {
            it.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            )
            edit.requestFocus()
        })
        dlg.show()
    }

    /** 用户主动停止：与"断开"合并，一并停掉 VPN/实例/控制服务 */
    private fun stopServiceByUser() {
        EtService.stop(this@MainActivity)
        toast("服务已停止，自动保活不再连接；点「连接」恢复")
        handler.postDelayed({ refresh() }, 800)
    }

    /**
     * 路由信息表：字段与 easytier-cli `route list` 一致，数据来自 collectNetworkInfos 的
     * routes[] + peer_route_pairs[]，无需额外 RPC。
     * 宽屏（车机横屏）：一张表全列展示；窄屏：横向滚动表格。
     */
    private fun showRoutes() {
        val list = try {
            EtService.routeTable()
        } catch (t: Throwable) {
            CrashLog.w("读取路由表失败: ${t.message}")
            JSONArray()
        }
        if (list.length() == 0) {
            toast("暂无路由信息，请先连接组网")
            return
        }

        val headers = arrayOf(
            "IPv4地址", "主机名", "代理网段", "下一跳IPv4", "下一跳主机名", "下一跳延迟",
            "路径长度", "路径延迟", "下一跳IPv4(延迟优先)", "下一跳主机名(延迟优先)",
            "路径长度(延迟优先)", "路径延迟(延迟优先)", "版本"
        )
        val keys = arrayOf(
            "ipv4", "hostname", "proxy_cidrs", "next_hop_ipv4", "next_hop_hostname", "next_hop_lat",
            "path_len", "path_latency", "next_hop_ipv4_lat_first", "next_hop_hostname_lat_first",
            "path_len_lat_first", "path_latency_lat_first", "version"
        )

        val c = resources.configuration
        val isCar = c.orientation == Configuration.ORIENTATION_LANDSCAPE && c.screenWidthDp >= 900
        // 车机/平板横屏：13 列按权重均分、铺满整个弹窗宽度（弹窗已放宽到可用区）；
        // 窄屏：固定列宽，靠横向滑动查看
        val cellW = dp(140)
        val rowH = if (isCar) dp(42) else dp(40)

        val table = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                if (isCar) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        fun addTableRow(values: List<String>, header: Boolean, stripe: Boolean) {
            val r = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                val bg = when {
                    header -> "#DDEFE4"
                    stripe -> "#F7FAFC"
                    else -> "#FFFFFF"
                }
                setBackgroundColor(Color.parseColor(bg))
            }
            values.forEach { v ->
                val tv = TextView(this@MainActivity).apply {
                    text = v.ifBlank { "—" }
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (isCar) 12f else 11.5f)
                    setTextColor(Color.parseColor(if (header) "#173E32" else "#26364C"))
                    if (header) typeface = android.graphics.Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    setPadding(dp(6), 0, dp(6), 0)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                r.addView(
                    tv,
                    if (isCar) LinearLayout.LayoutParams(0, rowH, 1f)
                    else LinearLayout.LayoutParams(cellW, rowH)
                )
            }
            table.addView(
                r,
                LinearLayout.LayoutParams(
                    if (isCar) LinearLayout.LayoutParams.MATCH_PARENT
                    else LinearLayout.LayoutParams.WRAP_CONTENT,
                    rowH
                ).apply { topMargin = if (header) 0 else 1 }
            )
        }
        addTableRow(headers.toList(), true, false)
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            addTableRow(keys.map { k -> o.optString(k, "") }, false, i % 2 == 1)
        }

        // 车机宽屏不需要横滑；窄屏保留横向滚动
        val hScroll = android.widget.HorizontalScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(
                table,
                if (isCar) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val hint = TextView(this).apply {
            text = if (isCar) "左右滑动查看全部列" else "← 左右滑动查看更多列 →"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#718096"))
            setPadding(dp(12), dp(6), dp(12), dp(2))
            visibility = if (isCar) View.GONE else View.VISIBLE
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(
                LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(hint, matchWrap())
                    addView(hScroll, matchWrap())
                },
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        lateinit var dlg: AlertDialog
        val actions = row(
            btn("刷新") {
                val fresh = try { EtService.routeTable() } catch (_: Throwable) { JSONArray() }
                toast(if (fresh.length() > 0) "已刷新：${fresh.length()} 条路由" else "暂无路由信息")
                dlg.dismiss()
                showRoutes()
            },
            btn("关闭") { dlg.dismiss() }
        )
        dlg = dialogFrame("路由信息 · ${list.length()} 条", scroll, actions)
        dlg.show()
    }

    private fun showLogs() {
        logAutoScroll = true
        val text = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#D8E2EE"))
            setBackgroundColor(Color.parseColor("#1F2733"))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setTextIsSelectable(true)
            text = coloredLog()
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#1F2733"))
            addView(text, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        lateinit var dlg: AlertDialog
        var scrollBtn: Button? = null
        scrollBtn = btn("暂停滚动") {
            logAutoScroll = !logAutoScroll
            scrollBtn?.text = if (logAutoScroll) "暂停滚动" else "恢复滚动"
            if (logAutoScroll) scroll.post {
                val child = scroll.getChildAt(0)
                if (child != null) scroll.scrollTo(0, maxOf(0, child.height - scroll.height))
            }
        }
        val actions = row(
            btn("刷新") {
                val oldY = scroll.scrollY
                text.text = coloredLog()
                scroll.post {
                    if (logAutoScroll) {
                        val child = scroll.getChildAt(0)
                        if (child != null) scroll.scrollTo(0, maxOf(0, child.height - scroll.height))
                    } else {
                        scroll.scrollTo(0, oldY)
                    }
                }
            },
            btn("清空") { CrashLog.clear(); text.text = coloredLog() },
            scrollBtn!!,
            btn("关闭") { dlg.dismiss() }
        )

        dlg = dialogFrame("运行日志 · ${CrashLog.logPath}", scroll, actions)
        activeLogText = text
        activeLogScroll = scroll
        dlg.setOnDismissListener {
            activeLogText = null
            activeLogScroll = null
            handler.removeCallbacks(logRefreshLoop)
        }
        dlg.show()
        scroll.post {
            val child = scroll.getChildAt(0)
            if (child != null) scroll.scrollTo(0, maxOf(0, child.height - scroll.height))
        }
        handler.removeCallbacks(logRefreshLoop)
        handler.postDelayed(logRefreshLoop, 3000)
    }

    /**
     * 编辑配置 / 路由信息 / 日志三个弹窗共用的**唯一骨架**：
     *   标题 + 内容区(weight=1，内部自己滚) + 底部固定按钮条(wrap_content)。
     * 好处：底部按钮永远在窗口里、不会被内容挤出去，三个弹窗表现一致。
     *
     * @param onShow 需要在弹窗显示后做的额外事（如隐藏软键盘、请求焦点）
     */
    private fun dialogFrame(
        title: String,
        content: View,
        actions: View,
        onShow: ((AlertDialog) -> Unit)? = null
    ): AlertDialog {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(content, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            addView(actions, matchWrap())
        }
        val dlg = AlertDialog.Builder(this).setTitle(title).setView(box).create()
        dlg.setOnShowListener {
            applyFixedWindow(dlg)
            onShow?.invoke(dlg)
        }
        return dlg
    }

    /**
     * 在 show 之后强制固定窗口尺寸。
     * 历史坑：只在 show() 前写 window.attributes 会被系统按内容重新测量覆盖，
     * 日志越刷越长时窗口就跟着变高、把底部按钮挤出屏幕。show 后用 setLayout 才是准的。
     */
    private fun applyFixedWindow(dlg: AlertDialog) {
        val window = dlg.window ?: return
        val c = resources.configuration
        val wDp = c.screenWidthDp
        val car = c.orientation == Configuration.ORIENTATION_LANDSCAPE && wDp >= 900
        val wPx = dp((wDp * 0.9f).toInt())
        val hPx = minOf(if (car) dp(620) else dp(660), (dp(c.screenHeightDp) * 0.82f).toInt())

        val lp = window.attributes
        lp.gravity = Gravity.CENTER
        // 车机横屏左侧有系统工具栏占位，把中心推到可用区中心；绝不用 TOP|START
        lp.x = if (car) LEFT_SAFE_DP / 2 else 0
        lp.y = 0
        window.attributes = lp
        window.setLayout(wPx, hPx) // 固定宽高，内容变化不再改变窗口

        val content = window.decorView.findViewById<ViewGroup>(
            android.R.id.content
        ) ?: return
        content.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(v.paddingLeft, insets.systemWindowInsetTop, v.paddingRight, 0)
            insets
        }
        content.requestApplyInsets()
    }

    // ---------- 调试工具：自动识别 IP + 预制/自定义 shell 命令 ----------

    private fun localIps(): List<String> {
        val out = mutableListOf<String>()
        try {
            val en = java.net.NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is java.net.Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) {
                        val s = a.hostAddress ?: ""
                        if (s.isNotBlank() && !out.contains(s)) out.add(s)
                    }
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    private fun hasRoot(): Boolean = try {
        val p = Runtime.getRuntime().exec(arrayOf("su", "0", "id"))
        val out = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor(3000, java.util.concurrent.TimeUnit.MILLISECONDS)
        out.contains("uid=0")
    } catch (_: Throwable) { false }

    private fun execShell(cmd: String, root: Boolean): String {
        val argv = if (root) arrayOf("su", "0", "sh", "-c", cmd)
                   else arrayOf("sh", "-c", cmd)
        return try {
            val p = Runtime.getRuntime().exec(argv)
            val out = p.inputStream.bufferedReader().use { it.readText() }
            val err = p.errorStream.bufferedReader().use { it.readText() }
            val done = p.waitFor(8000, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!done) {
                p.destroy()
                "（执行超过 8 秒，已中断）\n$out$err".trim()
            } else {
                (out + err).trim().ifEmpty { "（无输出，命令已执行）" }
            }
        } catch (t: Throwable) {
            "执行失败：${t.message}"
        }
    }

    private fun copyText(s: String, label: String) {
        try {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText(label, s))
            toast("已复制：$s")
        } catch (t: Throwable) {
            toast("复制失败：${t.message}")
        }
    }

    private fun showDebugPanel() {
        val ips = localIps()
        val root = hasRoot()
        val authorized = try { VpnService.prepare(this) == null } catch (_: Throwable) { false }
        toast(if (authorized) "VPN 已授权" else "VPN 未授权，可在此授权")
        val result = TextView(this).apply {
            text = "调试终端就绪。VPN：${if (authorized) "已授权" else "未授权"}；" +
                "root：${if (root) "有（命令自动 su 执行）" else "无（请复制命令到电脑 adb 执行）"}"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#D8E2EE"))
            setBackgroundColor(Color.parseColor("#1F2733"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setTextIsSelectable(true)
        }
        fun runCmd(cmd: String) {
            result.text = "$ $cmd\n执行中…"
            Thread {
                val out = execShell(cmd, root)
                runOnUiThread { result.text = "$ $cmd\n$out" }
            }.start()
        }

        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        // 自动识别的 IP：点一下复制 adb connect 命令
        inner.addView(TextView(this).apply {
            text = if (ips.isEmpty()) "未识别到本机 IP" else "本机 IP（点击复制 adb connect 命令）："
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#718096"))
        }, matchWrap())
        if (ips.isEmpty()) {
            inner.addView(TextView(this).apply {
                text = "请确认 WiFi/以太网已连接"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTextColor(Color.parseColor("#8A97A8"))
            }, matchWrap())
        } else {
            for (ip in ips) {
                inner.addView(btn("adb connect $ip:5555") {
                    copyText("adb connect $ip:5555", "adb")
                }.apply { setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f) }, matchWrap().apply { topMargin = dp(4) })
            }
        }

        inner.addView(TextView(this).apply {
            text = "─ 预制命令（点「执行」运行，「复制」到电脑 adb）─"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#718096"))
            setPadding(0, dp(10), 0, dp(4))
        }, matchWrap())
        val presets = listOf(
            "允许 VPN 授权" to "appops set com.easytier.car ACTIVATE_VPN allow",
            "查看 VPN 授权" to "appops get com.easytier.car ACTIVATE_VPN",
            "查看 adb 端口" to "getprop service.adb.tcp.port",
            "开启无线 adb(5555)" to "setprop service.adb.tcp.port 5555; stop adbd; start adbd",
            "EasyTier 进程" to "ps -A | grep -i easytier",
            "TUN 虚拟 IP" to "ip addr | grep -A3 tun0"
        )
        for ((label, cmd) in presets) {
            inner.addView(row(
                btn(label) { runCmd(cmd) },
                btn("复制") { copyText(cmd, label) }
            ).apply {
                setPadding(0, dp(2), 0, 0)
                getChildAt(0).layoutParams = LinearLayout.LayoutParams(0, dp(42), 2f)
                getChildAt(1).layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
            }, matchWrap())
        }

        inner.addView(TextView(this).apply {
            text = "─ 自定义命令 ─"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#718096"))
            setPadding(0, dp(10), 0, dp(4))
        }, matchWrap())
        val cmdInput = EditText(this).apply {
            hint = "例如：appops get com.easytier.car ACTIVATE_VPN"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#1B2B3A"))
            setBackgroundColor(Color.WHITE)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isSingleLine = true
        }
        inner.addView(cmdInput, matchWrap())
        inner.addView(row(
            btn("执行") {
                val c = cmdInput.text.toString().trim()
                if (c.isEmpty()) toast("请输入命令") else runCmd(c)
            },
            btn("复制") {
                val c = cmdInput.text.toString().trim()
                if (c.isEmpty()) toast("请输入命令") else copyText(c, "cmd")
            }
        ).apply { setPadding(0, dp(6), 0, 0) }, matchWrap())

        inner.addView(TextView(this).apply {
            text = "─ 执行结果 ─"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#718096"))
            setPadding(0, dp(10), 0, dp(4))
        }, matchWrap())
        inner.addView(result, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180)).apply { topMargin = dp(2) })

        val content = ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(inner, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val actions = row(btn("关闭") { debugDlg?.dismiss() })
        debugDlg = dialogFrame("调试工具", content, actions)
        debugDlg!!.show()
    }

    private var debugDlg: AlertDialog? = null

    private fun openConsole() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CONTROL_URL)))
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "打开浏览器失败", t)
            toast("没有浏览器，请访问 $CONTROL_URL")
        }
    }

    /** 真正启用/禁用开机广播接收器，不只是写一个偏好值 */
    private fun syncBootReceiver(enabled: Boolean) {
        try {
            val comp = ComponentName(this, BootReceiver::class.java)
            val target = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (packageManager.getComponentEnabledSetting(comp) != target) {
                packageManager.setComponentEnabledSetting(comp, target, PackageManager.DONT_KILL_APP)
            }
        } catch (t: Throwable) {
            CrashLog.w("设置开机自启失败: ${t.message}")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
