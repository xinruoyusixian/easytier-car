# 网页控制台 API

App 前台服务里自带一个 HTTP 服务，用的是**纯 Java `ServerSocket`**，端口 **9090**。
没有用 WebView、没有用 Ktor/NanoHTTPD，也没有外部依赖 —— 车机离线环境也能跑。

- 基址：`http://<车机IP>:9090`
- 根路径 `/` 返回内置的网页控制台（`assets/web/index.html`，单文件）
- 所有 `/api/*` 返回 JSON，除 `/api/log/raw` 返回纯文本
- 已开 CORS（`Access-Control-Allow-Origin: *`），支持 `OPTIONS` 预检，可跨域调用
- 读超时 15 秒

## 接口清单

| 方法 | 路径 | 作用 |
| --- | --- | --- |
| GET | `/` `/index.html` | 网页控制台 |
| GET | `/api/status` | 运行状态 + 节点列表 + 流量 |
| POST | `/api/start` | 启动服务 / 拉起实例 |
| POST | `/api/stop` | **只断开** EasyTier + TUN，服务与网页仍在线 |
| POST | `/api/restart` | 断开后重连 |
| POST | `/api/import` | 粘贴 TOML → 进手动模式 → 立即重启生效 |
| POST | `/api/quick` | 只填组网名 + 密码 → 简单模式 |
| GET | `/api/effective` | 真正下发给核心的 TOML（已净化） |
| GET | `/api/config` | 全部配置项（原始） |
| POST | `/api/config` | 批量修改配置项 |
| GET | `/api/log` | 日志 JSON |
| GET | `/api/log/raw` | 日志纯文本 |
| POST | `/api/log/clear` | 清空日志 |
| POST | `/api/openconsole` | 在车机上把 App 拉到前台 |

## GET /api/status

```bash
curl http://192.168.40.140:9090/api/status
```

返回（字段较多，节选）：

```json
{
  "running": true,
  "version": "2.7.1-36ba7fb0~-20261126",
  "network_name": "myxw94",
  "peers": 5,
  "rx": 95869,
  "tx": 130164,
  "peer_list": [
    { "hostname": "PublicServer_Arisu", "protocol": "中继", "rx": 0, "tx": 0 },
    { "hostname": "PublicServer_Murphy-EasyTier", "protocol": "直连", "lat_ms": 100, "rx": 2058, "tx": 37237 }
  ],
  "service_running": true,
  "configured": true,
  "config_hint": "",
  "vpn": true,
  "http_ready": true,
  "http_error": null,
  "local_ip": "192.168.40.140",
  "uptime_ms": 3721000,
  "ipv4": "10.126.126.5/24",
  "rx_speed": 1024,
  "tx_speed": 2048
}
```

| 字段 | 说明 |
| --- | --- |
| `running` | 实例在跑且已拿到虚拟 IP |
| `service_running` | 前台服务在跑（即使 EasyTier 断开也是 true） |
| `configured` / `config_hint` | 配置是否完整；不完整时 hint 说明缺什么 |
| `vpn` | TUN 是否已挂上 |
| `rx` / `tx` | 累计字节 |
| `rx_speed` / `tx_speed` | 实时速率（B/s） |
| `peer_list[].protocol` | `直连` / `中继` |
| `peer_list[].lat_ms` | 直连时才有延迟 |

> **性能提示**：这个接口**不调用** JNI 的 `collectNetworkInfos`。
> 早期版本在这里做过诊断输出，车机上 JNI 调用很慢，每 5 秒刷新一次会把 HTTP 线程拖住，
> 现象就是"网页按钮点了没反应、日志也加载不出来"。已移除，别再加回来。

## POST /api/start

```bash
curl -X POST http://192.168.40.140:9090/api/start
```

- 配置不完整时：`{"ok":false,"error":"请先填写组网名称和组网密码"}`
- 成功：`{"ok":true}`

## POST /api/stop

只停 EasyTier 实例和 TUN，**前台服务与 HTTP 端口保留**，所以停完还能从网页再点启动。

```bash
curl -X POST http://192.168.40.140:9090/api/stop    # → {"ok":true}
```

## POST /api/restart

```bash
curl -X POST http://192.168.40.140:9090/api/restart  # → {"ok":true}
```

改完配置想立刻生效就用它（`/api/import`、`/api/quick`、`/api/config` 内部已经自动调用）。

## POST /api/import —— 粘贴跨端配置

请求体：

```json
{ "toml": "dhcp = true\ninstance_name = 'xxx'\n[network_identity]\nnetwork_name = 'n'\nnetwork_secret = 's'\n" }
```

```bash
curl -X POST http://192.168.40.140:9090/api/import \
  -H "Content-Type: application/json" \
  --data-binary @cfg.json
```

> 用 `--data-binary` 而不是 `-d`。中文/多行 TOML 用 `-d` 会被 shell 转义弄坏。

响应：

```json
{
  "ok": true,
  "manual_mode": true,
  "network_name": "myxw94",
  "effective_toml": "instance_name = \"car-Salvator\"\nhostname = \"car-Salvator\"\ndhcp = true\n..."
}
```

行为：

1. 保存为 `raw_toml`，置 `manual_mode = true`
2. 自动把 `auto_connect` 设为 true
3. 同步 `BootReceiver` 组件开关
4. 重启实例
5. 回传 `effective_toml`（**净化后**的真实配置）

## POST /api/quick —— 两步连通

```json
{ "network_name": "my_network", "network_secret": "my_secret" }
```

```bash
curl -X POST http://192.168.40.140:9090/api/quick \
  -H "Content-Type: application/json" \
  -d '{"network_name":"my_network","network_secret":"my_secret"}'
```

- 两项任一为空 → `{"ok":false,"error":"组网名称和密码都要填"}`
- 成功 → `{"ok":true}`，同时切回简单模式（`manual_mode = false`）

## GET /api/effective —— 核对"到底生效了什么"

```bash
curl http://192.168.40.140:9090/api/effective
```

```json
{
  "configured": true,
  "manual_mode": true,
  "hint": "",
  "toml": "instance_name = \"car-Salvator\"\nhostname = \"car-Salvator\"\ndhcp = true\n[network_identity]\nnetwork_name  = 'myxw94'\n..."
}
```

这是**排查配置问题最有用的一只手**：你写的 TOML 和它真正下发给核心的 TOML，差异全在这里。

## GET / POST /api/config

GET 返回全部配置项（原始值，未净化）：

```json
{
  "hostname": "Salvator-X-r8a7795",
  "instance_name": "car-Salvator",
  "network_name": "myxw94",
  "network_secret": "1234567788",
  "quick_preset": true,
  "manual_mode": true,
  "ipv4": "",
  "peers": ["tcp://ramon2009.dpdns.org:11010"],
  "proxy_networks": ["192.168.40.0/24"],
  "auto_connect": true,
  "boot_auto_start": true,
  "dhcp": true,
  "raw_toml": "...",
  "manual_routes_on": false,
  "manual_routes": [],
  "selected_iface": "wlan1",
  "selected_iface_cidr": "192.168.40.0/24"
}
```

POST 是**部分更新**：只改你传的键，没传的保持原样。

```bash
curl -X POST http://192.168.40.140:9090/api/config \
  -H "Content-Type: application/json" \
  -d '{"boot_auto_start": true, "dhcp": true}'
```

| 键 | 类型 | 说明 |
| --- | --- | --- |
| `network_name` | string | 组网名 |
| `network_secret` | string | 网络密码 |
| `ipv4` | string | 固定虚拟 IP，可空 |
| `peers` | string[] | 节点 `uri` 列表 |
| `proxy_networks` | string[] | 子网代理 CIDR 列表 |
| `auto_connect` | bool | 服务启动后自动连 |
| `boot_auto_start` | bool | 开机自启（会真实启用/禁用 `BootReceiver`） |
| `dhcp` | bool | 自动分配虚拟 IP |
| `raw_toml` | string | 手写配置；非空即手动模式 |
| `manual_mode` | bool | 与 `raw_toml` 配合决定权威来源 |
| `manual_routes_on` | bool | 用手填网段覆盖自动发现 |
| `manual_routes` | string[] | 手填网段 |
| `selected_iface` / `selected_iface_cidr` | string | 选中的物理网卡与网段 |

`raw_toml` 与 `manual_mode` 的配合规则：

| `manual_mode` | `raw_toml` | 结果 |
| --- | --- | --- |
| false | 有值 | 文件作骨架，组网名/密码用界面两项**覆盖** |
| true | 有值 | 文件为准，组网名/密码从文件**反读**回界面 |
| 任意 | 空 | 简单模式，全部由 App 生成 |

## 日志接口

```bash
curl http://192.168.40.140:9090/api/log          # {"path":"...","text":"..."}
curl http://192.168.40.140:9090/api/log/raw > et.log
curl -X POST http://192.168.40.140:9090/api/log/clear
```

日志落在 App 私有目录，不依赖 logcat —— 车机上一般拿不到 logcat。

## POST /api/openconsole

在车机上把 App 界面拉到前台：

```bash
curl -X POST http://192.168.40.140:9090/api/openconsole   # → {"ok":true}
```

## 从电脑访问车机的准备

车机端口 9090 默认只监听局域网。电脑和车机不在同一网段时，用 adb 端口转发：

```bash
adb connect 192.168.40.140:5555
adb forward tcp:19090 tcp:9090
curl http://127.0.0.1:19090/api/status
```

## 为什么必须按字节读请求体

这是踩过的坑，写在这里防止改回去：

`Content-Length` 是**字节数**，而 `BufferedReader.read()` 是**字符数**。
中文 TOML 一个字符占 3 字节，用 `BufferedReader` 读 `Content-Length` 个字符，实际会多读/少读，请求体被截断，JSON 解析失败。

表现：网页点保存提示成功，但配置没变；点日志没反应。

正确做法（当前实现）：

1. `readHttpHead()` 逐字节读到 `\r\n\r\n`，把这部分用 ISO-8859-1 解成字符串
2. 从头部解析 `Content-Length`
3. 请求体用 `ByteArray(len)` 精确读取，再按 UTF-8 解

## 错误响应

统一格式：

```json
{ "ok": false, "error": "错误说明" }
```

未匹配的路径：`{"error":"not found"}`
