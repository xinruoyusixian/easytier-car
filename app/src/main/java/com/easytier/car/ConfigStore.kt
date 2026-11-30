package com.easytier.car

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** 配置持久化 + TOML 生成（无依赖，纯 Android SDK） */
class ConfigStore(ctx: Context) {
    private val sp: SharedPreferences =
        ctx.getSharedPreferences("easytier_car_config", Context.MODE_PRIVATE)

    /** 车辆系统默认设备名：优先 Build.MODEL，不写死任何个人信息 */
    val deviceName: String = listOf(Build.MODEL, Build.PRODUCT, Build.DEVICE)
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() && !it.equals("unknown", true) }
        ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
        ?.take(32)
        ?: "car"

    companion object {
        const val INSTANCE_NAME = "car"
        /** 默认公共节点列表，仅保留节点地址；组网名/密钥一律不预置 */
        val DEFAULT_PEERS = listOf(
            "tcp://ramon2009.dpdns.org:11010",
            "tcp://225284.xyz:11010",
            "udp://47.120.54.91:11010",
            "udp://et.basd1.de:22020",
            "wss://et.chinokou.cn",
            "https://et-public.lctn.site",
            "tcp://easytier.weiai.org.cn:11010",
            "udp://et.basd1.de:11010",
            "tcp://183.230.36.171:11010",
            "txt://net.qicwken.top"
        )
        private const val K_NETWORK_NAME = "network_name"
        private const val K_NETWORK_SECRET = "network_secret"
        private const val K_QUICK_PRESET = "quick_preset"
        private const val K_MANUAL = "manual_toml_mode"
        private const val K_IPV4 = "ipv4"
        private const val K_PEERS = "peers"
        private const val K_PROXY = "proxy_networks"
        private const val K_AUTO = "auto_connect"
        /** 用户主动停止服务：持久化，进程重启/开机后保活仍不得自动连回来 */
        private const val K_USER_STOPPED = "user_stopped"
        private const val K_BOOT = "boot_auto_start"
        private const val K_DHCP = "dhcp_enabled"
        private const val K_RAW = "raw_toml"
        private const val K_ROUTES = "manual_routes"
        private const val K_ROUTES_ON = "manual_routes_on"
        private const val K_IFACE = "selected_iface"
        private const val K_IFACE_CIDR = "selected_iface_cidr"
        /** 无 VPN 权限时的降级模式：不建 TUN，只跑组网节点 + 本机 SOCKS5 代理 */
        private const val K_PASS_THROUGH = "pass_through_mode"
        private const val K_SOCKS5_PORT = "socks5_port"
        /** 注入到 TOML 行尾的标记，stripPassThrough 只清带此标记的行，绝不误删用户手写配置 */
        private const val PT_MARK = "# easytier-car:pass-through"
        const val DEFAULT_SOCKS5_PORT = 1080
    }

    /**
     * 「穿透模式」降级开关。开启后：
     *  - TOML 注入 [flags] no_tun = true + socks5_proxy，核心用 smoltcp 用户态栈，不需要 VpnService
     *  - EtService 不再建 TUN / 不调 setTunFd，本机流量靠 App 手动配 SOCKS5 代理
     * 用途：车机拿不到 VPN 授权时仍能进组网（对外穿透 + 本机代理），不至于完全不可用。
     * 注意：这是持久化偏好，用户可随时切回标准 VPN 模式。
     */
    var passThroughMode: Boolean
        get() = sp.getBoolean(K_PASS_THROUGH, false)
        set(v) = sp.edit().putBoolean(K_PASS_THROUGH, v).apply()

    /** SOCKS5 代理监听端口，默认 1080 */
    var socks5Port: Int
        get() = sp.getInt(K_SOCKS5_PORT, DEFAULT_SOCKS5_PORT).takeIf { it in 1..65535 }
            ?: DEFAULT_SOCKS5_PORT
        set(v) = sp.edit().putInt(K_SOCKS5_PORT, v.coerceIn(1, 65535)).apply()

    /** 手动指定要加入 VPN 路由的网段（可选）。开启后覆盖自动发现的 proxy_cidrs */
    var manualRoutes: List<String>
        get() {
            val raw = sp.getString(K_ROUTES, "") ?: ""
            return raw.split("\n", ",", "，").map { it.trim() }.filter { it.contains("/") }
        }
        set(v) = sp.edit().putString(K_ROUTES, v.joinToString("\n")).apply()

    var manualRoutesOn: Boolean
        get() = sp.getBoolean(K_ROUTES_ON, false)
        set(v) = sp.edit().putBoolean(K_ROUTES_ON, v).apply()

    /** 用户在 App 主页下拉选择的物理网卡；下次启动默认用它的网段做子网代理 */
    var selectedIface: String
        get() = sp.getString(K_IFACE, "") ?: ""
        set(v) = sp.edit().putString(K_IFACE, v).apply()

    var selectedIfaceCidr: String
        get() = sp.getString(K_IFACE_CIDR, "") ?: ""
        set(v) = sp.edit().putString(K_IFACE_CIDR, v).apply()

    var networkName: String
        get() = sp.getString(K_NETWORK_NAME, "") ?: ""
        set(v) = sp.edit().putString(K_NETWORK_NAME, v).apply()

    var networkSecret: String
        get() = sp.getString(K_NETWORK_SECRET, "") ?: ""
        set(v) = sp.edit().putString(K_NETWORK_SECRET, v).apply()

    var ipv4: String
        get() = sp.getString(K_IPV4, "") ?: ""
        set(v) = sp.edit().putString(K_IPV4, v).apply()

    var peers: List<String>
        get() {
            val raw = sp.getString(K_PEERS, "[]") ?: "[]"
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
            } catch (e: Exception) {
                emptyList()
            }
        }
        set(v) = sp.edit().putString(K_PEERS, JSONArray(v).toString()).apply()

    var proxyNetworks: List<String>
        get() {
            val raw = sp.getString(K_PROXY, "[]") ?: "[]"
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
            } catch (e: Exception) {
                emptyList()
            }
        }
        set(v) = sp.edit().putString(K_PROXY, JSONArray(v).toString()).apply()

    var autoConnect: Boolean
        get() = sp.getBoolean(K_AUTO, true)
        set(v) = sp.edit().putBoolean(K_AUTO, v).apply()

    /**
     * 用户主动点了「停止服务」。与 auto_connect 分开存：
     * auto_connect 是长期偏好，user_stopped 是本次意图，只有用户再次点「连接」才清除。
     * 保活广播、开机自启、Activity 重建、网络恢复、服务被系统杀后的自恢复都要看它。
     */
    var userStopped: Boolean
        get() = sp.getBoolean(K_USER_STOPPED, false)
        set(v) = sp.edit().putBoolean(K_USER_STOPPED, v).apply()

    /** 开机自启开关：同时控制 BootReceiver 组件是否启用 */
    var bootAutoStart: Boolean
        get() = sp.getBoolean(K_BOOT, true)
        set(v) = sp.edit().putBoolean(K_BOOT, v).apply()

    /** DHCP 自动分配虚拟 IP；标准 TOML 里 dhcp = true/false 优先 */
    var dhcpEnabled: Boolean
        get() {
            val m = Regex("(?m)^\\s*dhcp\\s*=\\s*(true|false)").find(rawToml)
            return if (m != null) m.groupValues[1].equals("true", true)
            else sp.getBoolean(K_DHCP, true)
        }
        set(v) {
            sp.edit().putBoolean(K_DHCP, v).apply()
            if (rawToml.isNotBlank()) rawToml = setDhcpInToml(rawToml, v)
        }

    private fun setDhcpInToml(toml: String, enabled: Boolean): String {
        val value = if (enabled) "true" else "false"
        var s = toml.replace("\r\n", "\n")
        s = s.replace(Regex("(?m)^(\\s*)dhcp\\s*=\\s*(true|false).*$"), "$1dhcp = $value")
        if (!Regex("(?m)^\\s*dhcp\\s*=").containsMatchIn(s)) {
            s = if (s.contains("[network_identity]")) {
                s.replaceFirst("[network_identity]", "dhcp = $value\n\n[network_identity]")
            } else "dhcp = $value\n" + s
        }
        return s
    }

    /** 高级模式：直接编辑 TOML（标准 EasyTier 格式，跨端通用） */
    var rawToml: String
        get() = sp.getString(K_RAW, "") ?: ""
        set(v) = sp.edit().putString(K_RAW, normalizeToml(v)).apply()

    /**
     * 是否手动编辑过 TOML。手动模式 = 用户要完全掌控，规则就变成：
     * 「文件里写什么就是什么」，界面上那两项跟着文件走。
     * 没手动编辑过时 = 小白模式，界面上两项是权威。
     */
    var manualMode: Boolean
        get() = sp.getBoolean(K_MANUAL, false)
        set(v) = sp.edit().putBoolean(K_MANUAL, v).apply()

    /** 是否用过快速开始（组网名 + 密钥），用于首页展示「继续使用 / 更换组网」 */
    var quickPreset: Boolean
        get() = sp.getBoolean(K_QUICK_PRESET, false)
        set(v) = sp.edit().putBoolean(K_QUICK_PRESET, v).apply()

    /**
     * 小白模式入口：只填组网名和密钥即可连通。
     * 此时两项是权威来源，写入文件时一定会覆盖文件里的同名项；
     * 一旦用户手动编辑过文件，以文件为准（见 manualMode）。
     */
    fun applyQuick(name: String, secret: String) {
        networkName = name.trim()
        networkSecret = secret.trim()
        rawToml = setIdentityInToml(rawToml, networkName, networkSecret)
        quickPreset = true
        manualMode = false
    }

    /** 保存用户手动编辑的 TOML：文件为准，顺手把两项同步成文件里的值 */
    fun saveManualToml(toml: String) {
        val normalized = normalizeToml(toml)
        if (normalized.isBlank()) {
            manualMode = false
            rawToml = ""
            return
        }
        rawToml = normalized
        manualMode = true
        val (n, s) = identityFromToml(normalized)
        if (n.isNotBlank()) networkName = n
        if (s.isNotBlank()) networkSecret = s
    }

    /** 把组网名/密钥写入 TOML 的 [network_identity]；没有该段则建段，values 为空则保留原值 */
    private fun setIdentityInToml(toml: String, name: String, secret: String): String {
        var s = toml.replace("\r\n", "\n")
        if (s.isBlank()) return ""
        if (!s.contains("[network_identity]")) {
            s = s.trimEnd() + "\n\n[network_identity]\n" +
                "network_name = \"" + esc(if (name.isNotBlank()) name else networkName) + "\"\n" +
                "network_secret = \"" + esc(if (secret.isNotBlank()) secret else networkSecret) + "\"\n"
            return s
        }
        val lines = s.split("\n").toMutableList()
        val start = lines.indexOfFirst { it.trim() == "[network_identity]" }
        // 段尾：下一个以 [ 开头的行
        var end = lines.size
        for (i in start + 1 until lines.size) {
            if (lines[i].trimStart().startsWith("[")) { end = i; break }
        }
        fun upsert(key: String, value: String) {
            val idx = (start + 1 until end).firstOrNull {
                Regex("^\\s*" + key + "\\s*=").containsMatchIn(lines[it])
            }
            if (idx != null) {
                lines[idx] = "$key = \"${esc(value)}\""
            } else {
                // 段内追加（end 可能已失效，重算一次）— 统一追加到段尾
                lines.add(end, "$key = \"${esc(value)}\"")
                end += 1
            }
        }
        if (name.isNotBlank()) upsert("network_name", name)
        if (secret.isNotBlank()) upsert("network_secret", secret)
        return lines.joinToString("\n")
    }

    /** 模板占位符不是真值：清掉，避免把占位符当成组网名/密码连上去 */
    private fun cleanPlaceholder(v: String): String {
        val t = v.trim()
        return when (t) {
            "你的组网名称", "你的网络密钥", "你的组网密码", "请填写组网名称", "请填写组网密码",
            "network_name", "network_secret", "your_network_name", "your_network_secret" -> ""
            else -> t
        }
    }

    /** 首次启动：若 TOML 里已有真实组网名/密钥，迁移到独立字段（过滤占位符） */
    fun migrateIdentityFromToml() {
        if (networkName.isNotBlank() && networkSecret.isNotBlank()) return
        val (n, s) = identityFromToml(rawToml)
        if (networkName.isBlank() && n.isNotBlank()) networkName = n
        if (networkSecret.isBlank() && s.isNotBlank()) networkSecret = s
    }

    /** 导入外部 TOML 后，把里面的组网名/密码提升为独立字段（用户粘贴即视为确认） */
    fun importIdentityFromCurrentToml() {
        val (n, s) = identityFromToml(rawToml)
        if (n.isNotBlank()) networkName = n
        if (s.isNotBlank()) networkSecret = s
        quickPreset = networkName.isNotBlank() && networkSecret.isNotBlank()
    }

    private fun identityFromToml(toml: String): Pair<String, String> {
        if (toml.isBlank()) return Pair("", "")
        fun pick(key: String): String =
            Regex("""(?m)^\s*""" + key + """\s*=\s*["']([^"']*)["']""")
                .find(toml)?.groupValues?.get(1)?.let { cleanPlaceholder(it) } ?: ""
        return Pair(pick("network_name"), pick("network_secret"))
    }

    /**
     * 实例名。参考配置里可能写着别的设备名，一律不采用——见 defaultInstanceName()。
     */
    /**
     * 通用默认模板：结构照官方导出配置，但**不含任何个人数据**。
     * 主机名 = 实例名（用户要求），组网名/密码留占位，节点用内置公共列表。
     */
    fun defaultTomlTemplate(): String = buildString {
        val name = instanceNameValue()
        append("dhcp = true\n")
        // instance_id 由核心自动生成，绝不能预置，也不能带别人的
        append("# instance_id 由 EasyTier 自动生成，请勿手填\n")
        append("instance_name = \"").append(esc(name)).append("\"\n")
        append("hostname = \"").append(esc(name)).append("\"\n")
        if (ipv4.isNotBlank()) {
            var ip = ipv4.trim()
            if (!ip.contains("/")) ip += "/24"
            append("ipv4 = \"").append(esc(ip)).append("\"\n")
        }
        append("listeners = [\"tcp://0.0.0.0:11010\", \"udp://0.0.0.0:11010\"]\n\n")
        append("[network_identity]\n")
        append("network_name = \"").append(esc(networkName.ifBlank { "你的组网名称" })).append("\"\n")
        append("network_secret = \"").append(esc(networkSecret.ifBlank { "你的组网密码" })).append("\"\n\n")
        DEFAULT_PEERS.forEach { p ->
            append("[[peer]]\n")
            append("uri = \"").append(esc(p)).append("\"\n")
        }
        append("\n")
        // 记住用户已选的子网代理网段，套模板不会丢掉
        proxyNetworks.forEach { c ->
            append("[[proxy_network]]\n")
            append("cidr = \"").append(esc(c)).append("\"\n")
        }
        if (proxyNetworks.isEmpty()) {
            append("# 可选：把车机所在局域网宣告给其他节点（也可在 App 主页下拉网卡自动生成）\n")
            append("# [[proxy_network]]\n")
            append("# cidr = \"192.168.1.0/24\"\n")
        }
    }

    /** 实例名：手动模式取文件里的 instance_name，否则用设备型号派生的默认名 */
    private fun instanceNameValue(): String = instanceName().ifBlank { defaultInstanceName() }

    /**
     * 默认实例名：由设备型号自动派生（如 Salvator-X-r8a7795 → car-Salvator），
     * 保证多台车加入同一组网时不会撞名，也不需要用户填任何东西。
     */
    fun defaultInstanceName(): String {
        val base = deviceName.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        if (base.isBlank() || base.equals("unknown", true)) return INSTANCE_NAME
        // 取型号里第一个有辨识度的字母段（跳过纯数字/太短的）
        val short = base.split("_", "-")
            .firstOrNull { it.length >= 3 && it.any { c -> c.isLetter() } && !it.all { c -> c.isDigit() } }
            ?: base.take(12)
        return "car-$short"
    }

    /** 套用模板：保留组网名/密码/虚拟 IP/已选网段，只把节点列表恢复成内置默认 */
    fun applyDefaultTemplate(): String {
        val t = defaultTomlTemplate()
        rawToml = t
        return t
    }

    fun instanceName(): String {
        // 实例名由设备信息自动派生，绝不采用配置文件里的值（那是别的设备的名字）
        return defaultInstanceName()
    }

    /**
     * 选择物理网卡后：
     *  - 记住网卡名和网段，下次启动仍然用它；
     *  - 把网段写入标准 TOML 的 [[proxy_network]]，让组网内其他设备能访问车机所在局域网；
     *  - 切走时只移除「上一次由下拉框写入」的网段，不动用户手写的其他代理网段。
     */
    fun selectNetwork(iface: String, cidr: String) {
        val old = selectedIfaceCidr
        val new = cidr.trim()
        if (old.isNotBlank() && old != new) {
            if (rawToml.isNotBlank()) rawToml = removeProxyCidr(rawToml, old)
            else proxyNetworks = proxyNetworks.filter { it != old }
        }
        selectedIface = iface.trim()
        selectedIfaceCidr = new
        if (new.isBlank()) return
        if (rawToml.isNotBlank()) {
            rawToml = ensureProxyCidr(rawToml, new)
        } else {
            val list = proxyNetworks.toMutableList()
            if (!list.contains(new)) list.add(new)
            proxyNetworks = list
        }
        // 网卡网段是「宣告给对端」的子网代理，不应再作为本机手动路由。
        manualRoutesOn = false
    }

    private fun ensureProxyCidr(toml: String, cidr: String): String {
        val lines = toml.replace("\r\n", "\n").split("\n")
        var i = 0
        while (i < lines.size) {
            if (lines[i].trim() == "[[proxy_network]]") {
                var j = i + 1
                while (j < lines.size && !lines[j].trimStart().startsWith("[")) j++
                if ((i until j).any { lines[it].trim().startsWith("cidr") && lines[it].contains(cidr) }) {
                    return toml.trimEnd() + "\n"
                }
                i = j
            } else i++
        }
        return toml.trimEnd() + "\n\n[[proxy_network]]\ncidr = \"" + cidr.replace("\"", "\\\"") + "\"\n"
    }

    private fun removeProxyCidr(toml: String, cidr: String): String {
        val lines = toml.replace("\r\n", "\n").split("\n")
        val out = mutableListOf<String>()
        var i = 0
        while (i < lines.size) {
            if (lines[i].trim() == "[[proxy_network]]") {
                val block = mutableListOf(lines[i])
                var j = i + 1
                while (j < lines.size && !lines[j].trimStart().startsWith("[")) {
                    block.add(lines[j])
                    j++
                }
                val hit = block.any { line ->
                    val rx = Regex("^\\s*cidr\\s*=\\s*[\"']" + Regex.escape(cidr) + "[\"']")
                    rx.containsMatchIn(line)
                }
                if (!hit) out.addAll(block)
                i = j
            } else {
                out.add(lines[i])
                i++
            }
        }
        return out.joinToString("\n").trimEnd() + "\n"
    }

    /**
     * 把 iOS / 其他端导出的配置标准化为 EasyTier 核心通用 TOML：
     *  - [[peer]] url = "..."  →  uri = "..."（核心只认 uri）
     *  - 单引号字符串 'x' → 双引号 "x"（核心 toml 解析器兼容，但统一更稳）
     *  - 去掉 instance_id（实例 ID 由核心生成，跨端照搬会冲突）
     */
    private fun normalizeToml(input: String): String {
        if (input.isBlank()) return input
        var s = input.replace("\r\n", "\n")
        // url = -> uri = （核心配置只有 peer 会用 url，风险低）
        s = s.replace(Regex("(?m)^(\\s*)url\\s*="), "$1uri =")
        // 去掉 instance_id 行（核心按 instance_name 管理，ID 冲突会导致 TUN 挂不上）
        s = s.replace(Regex("""(?m)^\s*instance_id\s*=.*\n?"""), "")
        // 设备名用车辆系统默认值；用户配置里手填过就尊重用户
        val hasHostname = Regex("(?m)^\\s*hostname\\s*=").containsMatchIn(s)
        if (!hasHostname) s = "hostname = \"" + esc(deviceName) + "\"\n" + s
        // 关键：没有显式 ipv4 时必须 dhcp=true，否则 core 不给本机分配虚拟 IP → 不建 TUN。
        // iOS 导出的配置常常两者都没有，这里自动补上，保证跨端配置拿来即用。
        val hasIpv4 = Regex("(?m)^\\s*ipv4\\s*=").containsMatchIn(s)
        val hasDhcp = Regex("(?m)^\\s*dhcp\\s*=").containsMatchIn(s)
        if (!hasIpv4 && !hasDhcp) {
            // 插到 network_identity 之前（顶层位置）
            s = if (s.contains("[network_identity]")) {
                s.replaceFirst("[network_identity]", "dhcp = true\n\n[network_identity]")
            } else {
                "dhcp = true\n" + s
            }
        }
        return s
    }

    /**
     * 配置是否完整。空配置绝不能传给 JNI：
     * Rust core 遇到空 network_name 会 panic，跨 extern "C" 边界直接 abort 进程，
     * Kotlin 的 try/catch 捕获不到，表现就是「点开始闪退」。
     */
    val isConfigured: Boolean
        get() = if (manualMode && rawToml.isNotBlank()) {
            // 手动模式：只检查文件本身，不掺界面上那两项
            val (n, s) = identityFromToml(rawToml)
            n.isNotBlank() && s.isNotBlank()
        } else networkName.isNotBlank() && networkSecret.isNotBlank()

    val configHint: String
        get() = if (manualMode && rawToml.isNotBlank()) {
            val (n, s) = identityFromToml(rawToml)
            when {
                n.isBlank() && s.isBlank() -> "配置文件缺少可用的 network_name 和 network_secret"
                n.isBlank() -> "配置文件缺少可用的 network_name"
                s.isBlank() -> "配置文件缺少可用的 network_secret"
                else -> ""
            }
        } else when {
            networkName.isBlank() && networkSecret.isBlank() -> "请先填写组网名称和组网密码"
            networkName.isBlank() -> "请先填写组网名称"
            networkSecret.isBlank() -> "请先填写组网密码"
            else -> ""
        }

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("hostname", deviceName)
        o.put("instance_name", instanceNameValue())
        o.put("network_name", networkName)
        o.put("network_secret", networkSecret)
        o.put("quick_preset", quickPreset)
        o.put("manual_mode", manualMode)
        o.put("ipv4", ipv4)
        o.put("peers", JSONArray(peers))
        o.put("proxy_networks", JSONArray(proxyNetworks))
        o.put("auto_connect", autoConnect)
        o.put("boot_auto_start", bootAutoStart)
        o.put("dhcp", dhcpEnabled)
        o.put("raw_toml", rawToml)
        o.put("manual_routes_on", manualRoutesOn)
        o.put("manual_routes", JSONArray(manualRoutes))
        o.put("selected_iface", selectedIface)
        o.put("selected_iface_cidr", selectedIfaceCidr)
        return o
    }

    fun applyJson(o: JSONObject) {
        val edit = sp.edit()
        if (o.has("network_name")) edit.putString(K_NETWORK_NAME, o.getString("network_name"))
        if (o.has("network_secret")) edit.putString(K_NETWORK_SECRET, o.getString("network_secret"))
        if (o.has("ipv4")) edit.putString(K_IPV4, o.getString("ipv4"))
        if (o.has("peers")) edit.putString(K_PEERS, o.getJSONArray("peers").toString())
        if (o.has("proxy_networks")) edit.putString(K_PROXY, o.getJSONArray("proxy_networks").toString())
        if (o.has("auto_connect")) edit.putBoolean(K_AUTO, o.getBoolean("auto_connect"))
        if (o.has("boot_auto_start")) edit.putBoolean(K_BOOT, o.getBoolean("boot_auto_start"))
        if (o.has("raw_toml")) {
            val incoming = normalizeToml(o.getString("raw_toml"))
            edit.putString(K_RAW, incoming)
            // 小白模式：两项组网名/密码覆盖文件；手动模式：文件为准，把两项同步回来
            val manual = o.optBoolean("manual_mode", manualMode)
            edit.putBoolean(K_MANUAL, manual && incoming.isNotBlank())
            if (!manual && incoming.isNotBlank()) {
                edit.putString(
                    K_RAW,
                    setIdentityInToml(incoming, o.optString("network_name", networkName),
                        o.optString("network_secret", networkSecret))
                )
            } else if (manual && incoming.isNotBlank()) {
                val (n, s) = identityFromToml(incoming)
                if (n.isNotBlank()) edit.putString(K_NETWORK_NAME, n)
                if (s.isNotBlank()) edit.putString(K_NETWORK_SECRET, s)
            }
        }
        if (o.has("quick_preset")) edit.putBoolean(K_QUICK_PRESET, o.getBoolean("quick_preset"))
        if (o.has("dhcp")) {
            val v = o.getBoolean("dhcp")
            edit.putBoolean(K_DHCP, v)
            val currentRaw = if (o.has("raw_toml")) o.getString("raw_toml") else rawToml
            if (currentRaw.isNotBlank()) {
                val rewritten = normalizeToml(setDhcpInToml(currentRaw, v))
                val manual = o.optBoolean("manual_mode", manualMode)
                edit.putString(
                    K_RAW,
                    if (manual) rewritten
                    else setIdentityInToml(rewritten, o.optString("network_name", networkName),
                        o.optString("network_secret", networkSecret))
                )
            }
        }
        if (o.has("manual_routes_on")) edit.putBoolean(K_ROUTES_ON, o.getBoolean("manual_routes_on"))
        if (o.has("manual_routes")) {
            val arr = o.getJSONArray("manual_routes")
            val joined = (0 until arr.length()).joinToString("\n") { arr.optString(it) }
            edit.putString(K_ROUTES, joined)
        }
        if (o.has("selected_iface")) edit.putString(K_IFACE, o.optString("selected_iface"))
        if (o.has("selected_iface_cidr")) edit.putString(K_IFACE_CIDR, o.optString("selected_iface_cidr"))
        edit.apply()
    }

    /** 生成 EasyTier TOML 配置（字段名以 easytier-core/src/config/toml.rs 为准） */
    fun toToml(): String {
        // 未配置时返回空串，调用方必须检查 isConfigured，禁止把空配置交给 JNI
        if (!isConfigured) return ""
        // 手动模式：文件即真理，但为保证 TUN 能挂上，仍强制 主机名=实例名、去掉外来 instance_id
        if (manualMode && rawToml.isNotBlank()) return applyPassThrough(sanitizeManual(rawToml))
        // 小白模式：以界面两项为准，其余走内置默认节点
        if (rawToml.isNotBlank()) return applyPassThrough(setIdentityInToml(sanitizeManual(rawToml), networkName, networkSecret))

        val sb = StringBuilder()
        sb.append("dhcp = ").append(if (dhcpEnabled) "true" else "false").append("\n")
        val autoInst = defaultInstanceName()
        sb.append("instance_name = \"").append(esc(autoInst)).append("\"\n")
        // 主机名 = 实例名：组网里一眼能认出是这台车
        sb.append("hostname = \"").append(esc(autoInst)).append("\"\n")
        if (ipv4.isNotBlank()) {
            var ip = ipv4.trim()
            if (!ip.contains("/")) ip += "/24"
            sb.append("ipv4 = \"").append(ip).append("\"\n")
        }
        sb.append("listeners = [\"tcp://0.0.0.0:11010\", \"udp://0.0.0.0:11010\"]\n")
        sb.append("\n[network_identity]\n")
        sb.append("network_name = \"").append(esc(networkName)).append("\"\n")
        sb.append("network_secret = \"").append(esc(networkSecret)).append("\"\n")

        val finalPeers = if (peers.isEmpty()) DEFAULT_PEERS else peers
        finalPeers.forEach { p ->
            sb.append("\n[[peer]]\nuri = \"").append(esc(p)).append("\"\n")
        }
        proxyNetworks.forEach { c ->
            val norm = normalizeCidr(c)
            if (norm != null) sb.append("\n[[proxy_network]]\ncidr = \"").append(esc(norm)).append("\"\n")
        }
        return applyPassThrough(sb.toString())
    }

    /**
     * 穿透模式：往 TOML 注入两个字段（字段名以 easytier-core/src/config/toml.rs 为准）。
     *  - 顶层 socks5_proxy = "socks5://0.0.0.0:<port>"：开本机 SOCKS5 代理入口
     *  - [flags] no_tun = true：核心走 smoltcp 用户态栈，不建 OS TUN 设备，无需 VPN 权限
     *
     * 关键：[flags] 是 TOML table，必须整段追加/合并，不能散落在其他 table 后面（会被并进别的段）。
     * 标准模式不注入任何东西，保持原样。
     */
    private fun applyPassThrough(toml: String): String {
        // 先把上一次注入的痕迹清掉（幂等：重复调用不会叠加）
        val cleaned = stripPassThrough(toml)
        if (!passThroughMode) return cleaned
        var s = cleaned.trimEnd()
        val port = socks5Port
        // 穿透模式要覆盖用户可能自己写的 socks5_proxy，否则顶层出现两个同名键会解析失败
        s = s.replace(Regex("""(?m)^\s*socks5_proxy\s*=.*\n?"""), "")
        // 顶层字段必须放在第一个 [table] 之前，否则会被解析进上一个 table
        s = "socks5_proxy = \"socks5://0.0.0.0:$port\" $PT_MARK\n" + s
        // 已有 [flags] 段 → 在该段内部插入 no_tun（不能另起一个 [flags]，TOML 禁止重复 table）；
        // 没有 → 末尾追加整段。注意 [flags] 之后若还有 [[peer]] 等数组表，插入到段尾即可。
        val line = "no_tun = true $PT_MARK"
        s = if (Regex("""(?m)^\s*\[flags\]\s*$""").containsMatchIn(s)) {
            insertIntoFlags(s, line)
        } else {
            s + "\n\n[flags]\n$line\n"
        }
        return s
    }

    /** 往已有 [flags] 段内插入一行，位置在该段最后一个字段之后、下一个 table 之前 */
    private fun insertIntoFlags(toml: String, line: String): String {
        val lines = toml.split("\n").toMutableList()
        val start = lines.indexOfFirst { it.trim() == "[flags]" }
        if (start < 0) return toml
        var end = lines.size
        for (i in start + 1 until lines.size) {
            if (lines[i].trim().startsWith("[")) { end = i; break }
        }
        // 退到最后一个非空行之后
        var last = end - 1
        while (last > start && lines[last].isBlank()) last--
        lines.add(last + 1, line)
        return lines.joinToString("\n")
    }

    /**
     * 只移除带 PT_MARK 标记的注入行，绝不碰用户自己写的同名配置
     *（否则标准模式会把用户手写的 no_tun / socks5_proxy 误删）。
     */
    private fun stripPassThrough(toml: String): String {
        var s = toml.replace("\r\n", "\n")
        s = s.replace(Regex("""(?m)^\s*socks5_proxy\s*=.*${Regex.escape(PT_MARK)}.*\n?"""), "")
        s = s.replace(Regex("""(?m)^\s*no_tun\s*=.*${Regex.escape(PT_MARK)}.*\n?"""), "")
        return s
    }

    /** 供界面展示用：当前穿透模式的 SOCKS5 代理地址 */
    val socks5Endpoint: String
        get() = "socks5://127.0.0.1:$socks5Port"

    /**
     * 手动配置下发前的安全净化（不改用户语义，只修会让核心报错/挂不上的点）：
     *  - instance_id：外来 ID 跨端冲突会导致 setTunFd 失败 → 删除，让核心自己生成
     *  - instance_name / hostname：**不采用配置文件里的值**（那里常是别人设备的名字或组网名），
     *    一律用本机设备信息自动派生，保证组网里能认出是哪台车
     *  - proxy_network 的 /32：单机掩码等于只代理自己，子网根本不通 → 按 /24 规范化
     *  - mapped_cidr 与 cidr 完全相同属于冗余 → 去掉
     */
    private fun sanitizeManual(toml: String): String {
        var s = toml.replace("\r\n", "\n")
        s = s.replace(Regex("""(?m)^\s*instance_id\s*=.*\n?"""), "")

        // 实例名永远由设备派生，不信任配置文件里的值
        val inst = defaultInstanceName()
        // 先删掉原有的 instance_name / hostname 行，避免重复键
        s = s.replace(Regex("""(?m)^\s*instance_name\s*=\s*["'][^"']*["']\s*\n?"""), "")
        s = s.replace(Regex("""(?m)^\s*hostname\s*=\s*["'][^"']*["']\s*\n?"""), "")
        // 插到文件头部（顶层位置）
        s = "instance_name = \"${esc(inst)}\"\nhostname = \"${esc(inst)}\"\n" + s.trimStart()
        // 修正 `uri ="..."` 这类缺空格的写法，个别解析器会当成非法 key
        s = s.replace(Regex("""(?m)^(\s*(?:uri|cidr|network_name|network_secret)\s*)=\s*"""), "$1 = ")

        // proxy_network：cidr 规范化，并记录该块以便同步 mapped_cidr
        val out = mutableListOf<String>()
        val lines = s.split("\n")
        var i = 0
        while (i < lines.size) {
            if (lines[i].trim() == "[[proxy_network]]") {
                val block = mutableListOf(lines[i])
                var j = i + 1
                while (j < lines.size && !lines[j].trimStart().startsWith("[")) {
                    block.add(lines[j]); j++
                }
                val cidrIdx = block.indexOfFirst { Regex("^\\s*cidr\\s*=").containsMatchIn(it) }
                val rawCidr = if (cidrIdx >= 0)
                    Regex("""["']([^"']+)["']""").find(block[cidrIdx])?.groupValues?.get(1) else null
                val norm = rawCidr?.let { normalizeCidr(it) }
                if (cidrIdx >= 0 && norm != null) {
                    block[cidrIdx] = "cidr = \"$norm\""
                    // 去掉与 cidr 相同的 mapped_cidr 行
                    block.removeAll { l ->
                        Regex("^\\s*mapped_cidr\\s*=").containsMatchIn(l) &&
                            Regex("""["']([^"']+)["']""").find(l)?.groupValues?.get(1) == rawCidr
                    }
                }
                out.addAll(block); i = j
            } else {
                out.add(lines[i]); i++
            }
        }
        return out.joinToString("\n").trimEnd() + "\n"
    }

    /**
     * 规范化子网：/32（或 /31 等单机掩码）改成 /24 —— 单机掩码等于只代理自己，
     * EasyTier 侧无法把整个网段宣告出去，这正是「192.168.40.0/32 导致访问不到」的原因。
     * 返回 null 表示不是合法 CIDR。
     */
    fun normalizeCidr(cidr: String): String? {
        val t = cidr.trim()
        val m = Regex("""^(\d{1,3}(?:\.\d{1,3}){3})(?:/(\d{1,2}))?$""").find(t) ?: return null
        val ip = m.groupValues[1]
        var prefix = m.groupValues[2].toIntOrNull() ?: 24
        if (prefix >= 31) prefix = 24
        val seg = ip.split(".").map { it.toIntOrNull() ?: return null }
        if (seg.any { it > 255 }) return null
        val addr = (seg[0] shl 24) or (seg[1] shl 16) or (seg[2] shl 8) or seg[3]
        val mask = if (prefix == 0) 0 else (0xFFFFFFFF.toInt() shl (32 - prefix))
        val net = addr and mask
        return "${(net shr 24) and 0xFF}.${(net shr 16) and 0xFF}.${(net shr 8) and 0xFF}.${net and 0xFF}/$prefix"
    }

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
}
