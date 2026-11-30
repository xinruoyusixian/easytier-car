package com.easytier.special

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * 端口转发规则。字段名对齐 easytier-core/src/config/toml.rs 的 PortForwardConfig：
 * TOML 数组表是单数 [[port_forward]]（官方英文文档写 port_forwards 是错的），
 * 子字段 proto / bind_addr / dst_addr。
 */
data class PortForwardRule(val proto: String, val bindAddr: String, val dstAddr: String)

/**
 * 核心可选项定义（数据驱动，UI 与 TOML 注入共用一份）。
 * - key：存储键 / TOML 字段名（TOML 里就是这个名字）
 * - kind：SWITCH 写 true/false；TEXT 写字符串；SELECT 写选中值
 * - section：FLAGS → [flags] 段；TOP → 顶层
 * - group：按联动关系分组，同组同属性放一块
 * - options：SELECT 的候选值；def：默认（未设置时核心自己用的值）
 * - implies/excludes：联动——选中 implies 里的项、排斥 excludes 里的项（key 列表）
 */
data class CoreParam(
    val key: String,
    val label: String,
    val kind: Kind,
    val section: Section,
    val group: String,
    val hint: String = "",
    val options: List<String> = emptyList(),
    val def: String = "",
    val excludes: List<String> = emptyList()
) {
    enum class Kind { SWITCH, TEXT, SELECT }
    enum class Section { FLAGS, TOP }
}

/**
 * 按联动关系分组的核心参数表。字段来源：
 *  - [flags] 段：easytier-proto/proto/common.proto 的 Flags（TOML 用 snake_case 字段名）
 *  - 顶层：easytier-core/src/config/toml.rs 的 Config
 * 默认全部不开启（不设置 = 核心用默认值），只有用户显式打开/填写才注入。
 */
object CoreParams {
    const val G_EXIT = "出口与路由"
    const val G_ADDR = "地址与网卡"
    const val G_ENCRYPT = "加密"
    const val G_P2P = "P2P 与打洞"
    const val G_RELAY = "中转与限制"
    const val G_PERF = "性能与压缩"
    const val G_TUNNEL = "隧道加速 (KCP/QUIC)"
    const val G_STUN = "STUN 与公共节点"
    const val G_SECURE = "安全模式凭据"

    val ALL = listOf(
        // —— 出口与路由：exit_nodes 排最前 ——
        CoreParam("exit_nodes", "出口节点 (exit-nodes)", CoreParam.Kind.TEXT, CoreParam.Section.TOP, G_EXIT,
            "转发所有流量的出口节点虚拟 IPv4，多个用逗号/空格/换行分隔，越靠前优先级越高。需对端开启「允许成为出口节点」。", def = ""),
        CoreParam("enable_exit_node", "允许成为出口节点", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_EXIT,
            "允许本机作为其他节点的流量出口。"),
        CoreParam("proxy_forward_by_system", "用系统内核转发子网代理", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_EXIT,
            "用系统内核转发子网代理流量，禁用核心内置 NAT。"),
        CoreParam("relay_all_peer_rpc", "转发所有节点 RPC", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_EXIT,
            "转发所有对等节点的 RPC 包，即使它不在中转白名单内。"),

        // —— 地址与网卡 ——
        CoreParam("dev_name", "TUN 网卡名称 (dev-name)", CoreParam.Kind.TEXT, CoreParam.Section.FLAGS, G_ADDR,
            "可选，指定 TUN 接口名，留空由系统分配。穿透模式 (no_tun) 下无效。"),
        CoreParam("mtu", "MTU", CoreParam.Kind.TEXT, CoreParam.Section.FLAGS, G_ADDR,
            "TUN 链路 MTU，核心默认加密 1360 / 非加密 1380。填数字，范围建议 1200-1500。", def = "1380"),
        CoreParam("bind_device", "连接绑定物理网卡", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_ADDR,
            "把连接套接字绑定到物理设备，避免多网卡路由问题。核心默认开启。"),

        // —— 加密 ——
        CoreParam("enable_encryption", "启用加密", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_ENCRYPT,
            "关闭即命令行 --disable-encryption；必须与所有对端一致，否则互相连不上。", def = "true"),
        CoreParam("encryption_algorithm", "加密算法", CoreParam.Kind.SELECT, CoreParam.Section.FLAGS, G_ENCRYPT,
            "加密算法，需与对端一致。留默认即 aes-gcm。",
            options = listOf("aes-gcm", "", "xor", "chacha20", "aes-gcm-256", "openssl-aes128-gcm", "openssl-aes256-gcm", "openssl-chacha20"), def = "aes-gcm"),

        // —— P2P 与打洞（互斥联动）——
        CoreParam("p2p_only", "仅 P2P 直连", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_P2P,
            "只与已建立 P2P 的节点通信；与「禁用 P2P」「按需 P2P」互斥。",
            excludes = listOf("disable_p2p", "lazy_p2p")),
        CoreParam("lazy_p2p", "按需 P2P", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_P2P,
            "只在有实际流量时才建立 P2P；与「仅 P2P」互斥。", excludes = listOf("p2p_only")),
        CoreParam("disable_p2p", "禁用自动 P2P", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_P2P,
            "禁用普通自动 P2P，仅保留 need-p2p 标记的节点；与「仅 P2P」互斥。", excludes = listOf("p2p_only")),
        CoreParam("need_p2p", "主动 P2P", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_P2P,
            "即使对端启用按需 P2P，本机也主动与它建立直连。"),
        CoreParam("disable_tcp_hole_punching", "禁用 TCP 打洞", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_P2P,
            "关闭 TCP 打洞尝试。"),
        CoreParam("disable_udp_hole_punching", "禁用 UDP 打洞", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_P2P,
            "关闭 UDP 打洞尝试。"),
        CoreParam("disable_sym_hole_punching", "禁用对称 NAT 打洞", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_P2P,
            "禁用基于生日攻击的对称 NAT (NAT4) UDP 打洞，部分运营商会封锁该方式。"),

        // —— 中转与限制 ——
        CoreParam("private_mode", "私有模式", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_RELAY,
            "不允许与本网络名称/密码不同的节点经本节点握手或中转。"),
        CoreParam("relay_network_whitelist", "中转网络白名单", CoreParam.Kind.TEXT, CoreParam.Section.FLAGS, G_RELAY,
            "仅转发白名单网络的流量，支持通配符，多个用空格分隔。默认 *。", def = "*"),
        CoreParam("tcp_whitelist", "TCP 端口白名单", CoreParam.Kind.TEXT, CoreParam.Section.TOP, G_RELAY,
            "允许的 TCP 端口，支持单端口 80 与范围 8000-9000，多个用逗号分隔。"),
        CoreParam("udp_whitelist", "UDP 端口白名单", CoreParam.Kind.TEXT, CoreParam.Section.TOP, G_RELAY,
            "允许的 UDP 端口，格式同上。"),
        CoreParam("disable_relay_kcp", "禁止中转 KCP", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_RELAY,
            "禁止本节点转发 KCP 数据包，避免流量过度消耗。"),
        CoreParam("enable_relay_foreign_network_kcp", "允许中转外部网络 KCP", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_RELAY,
            "作为共享节点时也转发其他网络的 KCP 包。"),

        // —— 性能与压缩 ——
        CoreParam("latency_first", "延迟优先", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_PERF,
            "优先走最低延迟路径，默认走最短路径。"),
        CoreParam("multi_thread", "多线程运行时", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_PERF,
            "使用多线程运行时。核心默认开启；线程数需大于 2 才有意义。", def = "true"),
        CoreParam("multi_thread_count", "线程数", CoreParam.Kind.TEXT, CoreParam.Section.FLAGS, G_PERF,
            "多线程模式下的线程数，必须大于 2，默认 2。", def = "2"),
        CoreParam("data_compress_algo", "数据压缩", CoreParam.Kind.SELECT, CoreParam.Section.FLAGS, G_PERF,
            "链路压缩算法，默认 none。压缩需对端支持。",
            options = listOf("None", "Zstd", "Lzo"), def = "None"),
        CoreParam("foreign_relay_bps_limit", "外部中转限速 (bps)", CoreParam.Kind.TEXT, CoreParam.Section.FLAGS, G_PERF,
            "限制转发外部网络的带宽，单位 bit/s。留空为不限速。"),
        CoreParam("disable_ipv6", "禁用 IPv6", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_PERF,
            "关闭 IPv6（TOML 写 enable_ipv6 = false）。"),

        // —— 隧道加速 ——
        CoreParam("enable_kcp_proxy", "启用 KCP 代理", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_TUNNEL,
            "把 TCP 流转为 KCP，提升 UDP 丢包网络的吞吐与延迟。"),
        CoreParam("disable_kcp_input", "拒绝 KCP 输入", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_TUNNEL,
            "不允许其他节点用 KCP 代理连到本机。"),
        CoreParam("enable_quic_proxy", "启用 QUIC 代理", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_TUNNEL,
            "把 TCP 流转为 QUIC，提升丢包网络表现。"),
        CoreParam("disable_quic_input", "拒绝 QUIC 输入", CoreParam.Kind.SWITCH, CoreParam.Section.FLAGS, G_TUNNEL,
            "不允许其他节点用 QUIC 代理连到本机。"),

        // —— STUN 与公共节点 ——
        CoreParam("stun_servers", "STUN 服务器 (IPv4)", CoreParam.Kind.TEXT, CoreParam.Section.TOP, G_STUN,
            "覆盖内置 STUN 列表，多个用逗号/空格/换行分隔；填了但留空表示不用 STUN。"),
        CoreParam("stun_servers_v6", "STUN 服务器 (IPv6)", CoreParam.Kind.TEXT, CoreParam.Section.TOP, G_STUN,
            "覆盖内置 IPv6 STUN 列表，格式同上。"),

        // —— 安全模式凭据（补充，已有开关/公钥在高级面板）——
        CoreParam("local_private_key", "本地静态私钥 (Base64)", CoreParam.Kind.TEXT, CoreParam.Section.FLAGS, G_SECURE,
            "安全模式下本机固定私钥，共享节点建议固定；通常填了公钥会自动派生，两者二选一。写进 [secure_mode]。")
    )

    /** 需要写到 [secure_mode] 段而非 [flags]/顶层的 key */
    val SECURE_KEYS = setOf("local_private_key", "local_public_key", "credential", "credential_file")
    /** 布尔取反字段：UI 开关语义是「禁用 X」，TOML 写正向字段 = false */
    val NEGATIVE_KEYS = setOf("disable_ipv6") // enable_encryption 直接是正向开关
    /** 顶层数组字段：TOML 写成 ["a", "b"] */
    val TOP_ARRAY_KEYS = setOf("exit_nodes", "tcp_whitelist", "udp_whitelist", "stun_servers", "stun_servers_v6")
    val GROUP_ORDER = listOf(G_EXIT, G_ADDR, G_ENCRYPT, G_P2P, G_RELAY, G_PERF, G_TUNNEL, G_STUN, G_SECURE)
    fun byKey(key: String) = ALL.firstOrNull { it.key == key }
}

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
        ?: "et"

    companion object {
        const val INSTANCE_NAME = "et"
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
        /** 端口转发规则列表（JSON），字段名对齐核心 [[port_forward]] */
        private const val K_PORT_FORWARDS = "port_forwards"
        /** 发现地址（http/https/txt/srv），注入为 [[peer]]，与内置节点共存 */
        private const val K_DISCOVERY = "discovery_urls"
        /** 安全模式：整段 [secure_mode] 由 App 托管，凭据功能留给管理端 */
        private const val K_SECURE_MODE = "secure_mode"
        private const val K_LOCAL_PUBLIC_KEY = "local_public_key"
        /** 魔法 DNS：accept_dns 开关 + 域名区域（默认 et.net.） */
        private const val K_MAGIC_DNS = "magic_dns"
        private const val K_MAGIC_DNS_DOMAIN = "magic_dns_domain"
        /**
         * 核心参数（Advanced Core Options）：key -> 值字符串，默认不注入，开启/填写后才写进 TOML。
         * 字段名对齐 easytier-proto/proto/common.proto 的 Flags 与 easytier-core/src/config/toml.rs 的 Config 顶层字段。
         */
        private const val K_CORE_PARAMS = "core_params"
        /** 静态虚拟 IP：非空时取代 dhcp（静态优先），格式 IPv4/CIDR */
        private const val K_STATIC_IPV4 = "static_ipv4"
        /** 注入到 TOML 行尾的标记，stripPassThrough 只清带此标记的行，绝不误删用户手写配置 */
        private const val PT_MARK = "# easytier-car:pass-through"
        /** 高级选项注入标记：只清带标记的行/段，绝不误删用户手写配置 */
        private const val OPT_MARK = "# easytier-car:option"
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

    /**
     * 端口转发规则（可选）。核心字段是 [[port_forward]]，一组 proto/bind_addr/dst_addr。
     * 只在 App 高级面板里维护，存储用 JSON；注入 TOML 时带 OPT_MARK，手动模式不误删用户手写规则。
     */
    var portForwards: List<PortForwardRule>
        get() {
            val raw = sp.getString(K_PORT_FORWARDS, "[]") ?: "[]"
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    PortForwardRule(
                        o.optString("proto", "tcp"),
                        o.optString("bind_addr", ""),
                        o.optString("dst_addr", "")
                    )
                }.filter { it.bindAddr.isNotBlank() && it.dstAddr.isNotBlank() }
            } catch (e: Exception) { emptyList() }
        }
        set(v) {
            val arr = JSONArray()
            v.forEach { r ->
                val o = JSONObject()
                o.put("proto", if (r.proto.equals("udp", true)) "udp" else "tcp")
                o.put("bind_addr", r.bindAddr.trim())
                o.put("dst_addr", r.dstAddr.trim())
                arr.put(o)
            }
            sp.edit().putString(K_PORT_FORWARDS, arr.toString()).apply()
        }

    /**
     * 发现地址（可选）：http(s):// / txt:// / srv:// 解析对端真实连接地址。
     * 存成 URI 列表，注入到最终 TOML 的 [[peer]]，和内置节点共存，不覆盖用户已有节点。
     */
    var discoveryUrls: List<String>
        get() {
            val raw = sp.getString(K_DISCOVERY, "[]") ?: "[]"
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { arr.getString(it) }
                    .filter { it.matches(Regex("""^(https?|txt|srv)://.+""", RegexOption.IGNORE_CASE)) }
            } catch (e: Exception) { emptyList() }
        }
        set(v) {
            sp.edit().putString(K_DISCOVERY, JSONArray(v.map { it.trim() }.filter { it.isNotBlank() }).toString()).apply()
        }

    /** 安全模式开关（可选，默认关）。开启要求对端也升级，连不上就关掉。 */
    var secureMode: Boolean
        get() = sp.getBoolean(K_SECURE_MODE, false)
        set(v) = sp.edit().putBoolean(K_SECURE_MODE, v).apply()

    /**
     * 固定公钥（可选）：共享节点侧显式保存私钥后，把对应公钥贴到这里做身份锁定。
     * 只写进 [secure_mode] 段，核心会自动由私钥派生，留空则省略该行。
     */
    var localPublicKey: String
        get() = sp.getString(K_LOCAL_PUBLIC_KEY, "") ?: ""
        set(v) = sp.edit().putString(K_LOCAL_PUBLIC_KEY, v.trim()).apply()

    /**
     * 静态虚拟 IP（可选）。非空时取代 dhcp（静态优先），格式 IPv4 或 IPv4/CIDR。
     * 与 DHCP 开关互斥：填了静态 IP，UI 里 DHCP 开关会被禁用并忽略。
     */
    var staticIpv4: String
        get() = sp.getString(K_STATIC_IPV4, "") ?: ""
        set(v) = sp.edit().putString(K_STATIC_IPV4, v.trim()).apply()

    /**
     * 核心参数表（key -> 值）。默认空 = 全部不开启，核心用自身默认值。
     * 只存用户显式设置过的项；取消设置请调用 clearCoreParam。
     */
    var coreParams: MutableMap<String, String>
        get() {
            val raw = sp.getString(K_CORE_PARAMS, "{}") ?: "{}"
            return try {
                val o = JSONObject(raw)
                val names = o.names() ?: return mutableMapOf()
                (0 until o.length()).associate { names[it] as String to o.getString(names[it] as String) }.toMutableMap()
            } catch (e: Exception) { mutableMapOf() }
        }
        set(v) {
            val o = JSONObject()
            v.forEach { (k, value) -> if (value.isNotBlank()) o.put(k, value) }
            sp.edit().putString(K_CORE_PARAMS, o.toString()).apply()
        }

    fun coreParam(key: String): String = coreParams[key] ?: ""
    fun setCoreParam(key: String, value: String) {
        val m = coreParams
        if (value.isBlank()) m.remove(key) else m[key] = value
        coreParams = m
    }
    /** 开关类：是否开启（值为 "1"） */
    fun coreSwitch(key: String): Boolean = coreParams[key] == "1"
    fun setCoreSwitch(key: String, on: Boolean) = setCoreParam(key, if (on) "1" else "")

    /**
     * 联动：开启某开关时，自动清掉它的互斥项（P2P 那组）。返回被清掉的项。
     */
    fun applyExclusions(key: String): List<String> {
        val def = CoreParams.byKey(key) ?: return emptyList()
        if (def.excludes.isEmpty()) return emptyList()
        val m = coreParams
        val removed = mutableListOf<String>()
        def.excludes.forEach { other ->
            if (m.containsKey(other)) { m.remove(other); removed.add(other) }
        }
        coreParams = m
        return removed
    }

    /**
     * 魔法 DNS 开关（可选，默认关）。核心写入 [flags] accept_dns = true，
     * Android 侧还要把 TUN 的 DNS 指向 100.100.100.101 才真正生效（见 EtVpnService）。
     */
    var magicDns: Boolean
        get() = sp.getBoolean(K_MAGIC_DNS, false)
        set(v) = sp.edit().putBoolean(K_MAGIC_DNS, v).apply()

    /** 魔法 DNS 顶级域，默认 et.net.；写入 [dns] domain */
    var magicDnsDomain: String
        get() = sp.getString(K_MAGIC_DNS_DOMAIN, "") ?: ""
        set(v) = sp.edit().putString(K_MAGIC_DNS_DOMAIN, v.trim()).apply()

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
        // dhcp / ipv4 由高级功能统一托管（静态优先），模板里不写死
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
    fun instanceNameValue(): String = instanceName().ifBlank { defaultInstanceName() }

    /**
     * 默认实例名：由设备型号自动派生（如 Salvator-X-r8a7795 → et-Salvator），
     * 保证多台车加入同一组网时不会撞名，也不需要用户填任何东西。
     */
    fun defaultInstanceName(): String {
        val base = deviceName.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        if (base.isBlank() || base.equals("unknown", true)) return INSTANCE_NAME
        // 取型号里第一个有辨识度的字母段（跳过纯数字/太短的）
        val short = base.split("_", "-")
            .firstOrNull { it.length >= 3 && it.any { c -> c.isLetter() } && !it.all { c -> c.isDigit() } }
            ?: base.take(12)
        return "et-$short"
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
            // 带 OPT_MARK，交给 applyDhcpAndStatic 统一按 App 设置替换（静态优先），避免重复键
            val line = "dhcp = true $OPT_MARK\n"
            s = if (s.contains("[network_identity]")) {
                s.replaceFirst("[network_identity]", line + "\n[network_identity]")
            } else line + s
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
        o.put("pass_through", passThroughMode)
        o.put("socks5_port", socks5Port)
        val pf = JSONArray()
        portForwards.forEach { r ->
            val ro = JSONObject()
            ro.put("proto", r.proto); ro.put("bind_addr", r.bindAddr); ro.put("dst_addr", r.dstAddr)
            pf.put(ro)
        }
        o.put("port_forwards", pf)
        o.put("secure_mode", secureMode)
        o.put("local_public_key", localPublicKey)
        o.put("magic_dns", magicDns)
        o.put("magic_dns_domain", magicDnsDomain)
        o.put("discovery_urls", JSONArray(discoveryUrls))
        o.put("static_ipv4", staticIpv4)
        val core = JSONObject()
        coreParams.forEach { (k, v) -> core.put(k, v) }
        o.put("core_params", core)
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
        if (o.has("pass_through")) edit.putBoolean(K_PASS_THROUGH, o.getBoolean("pass_through"))
        if (o.has("socks5_port")) {
            val p = o.optInt("socks5_port", DEFAULT_SOCKS5_PORT)
            if (p in 1..65535) edit.putInt(K_SOCKS5_PORT, p)
        }
        if (o.has("port_forwards")) {
            val arr = o.getJSONArray("port_forwards")
            val rules = (0 until arr.length()).map { i ->
                val ro = arr.getJSONObject(i)
                PortForwardRule(
                    ro.optString("proto", "tcp"),
                    ro.optString("bind_addr", ""),
                    ro.optString("dst_addr", "")
                )
            }
            val pfArr = JSONArray()
            rules.forEach { r ->
                val ro = JSONObject()
                ro.put("proto", if (r.proto.equals("udp", true)) "udp" else "tcp")
                ro.put("bind_addr", r.bindAddr.trim())
                ro.put("dst_addr", r.dstAddr.trim())
                pfArr.put(ro)
            }
            edit.putString(K_PORT_FORWARDS, pfArr.toString())
        }
        if (o.has("secure_mode")) edit.putBoolean(K_SECURE_MODE, o.getBoolean("secure_mode"))
        if (o.has("local_public_key")) edit.putString(K_LOCAL_PUBLIC_KEY, o.optString("local_public_key").trim())
        if (o.has("magic_dns")) edit.putBoolean(K_MAGIC_DNS, o.getBoolean("magic_dns"))
        if (o.has("magic_dns_domain")) edit.putString(K_MAGIC_DNS_DOMAIN, o.optString("magic_dns_domain").trim())
        if (o.has("discovery_urls")) {
            val arr = o.getJSONArray("discovery_urls")
            edit.putString(K_DISCOVERY, JSONArray((0 until arr.length()).map { arr.optString(it) }).toString())
        }
        if (o.has("static_ipv4")) edit.putString(K_STATIC_IPV4, o.optString("static_ipv4").trim())
        if (o.has("core_params")) {
            val c = o.getJSONObject("core_params")
            val cm = mutableMapOf<String, String>()
            val cn = c.names()
            if (cn != null) (0 until c.length()).forEach { cm.put(cn[it] as String, c.getString(cn[it] as String)) }
            val co = JSONObject(); cm.forEach { (k, v) -> if (v.isNotBlank()) co.put(k, v) }
            edit.putString(K_CORE_PARAMS, co.toString())
        }
        edit.apply()
    }

    /** 生成 EasyTier TOML 配置（字段名以 easytier-core/src/config/toml.rs 为准） */
    fun toToml(): String {
        // 未配置时返回空串，调用方必须检查 isConfigured，禁止把空配置交给 JNI
        if (!isConfigured) return ""
        // 手动模式：文件即真理，但为保证 TUN 能挂上，仍强制 主机名=实例名、去掉外来 instance_id
        if (manualMode && rawToml.isNotBlank()) return applyAdvanced(sanitizeManual(rawToml))
        // 小白模式：以界面两项为准，其余走内置默认节点
        if (rawToml.isNotBlank()) return applyAdvanced(setIdentityInToml(sanitizeManual(rawToml), networkName, networkSecret))

        val sb = StringBuilder()
        // dhcp / ipv4 统一由 applyDhcpAndStatic 注入（静态优先），这里不再写，避免重复键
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
        return applyAdvanced(sb.toString())
    }

    /**
     * 所有可选项的统一注入入口：穿透模式 + 端口转发 + 安全模式。
     * 各项独立带标记、独立清理，互不干扰；顺序固定，重复调用幂等。
     */
    private fun applyAdvanced(toml: String): String {
        var s = applyPassThrough(toml)
        s = applyPortForwards(s)
        s = applyDiscovery(s)
        s = applySecureMode(s)
        s = applyMagicDns(s)
        s = applyDhcpAndStatic(s)
        s = applyCoreParams(s)
        return s
    }

    /**
     * DHCP / 静态 IP：带标记行清理，保证幂等且不误删用户手写。
     *  - 静态 IP 非空：删掉带标记的 dhcp 行，注入 ipv4 = "..."（静态优先）
     *  - 静态 IP 为空：按 dhcpEnabled 注入 dhcp = true/false
     * 两者都只写带 OPT_MARK 的行；用户手写且无标记的 dhcp/ipv4 不碰（核心按静态优先处理，与文档一致）。
     */
    private fun applyDhcpAndStatic(toml: String): String {
        var s = toml.replace(Regex("""(?m)^\s*dhcp\s*=.*${Regex.escape(OPT_MARK)}.*\n?"""), "")
        s = s.replace(Regex("""(?m)^\s*ipv4\s*=.*${Regex.escape(OPT_MARK)}.*\n?"""), "")
        val staticIp = staticIpv4.trim()
        val line = if (staticIp.isNotBlank()) {
            var ip = staticIp
            if (!ip.contains("/")) ip += "/24"
            "ipv4 = \"${esc(ip)}\" $OPT_MARK"
        } else {
            "dhcp = ${if (dhcpEnabled) "true" else "false"} $OPT_MARK"
        }
        // 顶层字段：必须在第一个 [table] 之前
        val firstTable = Regex("""(?m)^\[""").find(s)
        s = if (firstTable != null) {
            s.substring(0, firstTable.range.first) + line + "\n" + s.substring(firstTable.range.first)
        } else s.trimEnd() + "\n" + line + "\n"
        return s
    }

    /**
     * 核心参数统一注入。默认全关，只把用户显式设置的项写进 TOML。
     * 按 section 分流：FLAGS → [flags] 段内带标记行；TOP → 顶层带标记行；
     * SECURE → 并入 [secure_mode]（在 applySecureMode 之后追加带标记行）。
     * 全部带 OPT_MARK，重复调用先清后写，幂等。
     */
    private fun applyCoreParams(toml: String): String {
        if (coreParams.isEmpty()) return toml
        var s = toml

        // 1) 先清掉上次注入的所有带标记核心参数行（flags / 顶层 / secure 里的都清）
        CoreParams.ALL.forEach { p ->
            val keyRx = Regex.escape(p.key)
            s = s.replace(Regex("""(?m)^\s*${keyRx}\s*=.*${Regex.escape(OPT_MARK)}.*\n?"""), "")
        }
        // 取反字段实际写的是正向名（如 disable_ipv6 → enable_ipv6）
        s = s.replace(Regex("""(?m)^\s*enable_ipv6\s*=.*${Regex.escape(OPT_MARK)}.*\n?"""), "")

        // 2) 收集要注入的行，按目标段分组
        val flagLines = mutableListOf<String>()
        val topLines = mutableListOf<String>()
        val secureLines = mutableListOf<String>()
        coreParams.forEach { (key, value) ->
            val p = CoreParams.byKey(key) ?: return@forEach
            val line: String = when (p.kind) {
                CoreParam.Kind.SWITCH -> {
                    if (value != "1") return@forEach
                    // 取反字段写正向 false；其余写 true
                    val tomKey = if (key in CoreParams.NEGATIVE_KEYS) "enable_ipv6" else key
                    val v = if (key in CoreParams.NEGATIVE_KEYS) "false" else "true"
                    "$tomKey = $v $OPT_MARK"
                }
                CoreParam.Kind.SELECT -> {
                    // 选中值等于默认值 → 不注入（用核心默认）
                    if (value == p.def) return@forEach
                    val v = if (value.isEmpty()) "\"\"" else "\"${esc(value)}\""
                    // 压缩算法 proto 枚举值是 None/Zstd/Lzo，字段名 data_compress_algo
                    "$key = $v $OPT_MARK"
                }
                CoreParam.Kind.TEXT -> {
                    if (value.isBlank()) return@forEach
                    if (key in CoreParams.TOP_ARRAY_KEYS) {
                        val items = value.split(Regex("""[,\s，]+""")).map { it.trim() }.filter { it.isNotBlank() }
                        "${key} = [${items.joinToString(", ") { "\"${esc(it)}\"" }}] $OPT_MARK"
                    } else if (key == "mtu" || key == "multi_thread_count" || key == "foreign_relay_bps_limit") {
                        "$key = ${value.trim()} $OPT_MARK"
                    } else {
                        "$key = \"${esc(value.trim())}\" $OPT_MARK"
                    }
                }
            }
            when {
                key in CoreParams.SECURE_KEYS -> secureLines.add(line)
                p.section == CoreParam.Section.FLAGS -> flagLines.add(line)
                else -> topLines.add(line)
            }
        }

        // 3) 顶层行插到第一个 table 之前
        if (topLines.isNotEmpty()) {
            val firstTable = Regex("""(?m)^\[""").find(s)
            val block = topLines.joinToString("\n") + "\n"
            s = if (firstTable != null) {
                s.substring(0, firstTable.range.first) + block + s.substring(firstTable.range.first)
            } else s.trimEnd() + "\n" + block
        }

        // 4) [flags] 行并入已有段（没有就整段追加），插在段尾
        if (flagLines.isNotEmpty()) {
            s = if (Regex("""(?m)^\s*\[flags\]\s*$""").containsMatchIn(s)) {
                var out = s
                flagLines.forEach { out = insertIntoFlags(out, it) }
                out
            } else s.trimEnd() + "\n\n[flags]\n" + flagLines.joinToString("\n") + "\n"
        }

        // 5) 安全模式凭据行并入 [secure_mode]（段已由 applySecureMode 建好；若用户没开安全模式则补建）
        if (secureLines.isNotEmpty()) {
            val hasSecure = Regex("""(?m)^\s*\[secure_mode\]\s*$""").containsMatchIn(s)
            s = if (hasSecure) {
                var out = s
                secureLines.forEach { out = appendIntoTable(out, "[secure_mode]", it) }
                out
            } else {
                s.trimEnd() + "\n\n[secure_mode]\nenabled = true $OPT_MARK\n" + secureLines.joinToString("\n") + "\n"
            }
        }
        return s
    }

    /** 往指定 table 段内追加一行（段尾、下一个 table 之前） */
    private fun appendIntoTable(toml: String, header: String, line: String): String {
        val lines = toml.split("\n").toMutableList()
        val start = lines.indexOfFirst { it.trim() == header }
        if (start < 0) return toml
        var end = lines.size
        for (i in start + 1 until lines.size) {
            if (lines[i].trim().startsWith("[")) { end = i; break }
        }
        var last = end - 1
        while (last > start && lines[last].isBlank()) last--
        lines.add(last + 1, line)
        return lines.joinToString("\n")
    }

    /**
     * 发现地址：作为额外的 [[peer]] 注入。注意 [[peer]] 是数组表，可以合法重复多次，
     * 所以追加即可，不会和内置/手写节点冲突。只清带标记的段。
     */
    private fun applyDiscovery(toml: String): String {
        var s = stripTaggedBlocks(toml, "[[peer]]", OPT_MARK)
        val urls = discoveryUrls
        if (urls.isEmpty()) return s
        val sb = StringBuilder(s.trimEnd())
        urls.forEach { u ->
            sb.append("\n\n[[peer]]\nuri = \"").append(esc(u)).append("\" ").append(OPT_MARK).append("\n")
        }
        return sb.toString()
    }

    /**
     * 端口转发：核心字段是单数 [[port_forward]]（已核对 easytier-core/src/config/toml.rs）。
     * 先清掉上次注入的带标记段，再按当前规则重注入。用户手写的不带标记的 [[port_forward]]
     * 原样保留，绝不误删。bind_addr / dst_addr 做 IPv4:port 的基本校验，非法规则跳过，
     * 避免把核心搞崩（配置错误在 Rust 侧 panic 会直接 abort 进程）。
     */
    private fun applyPortForwards(toml: String): String {
        var s = stripTaggedBlocks(toml, "[[port_forward]]", OPT_MARK)
        val rules = portForwards.filter { validAddr(it.bindAddr) && validAddr(it.dstAddr) }
        if (rules.isEmpty()) return s
        val sb = StringBuilder(s.trimEnd())
        rules.forEach { r ->
            sb.append("\n\n[[port_forward]]\n")
                .append("proto = \"").append(if (r.proto.equals("udp", true)) "udp" else "tcp").append("\"\n")
                .append("bind_addr = \"").append(esc(r.bindAddr)).append("\"\n")
                .append("dst_addr = \"").append(esc(r.dstAddr)).append("\" ")
                .append(OPT_MARK).append("\n")
        }
        return sb.toString()
    }

    /** 校验 IPv4:端口（端口 1-65535），用于端口转发的两个地址字段 */
    private fun validAddr(addr: String): Boolean {
        val m = Regex("""^(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})$""").find(addr.trim()) ?: return false
        if (m.groupValues[1].split(".").any { it.toIntOrNull()?.let { n -> n in 0..255 } != true }) return false
        return m.groupValues[2].toIntOrNull()?.let { it in 1..65535 } == true
    }

    /**
     * 删除 TOML 中带指定标记的整个 table 段（含数组表 [[...]]）。
     * 只匹配段内任一行带 OPT_MARK 的块；用户手写段没有标记，会被完整保留。
     */
    private fun stripTaggedBlocks(toml: String, header: String, mark: String): String {
        val lines = toml.replace("\r\n", "\n").split("\n")
        val out = mutableListOf<String>()
        var i = 0
        while (i < lines.size) {
            if (lines[i].trim() == header) {
                val block = mutableListOf(lines[i])
                var j = i + 1
                while (j < lines.size && !lines[j].trimStart().startsWith("[")) {
                    block.add(lines[j]); j++
                }
                if (!block.any { it.contains(mark) }) out.addAll(block)
                i = j
            } else {
                out.add(lines[i]); i++
            }
        }
        return out.joinToString("\n").trimEnd() + "\n"
    }

    /**
     * 安全模式：[secure_mode] 是普通 table（不能重复），先清带标记段再按开关重注入。
     * 只写 enabled + 可选 local_public_key；private_key / credential 不落 App，交管理端，
     * 避免把高敏感私钥存进 SharedPreferences。用户手写的安全模式段没有标记，原样保留。
     */
    private fun applySecureMode(toml: String): String {
        var s = stripTaggedBlocks(toml, "[secure_mode]", OPT_MARK)
        if (!secureMode) return s
        val sb = StringBuilder(s.trimEnd())
        sb.append("\n\n[secure_mode]\n")
            .append("enabled = true ").append(OPT_MARK).append("\n")
        val pk = localPublicKey.trim()
        if (pk.isNotBlank()) {
            sb.append("local_public_key = \"").append(esc(pk)).append("\" ").append(OPT_MARK).append("\n")
        }
        return sb.toString()
    }

    /**
     * 魔法 DNS（可选）：字段名核对自官方 docs/magic-dns-records.md 与 toml.rs：
     *  - [flags] accept_dns = true  —— 让核心接受/开启魔法 DNS
     *  - [dns]   domain = "et.net." —— 顶级域，新版本替代已弃用的 flags.tld_dns_zone
     * Android 侧另需把 TUN DNS 指向 100.100.100.101（见 EtVpnService），否则系统解析器不会问过来。
     * 幂等：accept_dns 按标记行清理（不能整段删 [flags]，里面还有 no_tun 等），[dns] 按标记段清理。
     */
    private fun applyMagicDns(toml: String): String {
        var s = toml.replace(Regex("""(?m)^\s*accept_dns\s*=.*${Regex.escape(OPT_MARK)}.*\n?"""), "")
        s = stripTaggedBlocks(s, "[dns]", OPT_MARK)
        if (!magicDns) return s
        val line = "accept_dns = true $OPT_MARK"
        s = if (Regex("""(?m)^\s*\[flags\]\s*$""").containsMatchIn(s)) {
            insertIntoFlags(s, line)
        } else {
            s.trimEnd() + "\n\n[flags]\n$line\n"
        }
        val domain = magicDnsDomain.trim().trimEnd('.').ifBlank { "${instanceNameValue()}.et.net" }
        val sb = StringBuilder(s.trimEnd())
        sb.append("\n\n[dns]\n")
            .append("domain = \"").append(esc(domain)).append("\" ").append(OPT_MARK).append("\n")
        return sb.toString()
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
