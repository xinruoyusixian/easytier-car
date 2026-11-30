# EasyTier 特别版（com.easytier.special）

为 Android 车机（Adayo / Salvator-X-r8a7795，瑞萨 R-Car H3，arm64-v8a，Android 9）做的 EasyTier 组网客户端。
核心是一层 Kotlin 壳 + 静态链接好的 `libeasytier_android_jni.so`，**不依赖 root、不依赖 WebView、不依赖 AndroidX**。

App 有两种用起来的方式：

| 入口 | 适合谁 | 干什么 |
| --- | --- | --- |
| App 界面 | 车上的人 | 看状态、开/关、选网卡、快速开始 |
| 网页控制台 `http://<车机IP>:9090` | 电脑/手机浏览器 | 改配置、看日志、看节点列表 |

两种入口读写的是**同一份配置**，随便从哪边改都生效。

## 界面预览

横屏（车机 / 平板）主界面，左侧运行状态 + 快速开始，右侧网卡选择 + 操作区：

![EasyTier 特别版主界面](docs/images/app-main.png)

## 文档目录

| 文件 | 内容 |
| --- | --- |
| [docs/01-功能说明.md](docs/01-功能说明.md) | App 界面每一块是干什么的、两种配置模式怎么选、保活机制 |
| [docs/02-配置规范.md](docs/02-配置规范.md) | TOML 怎么写、会自动修正哪些坑、默认公共节点、实例名规则 |
| [docs/03-网页控制台API.md](docs/03-网页控制台API.md) | HTTP 接口清单、请求/响应示例、curl 用法 |
| [docs/04-构建与部署.md](docs/04-构建与部署.md) | 编译、签名、怎么装到车上（含 adb 掉线问题） |
| [docs/05-故障排查.md](docs/05-故障排查.md) | 连不上、按钮没反应、访问不到车、被系统杀后台 |

## 装到车机

先按 [docs/04-构建与部署.md](docs/04-构建与部署.md) 编译出 APK；文档里有 adb over TCP 的连接、推送校验和覆盖安装的完整命令（含隧道断开导致 adb 失联的处理办法）。

## 快速开始（三步）

1. 装 APK（见 `docs/04-构建与部署.md`）
2. 打开 App → 「快速开始」填**组网名称** + **网络密码** → 点连接
3. 状态栏出现 `10.x.x.x/24` 就通了

> 组网名/密码是**你自己的**，App 内置的只有公共中继节点地址，不含任何人的个人信息。

## 工程结构

```
easytier-car/
├── app/src/main/
│   ├── java/com/easytier/car/
│   │   ├── MainActivity.kt      # 界面（横屏左栏状态/快速开始，右栏网卡/操作）
│   │   ├── ConfigStore.kt       # 配置中心：SharedPreferences + TOML 生成与净化
│   │   ├── EtService.kt         # 前台服务 + 纯 Java ServerSocket 的 HTTP 控制台
│   │   ├── EtVpnService.kt      # VpnService，持有 TUN fd 交给 JNI
│   │   ├── BootReceiver.kt      # 开机自启 + KeepAliveReceiver 兜底拉起
│   │   └── CrashLog.kt          # 落盘日志（网页「查看日志」读的就是它）
│   ├── java/com/easytier/jni/EasyTierJNI.kt
│   ├── jniLibs/arm64-v8a/       # libeasytier_android_jni.so、libeasytier_ffi.so（预编译）
│   ├── assets/web/index.html    # 网页控制台（单文件，无外部依赖）
│   └── AndroidManifest.xml
├── build.gradle.kts             # AGP 8.3.2 + Kotlin 2.1.21，compileSdk 34 / minSdk 24
├── docs/                        # 本目录
└── README.md
```

## 关键设计取舍

- **配置只有一个权威来源**：`ConfigStore.toToml()`。App、网页、JNI 全部走它，避免两边各写一份 TOML 打架。
- **界面选项 vs 手写 TOML 互斥**：手写了 TOML 就是「文件为准」，界面那两项只做展示；清空编辑器即回到简单模式。详见 `docs/01`。
- **一律不信配置文件里的 `instance_id` 和 `instance_name`**：`instance_id` 跨端照搬会和源设备撞车导致 `setTunFd` 失败；`instance_name` 用设备信息派生，组网里才认得出是哪台车。
- **`/32` 自动改 `/24`**：单机掩码等于只代理自己，子网压根宣告不出去——这是"能连上但访问不到车里网段"的根因。
- **HTTP 按字节读请求体**：用 `BufferedReader` 按字符读时，中文 TOML 的字节数与 `Content-Length` 对不上，请求体会被截断，表现是"保存了但没生效"。

## 版本

当前 `versionName = 1.0.0`，`versionCode = 1`，包名 `com.easytier.special`。
