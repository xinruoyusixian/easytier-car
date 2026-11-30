package com.easytier.special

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
import android.text.method.ScrollingMovementMethod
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
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.easytier.jni.EasyTierJNI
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
    /** 运行状态卡片下方的文本区：运行出错就红色展示错误，连接成功就展示运行信息 */
    private lateinit var runtimeInfoText: TextView
    /** 最近一次编辑校验失败的信息，和服务端 error 合并展示，连上后自动清掉 */
    private var configValidateError = ""
    private lateinit var netSpinner: Spinner
    private lateinit var autoBox: CheckBox
    private lateinit var bootBox: CheckBox
    private lateinit var quickName: EditText
    private lateinit var quickSecret: EditText
    private lateinit var quickCardHint: TextView
    /** 穿透模式提示卡：已连接时整卡点击复制代理地址，未连接只提示；文字随当前模式切换 */
    private var passCard: LinearLayout? = null
    private var passCardText: TextView? = null
    /** 穿透卡里的「修改端口」按钮，仅穿透模式显示 */
    private var portBtn: Button? = null
    /** 供穿透卡片点击判断：最近一次刷新时实例是否在运行（已连接） */
    private var lastConnected = false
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
        // 去掉系统 ActionBar 的标题（截图里顶部还留着「EasyTier 特别版」一条，占空间）
        try { actionBar?.hide() } catch (_: Throwable) {}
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

        statusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Color.parseColor("#26364C"))
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        // 运行状态下面的文本区：错误红色、运行正常绿色；固定最高 8 行，超长可上下滚动，
        // 避免配置错误刷屏把车机首屏其它卡片挤出屏幕。
        runtimeInfoText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#C53030"))
            setBackgroundColor(Color.parseColor("#FFF5F5"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setLineSpacing(dp(2).toFloat(), 1f)
            maxLines = 8
            movementMethod = ScrollingMovementMethod()
        }
        val statusCard = card("运行状态").apply {
            addView(statusText, matchWrap())
            addView(runtimeInfoText, matchWrap().apply { topMargin = dp(6) })
        }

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
        val netCard = card("子网代理网卡").apply {
            addView(TextView(this@MainActivity).apply {
                text = "选择车机真实网卡；下次启动默认用该网段做子网代理。"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                setTextColor(Color.parseColor("#718096"))
            }, matchWrap())
            addView(netSpinner, matchWrap().apply { topMargin = dp(8) })
            addView(autoBox, matchWrap().apply { topMargin = dp(6) })
            addView(bootBox, matchWrap().apply { topMargin = dp(2) })
        }

        val quickCard = buildQuickCard()
        // 穿透模式提示卡统一放在「查看日志 / 路由信息」下面：两栏布局放右栏（更宽），
        // 竖屏布局放操作卡之后，避免车机/平板横屏左栏 360dp 太窄显示不全。
        val passCardView = buildPassThroughCard()
        passCard = passCardView

        val opCard = card("操作").apply {
            addView(row(
                btn("连接") { connect() },
                btn("停止服务") { stopServiceByUser() }
            ), matchWrap())
            addView(row(
                btn("切换模式") { toggleMode() },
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
            addView(btn("高级功能  ›", { showAdvanced() }).apply {
                setTextColor(Color.parseColor("#854F0B"))
                setBackgroundColor(Color.parseColor("#FAC775"))
            }, matchWrap().apply { topMargin = dp(8) })
        }

        if (carLandscape) {
            // 车机横屏：一屏两栏。两栏各自可滚动——屏幕矮或卡片内容变多时（如穿透卡展开端口按钮），
            // 底部内容不会再被切掉；宽度仍按车机逻辑：左栏固定 360dp，右栏自适应占满剩余。
            val leftBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(18), dp(10), dp(24))
            }
            leftBox.addView(statusCard, matchWrap())
            leftBox.addView(quickCard, matchWrap().apply { topMargin = dp(10) })
            val left = ScrollView(this).apply {
                setBackgroundColor(bg)
                isFillViewport = true
                addView(leftBox, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            val rightBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(18), dp(18), dp(24))
            }
            rightBox.addView(netCard, matchWrap().apply { bottomMargin = dp(10) })
            rightBox.addView(opCard, matchWrap())
            // 跟手机模式一样放在「查看日志 / 路由信息」下面；右栏宽度比左栏 360dp 宽，提示不会被截断
            rightBox.addView(passCardView, matchWrap().apply { topMargin = dp(10) })
            val right = ScrollView(this).apply {
                setBackgroundColor(bg)
                isFillViewport = true
                addView(rightBox, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }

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
            box.addView(statusCard, matchWrap().apply { bottomMargin = dp(14) })
            box.addView(quickCard, matchWrap().apply { bottomMargin = dp(14) })
            box.addView(netCard, matchWrap().apply { bottomMargin = dp(14) })
            box.addView(opCard, matchWrap())
            box.addView(passCardView, matchWrap().apply { topMargin = dp(14) })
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

    /**
     * 穿透模式提示卡：整张黄色卡片点击即复制 socks5 代理地址。
     * 模式切换统一走操作卡的「切换模式」按钮，卡片内不再放按钮。
     */
    private fun buildPassThroughCard(): LinearLayout {
        val box = card("穿透模式 · 点击卡片复制代理地址").apply {
            setBackgroundColor(Color.parseColor("#FFF6E5"))
            isClickable = true
            setOnClickListener {
                if (lastConnected) {
                    copyText(cfg.socks5Endpoint, "socks5 代理地址")
                } else {
                    toast("未连接，请先连接组网后再复制代理地址")
                }
            }
        }
        passCardText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#7A4B12"))
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        box.addView(passCardText, matchWrap())

        // 端口按钮：沿用卡片的琥珀色系，不破坏主题；点击独立处理，不触发整卡复制
        portBtn = Button(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#7A4B12"))
            setBackgroundColor(Color.parseColor("#FFE0A6"))
            minHeight = dp(38)
            setOnClickListener { showPortEditor() }
        }
        box.addView(portBtn, matchWrap().apply { topMargin = dp(8) })
        return box
    }

    /** 标准模式 <-> 穿透模式（no_tun + socks5）切换，重启核心生效 */
    private fun toggleMode() {
        cfg.passThroughMode = !cfg.passThroughMode
        EtService.restart(this@MainActivity)
        toast(if (cfg.passThroughMode) {
            "已切到穿透模式：代理 ${cfg.socks5Endpoint}"
        } else {
            "已切回标准 VPN 模式，正在重连"
        })
        refresh()
    }

    /** SOCKS5 端口编辑：保存后写回配置并重启核心，避免端口被占用 */
    private fun showPortEditor() {
        val edit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(cfg.socks5Port.toString())
            setSelection(text.length)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Color.parseColor("#1B2B3A"))
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val tip = TextView(this).apply {
            text = "SOCKS5 监听端口（1-65535）。默认 1080；被占用时可改其它值，保存后自动重连。"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#7A4B12"))
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), 0)
            addView(tip, matchWrap())
            addView(edit, matchWrap())
        }
        lateinit var dlg: AlertDialog
        val actions = row(
            btn("保存") {
                val n = edit.text.toString().toIntOrNull()
                if (n == null || n !in 1..65535) {
                    toast("端口无效，请输入 1-65535 的数字")
                } else if (n == cfg.socks5Port) {
                    dlg.dismiss()
                } else {
                    cfg.socks5Port = n
                    configValidateError = ""
                    toast("端口已改为 $n，下次连接生效")
                    dlg.dismiss()
                    refresh()
                }
            },
            btn("取消") { dlg.dismiss() }
        )
        dlg = dialogFrame("修改 SOCKS5 端口", content, actions, onShow = {
            it.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            )
            edit.requestFocus()
        })
        dlg.show()
    }

    // ---------- 高级功能（可选项）：端口转发 / 发现地址 / 安全模式 ----------

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        setTextColor(Color.parseColor("#173E32"))
        setPadding(dp(2), dp(10), dp(2), dp(6))
    }

    private fun sectionHint(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
        setTextColor(Color.parseColor("#718096"))
        setPadding(dp(2), dp(2), dp(2), dp(4))
    }

    /**
     * 高级功能面板：默认全关，所有改动先攒在草稿里，点「保存」才写回配置（下次连接生效），
     * 点「关闭」直接丢弃。保存前用核心解析器整体校验，填错就回滚并在运行状态下方红字提示。
     * 内容放进 ScrollView，复用 dialogFrame 固定窗口，底部按钮不会被挤出屏幕。
     */
    private fun showAdvanced() {
        lateinit var dlg: AlertDialog
        // 备份旧值：整体校验失败时回滚，避免写进一份跑不起来的配置
        val oldPf = cfg.portForwards.toList()
        val oldDisc = cfg.discoveryUrls.toList()
        val oldCore = cfg.coreParams.toMap()
        val oldDns = cfg.magicDns
        val oldDomain = cfg.magicDnsDomain
        val oldStatic = cfg.staticIpv4
        val oldDhcp = cfg.dhcpEnabled
        val draftPf = cfg.portForwards.toMutableList()
        val draftDisc = cfg.discoveryUrls.toMutableList()
        val draftCore = cfg.coreParams.toMutableMap() // 出口与路由组已挪到本面板
        var draftDns = cfg.magicDns
        // 旧版残留的 et.net. / 空值都视为「未设置」，高级功能里默认展示 <实例名>.et.net；
        // 用户自己填过的域名原样保留。只影响弹窗初始值，不动存储层。
        var draftDomain = cfg.magicDnsDomain.trim().trimEnd('.').let {
            if (it.isBlank() || it.equals("et.net", ignoreCase = true)) "${cfg.instanceNameValue()}.et.net" else it
        }
        var draftStatic = cfg.staticIpv4
        var draftDhcp = cfg.dhcpEnabled

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(10))
        }

        // 每一项都在弹窗里编辑：顶部讲清「干啥/怎么填」，中间大文本框，可一键追加模板行。
        // 主面板只留一行摘要 + 编辑按钮，既省空间又不会在车机/平板上被切掉。
        fun editButton(label: String, click: () -> Unit) = btn(label, click).apply {
            minHeight = dp(38)
            textSize = 13f
        }
        fun summary(text: String) = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#4A5568"))
            maxLines = 3
        }

        // ---- 虚拟 IP：DHCP 或静态（静态优先，两者互斥）----
        box.addView(sectionTitle("虚拟 IP（DHCP / 静态）"))
        box.addView(sectionHint("默认 DHCP 自动分配。想固定本机虚拟地址就填静态 IP，两者互斥（静态优先）。\n" +
            "静态 IP 已填时 DHCP 会灰显；仍想用 DHCP 就再点一次 DHCP，会自动清空静态 IP 并勾选。"))
        var dhcpForceArmed = false // 灰显状态下第一次点只提示，第二次点强制切换
        val dhcpCb = CheckBox(this).apply {
            text = "DHCP 自动分配 IP"
            isChecked = draftDhcp
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#1B2B3A"))
            setOnCheckedChangeListener { _, v -> draftDhcp = v }
        }
        val ipSum = summary("")
        // 先声明再使用（局部函数必须先定义）；静态 IP 存在时 DHCP 灰显但仍可点，第二次点强制切换
        fun refreshIp() {
            dhcpCb.isEnabled = true
            dhcpCb.alpha = if (draftStatic.isBlank()) 1f else 0.45f
            if (draftStatic.isNotBlank()) dhcpCb.isChecked = false
            ipSum.text = if (draftStatic.isBlank())
                "静态 IP：未设置（用 DHCP）"
            else "静态 IP：$draftStatic（DHCP 已灰显，再点一次 DHCP 可强制切换）"
        }
        dhcpCb.setOnClickListener {
            if (draftStatic.isNotBlank()) {
                if (!dhcpForceArmed) {
                    dhcpForceArmed = true
                    dhcpCb.isChecked = false
                    toast("静态 IP 与 DHCP 互斥：已填静态 $draftStatic；再点一次 DHCP 将清空静态 IP 并启用 DHCP")
                } else {
                    dhcpForceArmed = false
                    dhcpCb.isChecked = true
                    draftStatic = ""
                    draftDhcp = true
                    refreshIp()
                    toast("已清空静态 IP，改用 DHCP 自动分配")
                }
            } else {
                // 无静态 IP：正常切换（自定义 OnClickListener 会屏蔽 CheckBox 自带的 toggle，这里手动切）
                dhcpForceArmed = false
                dhcpCb.isChecked = !dhcpCb.isChecked
                draftDhcp = dhcpCb.isChecked
            }
        }
        box.addView(dhcpCb, matchWrap())
        refreshIp()
        box.addView(ipSum, matchWrap())
        box.addView(editButton("编辑静态虚拟 IP") {
            bigTextEditor(
                "静态虚拟 IP",
                "填本机在组网内的固定虚拟 IPv4，可带掩码，如 10.144.144.10/24（不带 /24 时自动补）。\n" +
                    "留空则恢复 DHCP 自动分配。注意别和组网内其他节点冲突。",
                "10.144.144.10/24",
                null,
                draftStatic
            ) { text ->
                val v = text.trim()
                if (v.isNotBlank() && !validIPv4(v)) {
                    toast("格式应为 IPv4 或 IPv4/掩码（掩码 0-32），如 10.144.144.10/24")
                    false
                } else {
                    draftStatic = v
                    if (v.isNotBlank()) dhcpCb.isChecked = false
                    draftDhcp = dhcpCb.isChecked
                    refreshIp(); true
                }
            }
        }, matchWrap().apply { topMargin = dp(4) })

        // ---- 端口转发 ----
        box.addView(sectionTitle("端口转发（可选）"))
        box.addView(sectionHint("把本机端口映射给虚拟网内某台机器，让别的节点能访问本机服务。"))
        val pfSum = summary("")
        fun pfText() = draftPf.joinToString("\n") { "${it.proto}  ${it.bindAddr}  ${it.dstAddr}" }
        fun refreshPf() { pfSum.text = if (draftPf.isEmpty()) "（暂无规则）" else pfText() }
        refreshPf()
        box.addView(pfSum, matchWrap())
        box.addView(editButton("编辑转发规则") {
            bigTextEditor(
                "端口转发规则",
                "每行一条，三段用空格分开：协议  监听地址  目标地址。\n" +
                    "· 协议：tcp 可靠（网页/远程桌面），udp 低延迟（语音/游戏）。\n" +
                    "· 监听地址 bind_addr：本机的 IP:端口，别人连这里。127.0.0.1 只本机可用；0.0.0.0 会对局域网暴露，注意安全。\n" +
                    "· 目标地址 dst_addr：虚拟网内目标机的 IPv4:端口，必须是组网里那台机器的虚拟 IP。\n" +
                    "以 # 开头的行视为注释。",
                "tcp  127.0.0.1:5202  10.144.0.20:5201\nudp  0.0.0.0:5203  10.144.0.20:5201",
                listOf(
                    "tcp  127.0.0.1:5202  10.144.0.20:5201",
                    "udp  0.0.0.0:5203  10.144.0.20:5201"
                ),
                pfText()
            ) { text ->
                val parsed = parsePfLines(text)
                if (parsed == null) {
                    toast("格式有误：每行应为「协议 监听地址 目标地址」，地址形如 10.0.0.1:5201")
                    false
                } else {
                    draftPf.clear(); draftPf.addAll(parsed); refreshPf(); true
                }
            }
        }, matchWrap().apply { topMargin = dp(4) })

        // ---- 发现地址 ----
        box.addView(sectionTitle("发现地址（可选）"))
        box.addView(sectionHint("动态解析对端真实连接地址，适合对方 IP 经常变动；作为额外节点加入，不影响已有节点。"))
        val discSum = summary("")
        fun discText() = draftDisc.joinToString("\n")
        fun refreshDisc() { discSum.text = if (draftDisc.isEmpty()) "（暂无发现地址）" else discText() }
        refreshDisc()
        box.addView(discSum, matchWrap())
        box.addView(editButton("编辑发现地址") {
            bigTextEditor(
                "发现地址",
                "每行一个地址，核心会请求它解析出对端的真实连接地址（tcp://IP:端口等）再建立连接。\n" +
                    "· http:// 或 https://：请求该网址，从响应/重定向里取候选地址。\n" +
                    "· txt://：查 DNS TXT 记录，如 txt://example.com。\n" +
                    "· srv://：查 DNS SRV 记录，如 srv://example.com。\n" +
                    "以 # 开头的行视为注释。",
                "txt://example.com\nhttps://example.com/peer\nsrv://example.com",
                listOf(
                    "txt://example.com",
                    "https://example.com/peer",
                    "srv://example.com"
                ),
                discText()
            ) { text ->
                val parsed = parseDiscLines(text)
                if (parsed == null) {
                    toast("格式有误：需以 http:// https:// txt:// 或 srv:// 开头")
                    false
                } else {
                    draftDisc.clear(); draftDisc.addAll(parsed); refreshDisc(); true
                }
            }
        }, matchWrap().apply { topMargin = dp(4) })

        // ---- 出口与路由（整组从核心参数挪到外层：出口节点 + 允许出口 + 系统转发 + RPC 转发）----
        box.addView(sectionTitle("出口与路由（可选，默认不开启）"))
        box.addView(sectionHint("「出口节点」与「允许成为出口节点」是一组，需配合对端开启：填出口节点 IP 把本机流量转发出去，或允许本机当别人的出口。全部默认关闭/留空，填了才写入配置。"))
        fun exitSummary(p: CoreParam): String {
            val v = draftCore[p.key] ?: ""
            return if (v.isBlank()) "${p.label}：未设置" else "${p.label}：$v"
        }
        CoreParams.ALL.filter { it.group == CoreParams.G_EXIT }.forEach { p ->
            box.addView(sectionHint("${p.hint}\nTOML：${p.key}" +
                if (p.def.isNotBlank()) "　默认：${p.def}" else ""), matchWrap())
            when (p.kind) {
                CoreParam.Kind.SWITCH -> {
                    box.addView(CheckBox(this).apply {
                        text = p.label + "（当前：${if (draftCore[p.key] == "1") "开启" else "关闭"}）"
                        isChecked = draftCore[p.key] == "1"
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                        setTextColor(Color.parseColor("#1B2B3A"))
                        setOnCheckedChangeListener { _, on ->
                            if (on) draftCore[p.key] = "1" else draftCore.remove(p.key)
                            text = p.label + "（当前：${if (on) "开启" else "关闭"}）"
                        }
                    }, matchWrap())
                }
                CoreParam.Kind.TEXT -> {
                    val sum = summary(exitSummary(p))
                    box.addView(sum, matchWrap())
                    box.addView(editButton("编辑 ${p.label}") {
                        bigTextEditor(p.label, p.hint, coreParamExample(p.key), null, draftCore[p.key] ?: "") { text ->
                            val v = text.trim()
                            val problem = validateCoreParamText(p.key, v)
                            if (problem != null) { toast(problem); false }
                            else {
                                if (v.isBlank()) draftCore.remove(p.key) else draftCore[p.key] = v
                                sum.text = exitSummary(p); true
                            }
                        }
                    }, matchWrap().apply { topMargin = dp(2) })
                }
                else -> Unit
            }
        }

        // ---- 魔法 DNS ----
        box.addView(sectionTitle("魔法 DNS（可选）"))
        box.addView(sectionHint("用「主机名.域名」访问组网节点，不用记虚拟 IP。标准 VPN 模式生效；穿透模式无 TUN，不生效。"))
        box.addView(CheckBox(this).apply {
            text = "启用魔法 DNS"
            isChecked = draftDns
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#1B2B3A"))
            setOnCheckedChangeListener { _, v -> draftDns = v }
        }, matchWrap())
        val dnsSum = summary("")
        fun refreshDns() { dnsSum.text = "域名区域：$draftDomain" }
        refreshDns()
        box.addView(dnsSum, matchWrap())
        box.addView(editButton("编辑域名区域") {
            val inst = cfg.instanceNameValue()
            bigTextEditor(
                "魔法 DNS 域名区域",
                "填域名区域，留空即用默认 $inst.et.net。其他节点可用这个地址访问你，本机默认地址也是它。\n" +
                    "核心内置 DNS 服务器 100.100.100.101；App 在标准 VPN 模式下会自动把系统 DNS 指向它，普通域名仍走公共 DNS。",
                "$inst.et.net",
                null,
                draftDomain // 直接展示当前/默认域名可直接改，不再是空框+placeholder
            ) { text ->
                val v = text.trim().trimEnd('.') // 去掉手滑多打的尾点，保存时不带 "."
                if (v.isBlank()) {
                    draftDomain = "$inst.et.net"; refreshDns(); true
                } else if (v.contains(Regex("""\s""")) || v.contains(".").not()) {
                    toast("域名格式不对，示例：$inst.et.net")
                    false
                } else {
                    draftDomain = v; refreshDns(); true
                }
            }
        }, matchWrap().apply { topMargin = dp(4) })

        // ---- 核心参数（按联动分组，默认全关）----
        box.addView(sectionTitle("核心参数（可选，默认不开启）"))
        val activeCore = cfg.coreParams.size
        box.addView(sectionHint(
            if (activeCore == 0) "高级参数默认全部关闭，开启后才写入配置。共 ${CoreParams.ALL.size} 项，按联动关系分组。"
            else "当前已开启 $activeCore 项。按联动关系分组，同组参数放一块。"
        ))
        box.addView(editButton("进入核心参数设置  ›") {
            dlg.dismiss()
            showCoreParams { refresh() }
        }, matchWrap().apply { topMargin = dp(4) })

        box.addView(sectionTitle("其它（在「编辑配置」里手写）"))
        box.addView(sectionHint(
            "公共服务器：不带任何节点参数启动即可当共享节点，无需 root。\n" +
                "控制台接入：-w udp://host:port/用户名，连自建 web 控制台。"
        ))

        val scroll = ScrollView(this).apply { addView(box, matchWrap()) }
        val actions = row(
            btn("保存") {
                cfg.portForwards = draftPf
                cfg.discoveryUrls = draftDisc
                cfg.coreParams = draftCore
                cfg.magicDns = draftDns
                cfg.magicDnsDomain = draftDomain
                cfg.staticIpv4 = draftStatic
                cfg.dhcpEnabled = draftDhcp
                // 写入后立刻用核心解析器整体校验（含各项注入），格式/联动错误就回滚
                val problem = if (cfg.isConfigured) validateToml(cfg.toToml()) else null
                if (problem != null) {
                    cfg.portForwards = oldPf.toMutableList()
                    cfg.discoveryUrls = oldDisc.toMutableList()
                    cfg.coreParams = oldCore.toMutableMap()
                    cfg.magicDns = oldDns
                    cfg.magicDnsDomain = oldDomain
                    cfg.staticIpv4 = oldStatic
                    cfg.dhcpEnabled = oldDhcp
                    showConfigError("高级选项校验失败，已回滚：$problem")
                } else {
                    configValidateError = ""
                    toast("高级选项已保存，点「连接」后生效")
                    dlg.dismiss()
                    refresh()
                }
            },
            btn("关闭") { dlg.dismiss() }
        )
        dlg = dialogFrame("高级功能（可选项）", scroll, actions)
        dlg.show()
    }

    /**
     * 核心参数面板：数据驱动，按 CoreParams 的联动分组渲染。
     *  - SWITCH：CheckBox，勾选=写 "1"，自动清互斥项
     *  - TEXT：一行摘要 + 编辑按钮，走 bigTextEditor
     *  - SELECT：一行摘要 + 点击弹单选菜单（PopupMenu 弹在按钮上方）
     * 全部草稿式：改动先进 map，点「保存并重启」才写回 cfg；点关闭丢弃。
     */
    private fun showCoreParams(onSaved: () -> Unit) {
        val draft = cfg.coreParams.toMutableMap()
        // 安全模式整块从高级主面板挪进来（exit 组反向挪到主面板）
        var draftSecure = cfg.secureMode
        var draftPk = cfg.localPublicKey
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(8))
        }

        fun sectionHdr(text: String) = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTextColor(Color.parseColor("#173E32"))
            setPadding(dp(2), dp(12), dp(2), dp(4))
        }
        fun itemSummary(text: String) = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setTextColor(Color.parseColor("#4A5568"))
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        fun smallBtn(label: String, click: () -> Unit) = btn(label, click).apply {
            minHeight = dp(36); textSize = 12f
        }

        // 刷新所有开关勾选态（互斥后回填）；用 tag 识别 key，避免遍历 children 扩展问题
        fun syncSwitches() {
            for (i in 0 until box.childCount) {
                val v = box.getChildAt(i)
                if (v is CheckBox && v.tag is String) {
                    val want = draft[v.tag as String] == "1"
                    if (v.isChecked != want) v.isChecked = want
                }
            }
        }
        // 开启某项时清掉它的互斥项，返回被清掉的项名称（用于提示）
        fun clearExcludes(p: CoreParam): List<String> {
            val removed = mutableListOf<String>()
            p.excludes.forEach { other ->
                if (draft.containsKey(other)) {
                    draft.remove(other)
                    removed.add(CoreParams.byKey(other)?.label ?: other)
                }
            }
            // 反向：被开启的项可能在别的项 excludes 里，清掉那些项
            CoreParams.ALL.forEach { other ->
                if (other.key != p.key && p.key in other.excludes && draft.containsKey(other.key)) {
                    draft.remove(other.key)
                    removed.add(other.label)
                }
            }
            return removed
        }
        fun showExcludeToast(removed: List<String>) {
            if (removed.isNotEmpty()) toast("互斥已自动处理，已关闭：${removed.joinToString("、")}")
        }

        CoreParams.GROUP_ORDER.forEach { groupName ->
            // 出口与路由组已挪到「高级功能」主面板，这里不再显示，避免两处重复配置
            if (groupName == CoreParams.G_EXIT) return@forEach
            val items = CoreParams.ALL.filter { it.group == groupName }
            if (items.isEmpty()) return@forEach
            box.addView(sectionHdr(groupName))
            items.forEach { p ->
                box.addView(sectionHint(p.hint + "\nTOML：${p.key}" +
                    (if (p.def.isNotBlank()) "　默认：${p.def}" else "")), matchWrap())
                when (p.kind) {
                    CoreParam.Kind.SWITCH -> {
                        val cb = CheckBox(this).apply {
                            text = p.label + "（当前：${if (draft[p.key] == "1") "开启" else "关闭"}）"
                            isChecked = draft[p.key] == "1"
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                            setTextColor(Color.parseColor("#1B2B3A"))
                            setOnCheckedChangeListener { _, on ->
                                if (on) {
                                    draft[p.key] = "1"
                                    showExcludeToast(clearExcludes(p))
                                } else draft.remove(p.key)
                                text = p.label + "（当前：${if (on) "开启" else "关闭"}）"
                                syncSwitches()
                            }
                        }
                        cb.tag = p.key
                        box.addView(cb, matchWrap())
                    }
                    CoreParam.Kind.TEXT -> {
                        val sum = itemSummary("")
                        fun refresh() {
                            val v = draft[p.key] ?: ""
                            sum.text = if (v.isBlank()) "${p.label}：未设置（核心默认${p.def.ifBlank { "留空" }}）"
                                        else "${p.label}：$v"
                        }
                        refresh()
                        box.addView(sum, matchWrap())
                        box.addView(smallBtn("编辑 ${p.label}") {
                            bigTextEditor(p.label, p.hint,
                                coreParamExample(p.key),
                                null, draft[p.key] ?: ""
                            ) { text ->
                                val v = text.trim()
                                val problem = validateCoreParamText(p.key, v)
                                if (problem != null) {
                                    toast(problem)
                                    false
                                } else {
                                    if (v.isBlank()) draft.remove(p.key) else draft[p.key] = v
                                    refresh(); true
                                }
                            }
                        }, matchWrap().apply { topMargin = dp(2) })
                    }
                    CoreParam.Kind.SELECT -> {
                        val sum = itemSummary("")
                        fun refresh() {
                            val v = draft[p.key] ?: p.def
                            val disp = if (v.isEmpty()) "aes-gcm（默认）" else v
                            sum.text = "${p.label}：$disp\n可选：${p.options.joinToString(" / ") { if (it.isEmpty()) "aes-gcm(默认)" else it }}"
                        }
                        refresh()
                        box.addView(sum, matchWrap())
                        val selBtn = smallBtn("选择 ${p.label}", {}).apply {
                            setOnClickListener { av ->
                                val menu = PopupMenu(this@MainActivity, av)
                                menu.gravity = Gravity.TOP
                                p.options.forEachIndexed { i, opt ->
                                    menu.menu.add(0, i, i, if (opt.isEmpty()) "aes-gcm（默认）" else opt)
                                }
                                menu.setOnMenuItemClickListener { item ->
                                    val v = p.options[item.itemId]
                                    if (v == p.def) draft.remove(p.key) else draft[p.key] = v
                                    refresh(); true
                                }
                                menu.show()
                            }
                        }
                        box.addView(selBtn, matchWrap().apply { topMargin = dp(2) })
                    }
                }
            }
        }

        // ---- 安全模式（整块从高级主面板挪进来，紧邻「安全模式凭据」组）----
        box.addView(sectionHdr("安全模式（可选，默认关闭）"))
        box.addView(sectionHint("端到端加密 + 共享节点公钥校验；要求对端也已开启，连不上就关掉。临时凭据请在管理端生成。"))
        box.addView(CheckBox(this).apply {
            text = "启用安全模式（当前：${if (draftSecure) "开启" else "关闭"}）"
            isChecked = draftSecure
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#1B2B3A"))
            setOnCheckedChangeListener { _, on ->
                draftSecure = on
                text = "启用安全模式（当前：${if (on) "开启" else "关闭"}）"
            }
        }, matchWrap())
        val pkSum = itemSummary("")
        fun refreshPk() { pkSum.text = if (draftPk.isBlank()) "固定公钥：未设置（可选）" else "固定公钥：$draftPk" }
        refreshPk()
        box.addView(pkSum, matchWrap())
        box.addView(smallBtn("编辑固定公钥") {
            bigTextEditor(
                "共享节点固定公钥",
                "共享节点用固定私钥启动后，把它的公钥贴这里，连接时校验对方身份，防止连到假冒节点。\n" +
                    "一行一个 Base64 公钥，留空则不锁定。App 不保存私钥，凭据（临时授权）属于管理端能力。",
                "YWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWE=",
                null,
                draftPk
            ) { text -> draftPk = text.trim(); refreshPk(); true }
        }, matchWrap().apply { topMargin = dp(2) })

        val scroll = ScrollView(this).apply { addView(box, matchWrap()) }
        lateinit var dlg: AlertDialog
        val actions = row(
            btn("保存") {
                val old = cfg.coreParams.toMap()
                val oldSecureLocal = cfg.secureMode
                val oldPkLocal = cfg.localPublicKey
                cfg.coreParams = draft
                cfg.secureMode = draftSecure
                cfg.localPublicKey = draftPk
                val problem = if (cfg.isConfigured) validateToml(cfg.toToml()) else null
                if (problem != null) {
                    cfg.coreParams = old.toMutableMap()
                    cfg.secureMode = oldSecureLocal
                    cfg.localPublicKey = oldPkLocal
                    showConfigError("核心参数校验失败，已回滚：$problem")
                } else {
                    configValidateError = ""
                    toast("核心参数已保存，点「连接」后生效")
                    dlg.dismiss()
                    onSaved()
                }
            },
            btn("关闭") { dlg.dismiss() }
        )
        dlg = dialogFrame("核心参数（默认不开启，开启才生效）", scroll, actions, fillHeight = true)
        dlg.show()
    }

    /**
     * 高级选项统一编辑弹窗：上方讲清用途+格式说明+示例，中间多行大文本框，
     * 底部「+ 增加一行模板」点开后可选多条模板，点哪条就往文本框追加哪条，保存校验通过才回写草稿。
     * @param templates 为 null 或空时不显示「增加一行」（公钥、域名这类单值项）
     * @param onSave 返回 true 表示校验通过并关闭弹窗，false 表示留在弹窗让用户改
     */
    private fun bigTextEditor(
        title: String,
        intro: String,
        example: String,
        templates: List<String>?,
        initial: String,
        onSave: (String) -> Boolean
    ) {
        val edit = EditText(this).apply {
            setText(initial)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Color.parseColor("#1B2B3A"))
            setBackgroundColor(Color.parseColor("#FAFBFD"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            gravity = Gravity.TOP
            minLines = 3
        }
        // 说明和示例固定占顶部，文本框用 weight=1 吃掉中间所有剩余空间；不再用 ScrollView，
        // 长内容由 EditText 自己滚动。按钮统一沉到 dialogFrame 的底部按钮条。
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
            addView(TextView(this@MainActivity).apply {
                text = intro
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTextColor(Color.parseColor("#4A5568"))
                setLineSpacing(dp(2).toFloat(), 1f)
            }, matchWrap())
            addView(TextView(this@MainActivity).apply {
                text = "示例：\n$example"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTextColor(Color.parseColor("#7A4B12"))
                setBackgroundColor(Color.parseColor("#FFF6E5"))
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }, matchWrap().apply { topMargin = dp(6) })
            addView(edit, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(8) })
        }
        lateinit var dlg: AlertDialog
        // 底部按钮条：模板 / 保存 / 取消，全部贴底，中间空出的地方全给文本框
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
            fun addButton(label: String, click: () -> Unit) {
                addView(btn(label, click).apply {
                    minHeight = dp(42)
                    textSize = 13f
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (childCount > 0) leftMargin = dp(6)
                })
            }
            if (!templates.isNullOrEmpty()) {
                val tplBtn = btn("+ 增加一行模板", {}).apply {
                    minHeight = dp(42)
                    textSize = 13f
                }
                tplBtn.setOnClickListener {
                    val menu = PopupMenu(this@MainActivity, tplBtn)
                    // 弹在按钮上方：横屏/车机下按钮贴底，往下弹会被屏幕边缘或键盘盖住
                    menu.gravity = Gravity.TOP
                    templates.forEachIndexed { i, t -> menu.menu.add(0, i, i, t) }
                    menu.setOnMenuItemClickListener { item ->
                        val t = templates[item.itemId]
                        val cur = edit.text.toString()
                        edit.setText(if (cur.isBlank()) t else cur.trimEnd() + "\n" + t)
                        edit.setSelection(edit.text?.length ?: 0)
                        true
                    }
                    menu.show()
                }
                addView(tplBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (childCount > 0) leftMargin = dp(6)
                })
            }
            addButton("保存") { if (onSave(edit.text.toString())) dlg.dismiss() }
            addButton("取消") { dlg.dismiss() }
        }
        dlg = dialogFrame(title, content, actions, onShow = {
            it.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
            )
        }, fillHeight = true)
        dlg.show()
    }

    /** 解析转发规则文本框：每行「协议 监听地址 目标地址」，# 开头为注释；非法返回 null */
    private fun parsePfLines(text: String): List<PortForwardRule>? {
        val addrRx = Regex("""^(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})$""")
        fun validAddr(a: String): Boolean {
            val m = addrRx.find(a) ?: return false
            if (m.groupValues[1].split(".").any { it.toIntOrNull()?.let { n -> n in 0..255 } != true }) return false
            return m.groupValues[2].toIntOrNull()?.let { it in 1..65535 } == true
        }
        val out = mutableListOf<PortForwardRule>()
        text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
            val parts = line.split(Regex("""\s+"""))
            if (parts.size != 3) return null
            val proto = parts[0].lowercase()
            if (proto != "tcp" && proto != "udp") return null
            if (!validAddr(parts[1]) || !validAddr(parts[2])) return null
            out.add(PortForwardRule(proto, parts[1], parts[2]))
        }
        return out
    }

    /** 解析发现地址文本框：每行一个 URI，# 开头为注释；非法返回 null */
    private fun parseDiscLines(text: String): List<String>? {
        val rx = Regex("""^(https?|txt|srv)://.+""", RegexOption.IGNORE_CASE)
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        if (lines.any { !rx.matches(it) }) return null
        return lines
    }

    /** IPv4 或 IPv4/掩码，每段 0-255、掩码 0-32 */
    private fun validIPv4(s: String): Boolean {
        val m = Regex("""^(\d{1,3}(?:\.\d{1,3}){3})(?:/(\d{1,2}))?$""").find(s) ?: return false
        if (m.groupValues[1].split(".").any { it.toIntOrNull()?.let { n -> n in 0..255 } != true }) return false
        return m.groupValues[2].isEmpty() || m.groupValues[2].toIntOrNull()?.let { it in 0..32 } == true
    }

    /** 端口或端口范围：80 / 8000-9000 */
    private fun validPortSpec(s: String): Boolean {
        val parts = s.split("-")
        if (parts.isEmpty() || parts.size > 2) return false
        return parts.all { it.toIntOrNull()?.let { n -> n in 1..65535 } == true }
    }

    /** 核心参数 TEXT 项按字段返回正确示例：IPv6 项必须给 IPv6 地址，不能套用 IPv4。 */
    private fun coreParamExample(key: String): String = when (key) {
        "exit_nodes" -> "10.144.0.20"
        "tcp_whitelist" -> "80\n8000-9000"
        "udp_whitelist" -> "80\n8000-9000"
        // STUN 服务器需带协议前缀；IPv4 / IPv6 分别给对应地址示例
        "stun_servers" -> "stun://stun.l.google.com:19302\nstun://stun1.l.google.com:19302"
        "stun_servers_v6" -> "stun://[2001:4860:4860::8888]:3478"
        "dev_name" -> "tun0"
        "mtu" -> "1380"
        "multi_thread_count" -> "4"
        "foreign_relay_bps_limit" -> "104857600"
        "relay_network_whitelist" -> "*"
        "local_private_key" -> "（填 Base64 私钥，留空由公钥派生）"
        else -> "示例值"
    }

    /**
     * 核心参数 TEXT 项的字段级校验（在编辑弹窗保存前做，避免格式错误写进配置）。
     * 返回错误文案表示不通过，null 表示通过。整体 TOML 另由 validateToml 兜底。
     */
    private fun validateCoreParamText(key: String, value: String): String? {
        val v = value.trim()
        if (v.isBlank()) return null // 留空 = 用核心默认/不写
        return when (key) {
            "mtu" -> if (v.toIntOrNull()?.let { it in 1200..1500 } == true) null else "MTU 需为 1200-1500 的数字"
            "multi_thread_count" -> if ((v.toIntOrNull() ?: 0) > 2) null else "线程数必须大于 2"
            "foreign_relay_bps_limit" ->
                if (v.toLongOrNull()?.let { it >= 0 } == true) null else "限速需为非负整数（bit/s）"
            "exit_nodes" -> {
                val items = v.split(Regex("""[,\s，]+""")).filter { it.isNotBlank() }
                if (items.isNotEmpty() && items.all { validIPv4(it) }) null else "出口节点需为 IPv4，多个用逗号/空格分隔"
            }
            "tcp_whitelist", "udp_whitelist" -> {
                val items = v.split(Regex("""[,\s，]+""")).filter { it.isNotBlank() }
                if (items.isNotEmpty() && items.all { validPortSpec(it) }) null else "端口白名单格式：80 或 8000-9000，多个用逗号分隔"
            }
            "stun_servers", "stun_servers_v6" -> {
                val items = v.split(Regex("""[,\s，]+""")).filter { it.isNotBlank() }
                if (items.all { it.contains("://") }) null else "STUN 服务器需带协议，如 stun://host:3478"
            }
            "dev_name" -> if (Regex("""^[A-Za-z0-9_.-]{1,32}$""").matches(v)) null else "网卡名只能含字母/数字/._-，最长 32"
            "local_private_key" ->
                if (Regex("""^[A-Za-z0-9+/=]+$""").matches(v)) null else "私钥需为 Base64 字符串"
            else -> null
        }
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

    /**
     * 保存前用核心解析器校验配置，返回 null 表示通过，否则返回错误文案。
     * 这样格式不对的 TOML 在编辑时就被拦下，不用等点击连接才报错。
     */
    private fun validateToml(toml: String): String? {
        if (toml.isBlank()) return null
        return try {
            val code = EasyTierJNI.parseConfig(toml)
            if (code == 0) null
            else EasyTierJNI.getLastError()?.takeIf { it.isNotBlank() } ?: "TOML 格式错误（parseConfig=$code）"
        } catch (t: Throwable) {
            t.message?.takeIf { it.isNotBlank() } ?: "配置校验异常：${t.javaClass.simpleName}"
        }
    }

    /** 校验/编辑错误：底部文本区即时展示 + toast，不触发任何连接动作 */
    private fun showConfigError(message: String) {
        configValidateError = message
        refresh()
        toast(message)
    }

    private fun refresh() {
        val st = EtService.liveStatus()
        val running = st.optBoolean("running", false)
        val serviceErr = st.optString("error", "")
        // 一次「新的成功连接」：从未连接跃迁到已连接、且服务无错误。此时清掉本地编辑校验残留，
        // 即「下次连接成功异常自动消失」。仅「一直连着」时不清除，避免填错配置时错误被立刻抹掉。
        val justConnected = running && !lastConnected && serviceErr.isBlank()
        if (justConnected && configValidateError.isNotBlank()) configValidateError = ""
        lastConnected = running
        val vpn = st.optBoolean("vpn", false)
        val configured = cfg.isConfigured
        val ip = st.optString("ipv4", "")
        val peers = st.optInt("peers", 0)
        val net = st.optString("network_name", "").ifBlank { cfg.networkName }
        // 优先级：服务运行错误 > 本地编辑校验错误。
        val err = serviceErr.ifBlank { configValidateError }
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
                .append("　·　").append(
                    if (cfg.passThroughMode) "模式：穿透（无 TUN）"
                    else "TUN：" + if (vpn) "已建立" else "未建立"
                ).append("\n")
            append("累计：↓ ").append(fmtBytes(st.optLong("rx", 0)))
                .append("  ↑ ").append(fmtBytes(st.optLong("tx", 0))).append("\n")
            append("速度：↓ ").append(fmtSpeed(st.optLong("rx_speed", 0)))
                .append("  ↑ ").append(fmtSpeed(st.optLong("tx_speed", 0))).append("\n")
            append("控制页：").append(http).append("\n")
            if (err.isNotBlank()) append("提示：").append(err).append("\n")
            if (cfg.userStopped && !st.optBoolean("service_running", false)) {
                append("提示：已手动停止，保活不会自动连回；点「连接」才会重新组网\n")
            }
        }
        // 运行状态下方的文本区：默认整块隐藏；仅当有异常时红字展示，下次连接成功（上面的
        // justConnected 清掉 configValidateError）或服务错误消失后自动隐藏。
        if (err.isNotBlank()) {
            runtimeInfoText.visibility = View.VISIBLE
            val infoText = "错误：\n$err"
            // 内容没变就不重设文本，避免读长错误时 2 秒一次的刷新把滚动位置弹回顶部
            if (runtimeInfoText.text.toString() != infoText) runtimeInfoText.text = infoText
            runtimeInfoText.setTextColor(Color.parseColor("#C53030"))
            runtimeInfoText.setBackgroundColor(Color.parseColor("#FFF5F5"))
        } else {
            runtimeInfoText.visibility = View.GONE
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
        // 穿透卡片：整卡点击复制代理地址，文字随模式切换；切换统一走「切换模式」按钮
        val pass = cfg.passThroughMode
        portBtn?.visibility = if (pass) View.VISIBLE else View.GONE
        portBtn?.text = "修改端口：${cfg.socks5Port}（点击修改）"
        passCardText?.text = if (pass) {
            buildString {
                append("无 VPN 权限也能进组网：核心以 no_tun 运行，本机流量不自动走虚拟网卡。")
                append("\n要让 App 走组网，在它的网络设置里手动填 SOCKS5 代理：")
                append(cfg.socks5Endpoint)
                append("\n同局域网其它设备用：socks5://<车机IP>:").append(cfg.socks5Port)
                append("\n提示：仅支持 SOCKS5 的 App 可用；系统级全局代理仍需标准 VPN 模式。")
            }
        } else {
            "没有 VPN 权限、或不想授权？点上方「切换模式」启用穿透：核心以 no_tun 运行，车机照样进组网，本机 App 手动配 SOCKS5 代理即可访问。"
        }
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
     * 连接。授权逻辑尽量无感：
     *  - 有 su：连接时静默执行一次 appops allow（幂等），不弹提示、不打扰用户
     *  - prepare() 返回 null（已授权）→ 直接建 TUN
     *  - 有系统授权框 → 走 onActivityResult
     *  - 无框且无 su → 弹分步引导页，列出所有网卡 IP 让用户自助授权
     */
    private fun connect() {
        if (!cfg.isConfigured) {
            toast("请先填写标准配置")
            showConfigEditor()
            return
        }
        // 穿透模式：核心走 no_tun + SOCKS5，完全不需要 VpnService 权限，
        // 授权那一套（prepare / 系统弹窗 / su / 引导页）全部跳过，直接起实例。
        if (cfg.passThroughMode) {
            CrashLog.i("穿透模式：跳过 VPN 授权，直接启动组网实例")
            EtService.connect(this)
            toast("穿透模式：已启动，代理 ${cfg.socks5Endpoint}")
            refresh()
            return
        }
        // 有 root 就静默授权一次（appops allow 幂等，重复执行无害），
        // 这样车机没授权对话框也不会卡住，用户完全无感。
        if (hasRoot()) {
            val out = execShell("appops set com.easytier.special ACTIVATE_VPN allow", true)
            CrashLog.i("连接前静默 su 授权 VPN：$out")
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
                    CrashLog.w("VPN 授权界面不可用（${t.javaClass.simpleName}），转入引导页")
                    showVpnGuide()
                }
            }
            else -> {
                // 空 Intent：车机没有授权对话框，且无 su 可静默授权
                CrashLog.i("车机无 VPN 授权对话框且无 su，弹出授权引导")
                showVpnGuide()
            }
        }
    }

    /**
     * 「调试授权」按钮：逻辑很简单。
     *  - 已授权 → toast「VPN 已授权」，不弹窗
     *  - 未授权 → 弹分步引导页，列出所有网卡 IP 方便用户逐个尝试
     */
    private fun showVpnAuth() {
        val authorized = try { VpnService.prepare(this) == null } catch (_: Throwable) { false }
        if (authorized) {
            toast("VPN 已授权")
            return
        }
        showVpnGuide()
    }

    /** 未授权时的分步引导：多网卡全部列出，命令一键复制 */
    private fun showVpnGuide() {
        val ips = localIps()
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(6))
        }
        fun step(text: String) {
            inner.addView(TextView(this).apply {
                this.text = text
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                setTextColor(Color.parseColor("#26364C"))
                setPadding(0, dp(9), 0, dp(2))
            }, matchWrap())
        }
        step("本机没有 VPN 授权弹窗、也无法取得 root，需借另一台手机/电脑 adb 授权一次（永久生效）：")
        step("第 1 步：在 adb 工具里依次尝试下面地址连接本机（多网卡哪个通用哪个），点一下即复制：")
        if (ips.isEmpty()) {
            inner.addView(TextView(this).apply {
                text = "　未识别到本机 IP，请确认 WiFi/以太网已连接"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTextColor(Color.parseColor("#8A97A8"))
            }, matchWrap())
        } else {
            for (ip in ips) {
                val cmd = "adb connect $ip:5555"
                inner.addView(btn(cmd) { copyText(cmd, "adb") }.apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                }, matchWrap().apply { topMargin = dp(3) })
            }
        }
        step("第 2 步：连接成功后执行授权命令（点一下复制）：")
        val authCmd = "adb shell appops set com.easytier.special ACTIVATE_VPN allow"
        inner.addView(btn(authCmd) { copyText(authCmd, "授权命令") }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
        }, matchWrap().apply { topMargin = dp(3) })
        step("第 3 步：回到本页点「我已授权，重试」。")
        step("若系统有该开关，也可到 设置 → 应用 → EasyTier → 特殊权限 → VPN 连接 → 允许。")
        step("不想折腾授权？可以直接切到「穿透模式」：不需要 VPN 权限，车机照样进组网，本机 App 通过 SOCKS5 代理访问。点下面的按钮立即生效。")

        val content = ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(inner, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        lateinit var dlg: AlertDialog
        val actions = row(
            btn("改用穿透模式") {
                cfg.passThroughMode = true
                dlg.dismiss()
                EtService.restart(this)
                toast("已切到穿透模式：代理 ${cfg.socks5Endpoint}")
                refresh()
            },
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
            // 直接展示默认配置供编辑，而不是把模板放在 hint 里当placeholder（那样一进去没法改）
            setText(cfg.rawToml.ifBlank { cfg.defaultTomlTemplate() })
            setHint(cfg.defaultTomlTemplate())
        }
        val tip = TextView(this).apply {
            text = "已预填默认配置，可直接编辑。手动模式：这里写什么就按什么连，组网名/密码也以文件为准；" +
                "保存后首页两项会跟着文件更新。想回到简单模式就清空这里。格式错误会在下方「运行状态」里提示。"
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
            val problem = validateToml(text)
            if (problem != null) {
                showConfigError("TOML 配置错误：$problem")
            } else {
                configValidateError = ""
                if (text.isBlank()) {
                    cfg.saveManualToml("")
                    toast("已回到简单模式，使用内置默认节点")
                } else {
                    cfg.saveManualToml(text)
                    toast("配置已保存，点「连接」后生效")
                }
                refresh()
            }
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
                btn("保存") { save() },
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
        onShow: ((AlertDialog) -> Unit)? = null,
        fillHeight: Boolean = false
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
            // 高级功能编辑弹窗：AlertDialog 的 contentPanel 是 wrap_content，改 box 高度没用。
            // 直接按窗口实际高度给内容区定高，去掉下方空白，让按钮条贴底、文本框撑满中间。
            if (fillHeight) {
                dlg.window?.decorView?.post {
                    val winH = dlg.window?.decorView?.height ?: 0
                    if (winH > 0) {
                        content.layoutParams?.let { lp ->
                            lp.height = winH - dp(120) // 预留标题栏 + 按钮条 + 内边距
                            content.layoutParams = lp
                            content.requestLayout()
                        }
                    }
                }
            }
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
