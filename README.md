# LanCast · 局域网浏览器投屏

把电脑浏览器里正在播放的视频，以低延迟投到连着投影仪 / 电视的 Android 设备上。全程在局域网内点对点传输，不经过任何云端账号或中转服务器。

- **接收端**：一个 Android APK（Kotlin），在内网起 HTTPS + WebSocket 服务，负责配对、信令、WebRTC 收流、硬解渲染与音量控制。
- **发送端**：电脑上的浏览器页面（Chrome / Edge），用 `getDisplayMedia` 捕获当前标签页，经 WebRTC 直推给接收端。

两端各司其职，信令走局域网 WebSocket，媒体走 WebRTC（SRTP），音画同步由 RTCP SR 自动对齐。

> 设计取舍、协议字段与踩过的坑都写在 [`docs/design.md`](docs/design.md) 里，改动核心链路前建议先读。

---

## 目录

- [功能特性](#功能特性)
- [目录结构](#目录结构)
- [环境要求](#环境要求)
- [安装与运行](#安装与运行)
- [使用方法](#使用方法)
- [测试与验收](#测试与验收)
- [配置说明](#配置说明)
- [已知限制](#已知限制)
- [贡献方式](#贡献方式)
- [许可证](#许可证)

---

## 功能特性

**配对与安全**

- 6 位数字配对码，5 分钟自动轮换；连续输错 3 次锁定 60 秒
- 配对成功后签发长期 token（浏览器 `localStorage`），下次免输码
- 服务端跑 HTTPS + WSS，自签证书的 SAN 里写死接收端 IP —— 这是 `getDisplayMedia` 必须在安全上下文下才能工作的前提
- 单接收端互斥：已被占用时返回 `busy`，旧连接沉默 8 秒后允许同名 token 接管，避免"被自己上一秒的幽灵连接挡住"

**传输与画质**

- WebRTC 点对点，优先协商 H.264（`setCodecPreferences`），接收端走 MediaCodec 硬件解码
- 三档画质预设，分辨率/帧率固定：`1920×1080@30`、`1920×1080@60`、`1280×720@30`
- `degradationPreference = maintain-resolution`：设定 1080p 就一直是 1080p，不允许用降分辨率换流畅
- 不设 `minBitrate`：链路抖动时允许编码器降码率，而不是把帧堆在发送缓冲里再成批丢弃
- 带宽真实速率由 BWE 决定，`maxBitrate` 只作上限，避免"码率不足 → 降档 → 强制关键帧"的震荡

**控制与状态**

- 音量、静音、停止投射，均可从电脑端网页操作
- 音量单向同步（设备 → 网页）：用遥控器调好的音量不会被网页的默认值冲掉
- 接收端全屏信息层：版本号、配对码、访问地址、协商阶段、最近收到的信令、卡顿次数与最大帧间隔
- 电脑端可实时看到两端 fps / 分辨率，以及编码器的 `qualityLimitationReason`（`none` / `bandwidth` / `cpu`）与可用上行带宽

**稳定性**

- 前台服务 + `WifiLock(HIGH_PERF)` + `PARTIAL_WAKE_LOCK`，避免投屏中途 Wi-Fi 降频、进程被回收
- WebSocket 读超时 30 秒、双向心跳（3 秒 / 5 秒），临时的网络抖动不会把会话踢掉
- offer / answer / ICE 全链路有重发与排队：候选早于 SDP 到达不会丢，`offer` 发丢后接收端会主动索要
- 首帧探测器：以"真的解出画面"作为切换全屏的依据，而不是"轨道已挂载"
- 端口 8443 被占用时自动顺延 8444 / 8445，并在界面上显示真实端口

---

## 目录结构

```
LanCast/
├── app/
│   ├── build.gradle.kts              # 模块构建脚本（ABI 裁剪、签名、p12 不压缩）
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/web/               # 电脑端控制台（随 APK 一起分发，由接收端提供服务）
│       │   ├── index.html
│       │   ├── app.js                # 配对、捕获、推流、控制、编码端诊断
│       │   └── style.css
│       ├── java/com/lancast/receiver/
│       │   ├── MainActivity.kt        # 渲染器、信息浮层、每秒状态刷新
│       │   ├── ReceiverApp.kt         # 全局状态与超时/端口常量
│       │   ├── ReceiverService.kt     # 前台服务：WakeLock / WifiLock
│       │   ├── auth/Pairing.kt        # 配对码、锁定、token
│       │   ├── net/Advertiser.kt      # mDNS 广播 _lancast._tcp
│       │   ├── rtc/RtcCore.kt         # WebRTC 内核 + 渲染 Sink + 帧统计
│       │   ├── rtc/PeerSession.kt     # 单条 PeerConnection：SDP/ICE 状态机
│       │   ├── server/ReceiverServer.kt  # HTTPS 静态资源 + REST 诊断接口 + /ws
│       │   ├── server/Hub.kt          # 当前发送端连接的管理与互斥
│       │   ├── server/SenderSocket.kt # 信令协议实现（独立 IO 线程）
│       │   ├── server/Tls.kt          # 从 res/raw 载入自签 PKCS#12
│       │   └── util/                  # 诊断日志、网卡地址、系统音量
│       └── res/                       # 主题、字符串、res/raw/lancast.p12（本地生成，不入库）
├── docs/design.md                     # 完整设计方案与技术决策记录
├── tools/
│   ├── setup-toolchain.ps1            # 下载 JDK/SDK/Gradle 到 .toolchain（隔离，不污染本机）
│   ├── gen-cert.ps1                   # 生成带 IP SAN 的自签证书
│   ├── build-apk.ps1                  # 调用 Gradle 构建 APK
│   ├── make-usb.ps1                   # 打包 U 盘目录（APK + 安装说明）
│   ├── oneclick.ps1                   # 构建 + 打包一条命令
│   ├── probe-ws.py                    # WebSocket 探针（不消耗配对码）
│   └── usb-readme-template.txt        # 安装说明模板
├── build-for-usb.bat                  # Windows 双击入口
├── build.gradle.kts / settings.gradle.kts / gradle.properties
└── .gitignore
```

---

## 环境要求

**构建机（Windows）**

| 项目 | 要求 |
|---|---|
| 操作系统 | Windows 10 / 11（脚本为 PowerShell 5.1 编写） |
| JDK | 17 或以上（实测 JDK 21） |
| Android SDK | Platform 34 + Build-Tools 34（可交给 `setup-toolchain.ps1` 自动准备） |
| 构建工具 | Gradle 8.7 + AGP 8.5.2 + Kotlin 1.9.24（由 wrapper / 本地工具链提供） |
| 网络 | 首次构建需要访问 Maven 仓库；脚本已内置阿里云 / 腾讯云镜像 |

**接收端设备**

| 项目 | 要求 |
|---|---|
| Android 版本 | 8.0+（`minSdk 26`，`targetSdk 33`） |
| 架构 | `arm64-v8a` 或 `armeabi-v7a` |
| 解码能力 | 支持 H.264 硬件解码（MediaCodec） |
| 网络 | 与电脑在同一 Wi-Fi 网段，建议 5GHz；路由器需关闭 AP 隔离 |
| 系统权限 | 允许"安装未知来源应用"（侧载 APK 必需） |

**发送端浏览器**

- Chrome / Edge 桌面版（需要 `getDisplayMedia` 与 `RTCRtpSender.setParameters`）
- 不支持 Safari / Firefox 的完整能力，不建议使用

---

## 安装与运行

### 一、拿到（或自己构建）接收端 APK

**方式 A：直接使用发布包**

从 [Releases](https://github.com/FanWang1007/LanCast/releases) 下载 `LanCast-Receiver-<版本>.apk`，拷到 FAT32 格式的 U 盘，插到接收端设备安装即可。

**方式 B：从源码构建**

```powershell
git clone https://github.com/FanWang1007/LanCast.git
cd LanCast

# 1) 首次构建必须先准备工具链（约 400MB，只做一次）
powershell -ExecutionPolicy Bypass -File tools\setup-toolchain.ps1

# 2) 生成自签证书。SAN 里的 IP 必须等于接收端的局域网 IP，
#    换了 IP 就要重新生成，否则浏览器会一直报证书错误。
powershell -ExecutionPolicy Bypass -File tools\gen-cert.ps1 -Ip 192.168.31.117

# 3) 构建 APK
powershell -ExecutionPolicy Bypass -File tools\build-apk.ps1 -Ip 192.168.31.117

# 4) 打包成 U 盘目录（APK + 安装说明）
powershell -ExecutionPolicy Bypass -File tools\make-usb.ps1 -Ip 192.168.31.117
```

产物：`dist/USB-<时间戳>/LanCast-Receiver-<版本>.apk`。

> 也可以直接双击 `build-for-usb.bat`，它等于 `tools\oneclick.ps1`（构建 + 打包一条命令）。
>
> 用 Android Studio 打开时，需要自行创建 `local.properties` 并写入 `sdk.dir=<你的 Android SDK 路径>`（该文件含本机路径，已被 `.gitignore` 排除）。

### 二、安装到接收端

1. U 盘插到设备 USB 口 → 文件管理 → 打开 `LanCast-Receiver-<版本>.apk`
2. 弹窗选「软件包安装程序」→ 允许未知来源 → 安装 → 打开
3. 首次启动会全屏显示 **版本号 + 6 位配对码 + 访问地址**

### 三、电脑端连接

1. 用 Chrome / Edge 打开 `https://<接收端IP>:8443`
2. 证书警告（自签）→ 高级 → 继续前往（一次即可）
3. 输入投影仪屏幕上的 6 位配对码 → 连接

---

## 使用方法

1. 选画质档（`1080p30` / `1080p60` / `720p30`）
2. 点「开始投射」，在浏览器弹窗里选**当前标签页**，并勾选**分享标签页音频**
   - 不勾音频项会完全没有声音；只共享"窗口/全屏"也可以，但标签页音频最干净
3. 画面出现后，接收端自动隐藏信息层、切到全屏
4. 播放过程中可随时用网页上的滑块 / 静音按钮控制接收端音量
5. 点「停止投射」结束本次会话（配对关系与信令连接都会保留，可反复开始/停止）

**音量行为**：网页上的滑块跟随设备音量，只有你主动拖动时才会写设备。用遥控器调过的音量不会被重置。

**信息层怎么看**：停止投射后信息层会回到屏幕，最下面两行是排查用的——

```
阶段：首帧已到达 1920×1080
阶段：已配对，等待电脑开始共享 · 最近信号：hello(120B)（共 3 条）
```

**电脑端两行统计**（页面「画面投射」卡片底部）：

```
接收端 29 fps · 1920×1080 · RTT 6 ms
编码 30 fps · 1920×1080 · 限制 none · 目标 9000 kbps · 可用 48000 kbps
```

判读方式：`限制 none` 且两端 fps 都在设定值 = 正常；`bandwidth` = 空口带宽不够（查 5GHz / 距离 / 干扰，不要降画质参数）；`cpu` = 电脑编码器打满（降码率无效，关掉其他占用或改用 720p 档）；编码 30 而接收端只有 20 左右 = 丢包或接收端解码跟不上。

---

## 测试与验收

本工程目前**没有单元测试**，验收以"构建可复现 + 实机端到端"为准。

### 1. 构建自检

```powershell
powershell -ExecutionPolicy Bypass -File tools\build-apk.ps1 -Ip <接收端IP>
# 期望：BUILD SUCCESSFUL，产物 app\build\outputs\apk\debug\app-debug.apk（约 18MB）
```

### 2. 服务与接口自检

```bash
curl -k https://<接收端IP>:8443/healthz        # 期望：ok
curl -k https://<接收端IP>:8443/api/status     # 设备名、IP、端口、TLS、当前状态
curl -k https://<接收端IP>:8443/api/diag       # 协商阶段、ICE 状态、帧数、卡顿统计、音量
curl -k https://<接收端IP>:8443/api/log        # 接收端最近 250 行日志（不用拔 U 盘）
```

### 3. WebSocket 连通性探针

```bash
python tools/probe-ws.py                       # 直接改脚本顶部的 HOST / PORT
```

它只做 TLS 握手与 WebSocket 帧收发，**不发送 `hello`**，因此不会消耗配对码尝试次数、不会触发锁定，可以在排查信令问题时反复执行。

### 4. 端到端验收清单

| # | 步骤 | 期望结果 |
|---|---|---|
| 1 | 启动接收端 | 显示 `LANCAST · v<版本>`、配对码、`https://IP:8443` |
| 2 | 浏览器打开并输入配对码 | 网页显示「已连接」，接收端阶段变为「已配对」 |
| 3 | 开始投射，勾选标签页音频 | 约 1~3 秒内出现画面与声音 |
| 4 | 观察电脑端统计 | 分辨率恒为 `1920×1080`，`限制 none`，编码与接收端 fps 一致 |
| 5 | 连续播放 5 分钟 | 接收端「卡顿 N 次」不随时间明显增长，最大帧间隔 < 300ms |
| 6 | 用遥控器调音量 → 退出重开 App → 重新连接 | 网页滑块反映的就是遥控器调后的值，音量未被重置 |
| 7 | 点「停止投射」→ 再「开始投射」 | 无需刷新页面即可重新出画（off/on 双向重连） |

接收端界面上的「卡顿 N 次（最大 Xms）」是判断瓶颈的关键：次数持续增长且最大间隔 300~2000ms → 帧没来（编码或无线）；次数很少但画面仍顿 → 帧来了，问题在渲染或投影仪图像处理（关掉 MEMC / 运动补偿）。

---

## 配置说明

### 关键参数

| 位置 | 参数 | 默认 | 说明 |
|---|---|---|---|
| `ReceiverApp.kt` | `DEFAULT_PORT` | `8443` | 监听端口，被占用时依次顺延 8444 / 8445，界面显示真实值 |
| `ReceiverApp.kt` | `SOCKET_TIMEOUT_MS` | `30000` | socket 读超时；太小会被心跳抖动误判超时踢下线 |
| `SenderSocket.kt` | `TIMEOUT_MS` | `45000` | 心跳静默判定；电脑端心跳 3 秒、接收端主动 ping 5 秒 |
| `Pairing.kt` | `PIN_TTL_MS` / `MAX_FAILS` / `LOCK_MS` | 5 分钟 / 3 次 / 60 秒 | 配对码有效期、错误次数上限、锁定时长 |
| `app.js` | `QUALITY` | 见下 | 画质档：分辨率、帧率、码率上限 |
| `Tls.kt` | 证书口令 | `lancast` | 自签 PKCS#12 的口令，仅供本地开发使用 |

`QUALITY` 三档：

| 档位 | 分辨率 | 帧率 | `maxBitrate` |
|---|---|---|---|
| `1080p30` | 1920×1080 | 30 | 10 Mbps |
| `1080p60` | 1920×1080 | 60 | 16 Mbps |
| `720p30` | 1280×720 | 30 | 5 Mbps |

`maxBitrate` 只是上限，真实速率由带宽估计决定。**不要**通过下调分辨率或帧率来"优化性能"——曾经这样做过一次，触发编码器反复降档/升档（每次降档都强制关键帧 + 接收端重配解码器），结果又糊又卡。性能问题请先看 `qualityLimitationReason`。

### 脚本参数

| 脚本 | 参数 | 说明 |
|---|---|---|
| `tools/gen-cert.ps1` | `-Ip` | 写入证书 SAN 的接收端 IP |
| `tools/build-apk.ps1` | `-Ip` / `-SkipCert` | 目标 IP；复用已有证书时加 `-SkipCert` |
| `tools/make-usb.ps1` | `-Ip` / `-Port` | 生成安装说明里要印的地址 |
| `tools/oneclick.ps1` | `-Ip` / `-Port` / `-SkipBuild` | 构建 + 打包；`-SkipBuild` 只重新打包 |

### 换 IP 之后

证书 SAN 与安装说明里都写死了 IP。换了 IP 必须：

```powershell
powershell -ExecutionPolicy Bypass -File tools\gen-cert.ps1 -Ip <新IP>
powershell -ExecutionPolicy Bypass -File tools\build-apk.ps1 -Ip <新IP> -SkipCert
```

然后重新安装 APK，否则浏览器会一直报证书错误。

---

## 已知限制

- **仅限局域网**：没有 STUN / TURN，跨网段或 NAT 后不可用；路由器开启 AP 隔离时也会连不通
- **单发送端**：同一时刻只接受一台电脑投屏
- **DRM 内容**：受版权保护的内容捕获结果是黑屏，属于浏览器规范行为，无法绕过
- **捕获范围**：`getDisplayMedia` 只能共享标签页 / 窗口 / 全屏，无法直接抓桌面播放器的独立窗口（除非作为窗口共享）
- **接收端兼容性**：低端芯片（如 MT9269）需要关闭 MEMC / 运动补偿，否则画面会有果冻感；部分机型开启「自动梯形校正」会在投屏时黑屏 1~2 秒
- **证书是自签的**：浏览器首次访问会出现警告；如需彻底消除，请自备受信任证书并替换 `app/src/main/res/raw/lancast.p12`

---

## 贡献方式

欢迎 issue 与 PR。

1. Fork 本仓库，从 `main` 切出特性分支：`feat/xxx`、`fix/xxx`
2. 提交前确认 `tools\build-apk.ps1` 能通过；涉及协议字段的改动请同步更新 `docs/design.md`
3. Commit message 用中文或英文均可，但请说明**为什么**改（尤其是编码参数、超时、心跳这类"看起来可以随手调"的值，背后都有踩坑记录）
4. PR 描述里附上：改动点、验证方式（构建/接口/实机哪几项）、以及两端统计截图（如涉及画质或性能）
5. 不要提交 `dist/`、`app/build/`、`.toolchain/`、`local.properties` 与任何 `*.p12` —— 这些已在 `.gitignore` 中排除

报 bug 时请尽量带上：接收端 `/api/diag` 的 JSON、`/api/log` 的尾部日志、电脑端两行统计、投影仪型号与 Android 版本。

---

## 许可证

本项目使用 [MIT License](LICENSE)。

```
MIT License

Copyright (c) 2026 FanWang1007

Permission is hereby granted, free of charge, ...
```

第三方依赖各自遵循其原始许可证：NanoHTTPD（BSD-3-Clause）、WebRTC Android SDK（BSD-3-Clause）。分发的 APK 内含这两者的二进制，再分发时请保留其许可证声明。
