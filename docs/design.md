# LAN Cast —— 局域网浏览器视频投射系统设计方案

> 目标：把电脑浏览器里正在播放的视频，低延迟、可控制地投到连接投影仪的接收端设备上。
> 适用环境：会议室 / 教室 / 家庭影院的局域网，无公网依赖、无云端账号。

---

## 1. 设计起点：一个必须尽早做的判断

"浏览器里正在播放的视频"存在两类完全不同的来源，它们的传输方式互斥：

| 类型 | 特征 | 可直连程度 |
|---|---|---|
| **可寻址媒体** | 网页播放器加载 `mp4` / `m3u8` / `mpd`，地址可提取 | 高，接收端可自行拉流 |
| **不可寻址媒体** | 加密流(EME/DRM)、需要登录态的私有流、本地 `blob:`、`MediaSource` 动态拼接 | 低或无，只能重新编码画面 |

因此本方案采用 **双通道**：优先尝试"直投"（不重编码，画质无损），失败则自动降级到"镜像"（捕获画面重编码，内容无关、通用性最强）。这是 Google Cast（Cast tab / Mirror）与 AirPlay（直投 / 镜像）共同的选择，原因相同。

**默认策略**：直投优先、镜像兜底、用户可手动强制切换。不要只做镜像——镜像必然有重编码损失和 100ms 级延迟，投 PPT、代码演示、老片源时观感差距明显。

---

## 2. 整体架构

### 2.1 拓扑原则：接收端当 Host，电脑端零安装

传统思路是"电脑端装客户端 + 局域网发现服务 + 接收端 App"，三段都要维护。本方案改为：

**接收端设备运行一个单二进制服务，同时承担 5 个角色**——静态资源宿主、TLS 终端、信令服务器、WebRTC 端点、播放器。电脑端只需在 Chrome/Edge 打开一个网址即可，不装任何软件（进阶功能才需要浏览器扩展）。

```
┌──────────────────────┐        ┌──────────────────────────┐        ┌──────────┐
│  电脑端 Sender        │  WSS   │  接收端 Receiver Host     │  HDMI  │  投影仪   │
│                      │◄──────►│                          │───────►│          │
│ 控制台页 (SPA)        │  SRTP  │  HTTPS/WSS 信令           │        │ 1080p60  │
│ ├ 捕获与编码          │◄──────►│  ├ 配对鉴权 / 会话管理     │        │ 4K30     │
│ ├ PeerConnection     │        │  ├ WebRTC 收流 + 解码      │        └──────────┘
│ └ 播放指令            │        │  ├ 播放器 + 状态遮罩       │
│ [可选] Chrome 扩展    │        │  └ 本地反代(直投用)        │
└──────────────────────┘        └──────────────────────────┘
         ▲                                    ▲
         └──────── 同一局域网 (交换机 / Wi-Fi 5-6 5GHz) ────────┘
                      mDNS 发现 _lancast._tcp
```

这样做的三个收益：
1. 电脑端只是浏览器，兼容性与升级成本最低；
2. 接收端本身就是服务端，天然获得"设备即服务入口"，不需要额外发现服务；
3. 局域网内 P2P 直连，媒体流不经过任何中转，延迟与带宽最优。

### 2.2 组件清单

| 组件 | 运行位置 | 职责 |
|---|---|---|
| `receiver-host` | 接收端设备 | TLS/静态资源、WSS 信令、配对与令牌、会话状态机、mDNS 广播、日志 |
| `receiver-player` | 接收端浏览器/WebView | `<video>` 渲染、全屏、待机/断线/PIN 遮罩层、音量、遥控器输入 |
| `sender-console` | 电脑端浏览器 | 设备发现与配对、捕获源选择、PeerConnection、画质档位、播放指令、统计面板 |
| `capture-engine` | 电脑端浏览器 | `getDisplayMedia` 封装、约束协商、无帧检测、降级决策 |
| `codec-policy` | 电脑端浏览器 | 编解码偏好、SDP 处理、码率/GOP 参数 |
| `transport` | 双端 | WebRTC（主）/ WebSocket+MSE（备）/ WebTransport（实验） |
| `control-protocol` | 双端 | JSON 指令与状态回传、心跳、幂等 |
| `telemetry` | 双端 | `getStats` 采集、健康度评分、自动降档 |
| `local-proxy` | 接收端 | 直投模式下转发视频源，注入 Referer/Cookie、补 CORS |
| `ext-capture` | 电脑端（可选） | `chrome.tabCapture`、提取真实媒体 URL、绕过后台限流 |

---

## 3. 双端职责边界（重要：能力差异必须被显式设计）

| 能力 | 直投模式（A） | 镜像模式（B） |
|---|---|---|
| 谁提供画面 | 接收端自己拉流解码 | 电脑端捕获并编码 |
| **播放控制** | **完整**：播放/暂停/进度/倍速/音轨/字幕 | **无**（只能在电脑端原生播放器上操作） |
| 接收端能做什么 | 真正的"远程播放器" | 只能做"呈现控制"：音量、缩放、冻结、黑屏、全屏 |
| 画质 | 原始码流，最高 4K/HDR | 二次编码，1080p60 是甜点 |
| 端到端延迟 | 指令 RTT 5–20ms | 80–150ms |
| 内容无关性 | 弱（依赖源可达） | 强（任何网页/本地文件均可） |

**这个区分是本方案最容易被做错的地方。** 很多"投屏软件"在镜像模式下摆出播放进度条，实际控制不了源，用户体验极差。正确做法：镜像模式下 UI 把播放控制区替换为"呈现控制区"，并明确提示"请在电脑上控制播放"。

---

## 4. 视频捕获与传输流程

### 4.1 通道 A：直投（Direct Cast）

```
① 电脑端解析页面媒体源
   └ 扩展 hook HTMLMediaElement.src / currentSrc
     或 PerformanceObserver 监听 resource timing 中的 media 请求
② 判定可达性
   ├ mp4/webm 直链、无鉴权、允许跨域 ────────► 直接把 URL 交给接收端 <video>
   ├ HLS/DASH + 防盗链(Referer/Cookie) ────► 交给接收端经 /proxy 反代拉流
   └ EME 加密 / MediaSource 动态拼接 ───────► 不可直投，转通道 B
③ 接收端加载并起播，回传真实 duration / 起始时间
④ 电脑端暂停本地播放器，避免双声
⑤ 进入持续同步：sender 每 500ms 上报 t，receiver 纠正漂移
```

漂移纠正策略（关键细节，别用硬 seek 抖画面）：
- 偏差 < 300ms：不动
- 300ms – 2s：微调 `playbackRate` 到 0.97 / 1.03 平滑追赶
- > 2s：硬 seek，并插入 200ms 遮罩防露馅
- 收到 `ended` / `waiting` / `error`：同步状态码，UI 上把"投放中"切成"缓冲中/已结束"

### 4.2 通道 B：镜像（Mirror / WebRTC）

```
① 用户点击"开始投射"（必须有用户手势，getDisplayMedia 硬性要求）
② 选择捕获源（默认 preferCurrentTab 直接选当前标签页）
③ 分离视频轨与音频轨，设置 contentHint
④ 建 PeerConnection（无 STUN/TURN，局域网 host candidate）
⑤ H264 优先协商 → setParameters 锁定码率 → 发送
⑥ 接收端 jitterBufferTarget 压到最低 → autoplay
```

捕获参数（Chrome/Edge 已验证可用）：

```js
const stream = await navigator.mediaDevices.getDisplayMedia({
  video: {
    width:  { ideal: 1920 },
    height: { ideal: 1080 },
    frameRate: { ideal: 60, max: 60 },
    displaySurface: 'browser',
  },
  audio: {
    echoCancellation: false, noiseSuppression: false,
    autoGainControl: false, channelCount: 2, sampleRate: 48000,
  },
  preferCurrentTab: true,      // 默认选中当前标签页
  selfBrowserSurface: 'exclude', // 防止投自己形成无限镜
  surfaceSwitching: 'exclude',
  systemAudio: 'include',      // Windows 可选：把系统音频一并捕获
});
stream.getVideoTracks()[0].contentHint = 'detail'; // 文字/PPT 优先清晰度
```

**关于音频捕获，必须提前告知用户的三件事**：
1. Chrome 选"标签页"时，需在弹窗中勾选"**分享标签页音频**"，否则完全无声；
2. macOS 不支持系统音频捕获，只能捕标签页音频，或装虚拟声卡（BlackHole）；
3. 若接收端与电脑在同一房间，**声音只应从接收端出**，电脑端本地必须静音，否则回声。

编码与码率（局域网场景下反直觉但正确的做法：**锁死码率，关闭自适应降档**）：

```js
const order = ['video/H264', 'video/VP9', 'video/AV1', 'video/VP8'];
const caps = RTCRtpSender.getCapabilities('video').codecs;
transceiver.setCodecPreferences(
  [...caps].sort((a, b) => order.indexOf(a.mimeType) - order.indexOf(b.mimeType))
);

const p = sender.getParameters();
p.encodings[0].maxBitrate = 12_000_000;
p.encodings[0].minBitrate =  8_000_000;   // 与 max 接近 → 画质稳定不抖动
p.degradationPreference = 'maintain-resolution'; // 投屏要清晰，不要流畅
await sender.setParameters(p);
```

选 H264 的理由：接收端（盒子/树莓派/电视）H264 硬解覆盖率接近 100%，发热与功耗最低；AV1 仅新硬件，VP9 软解在盒子上会掉帧。

### 4.3 备用传输：WebSocket + MSE

当 WebRTC 握手失败（下面第 3 条会讲最常见的原因）时自动降级：

```
MediaRecorder(video/mp4;codecs=avc1 优先 → webm;vp9 兜底)
  → 每 200ms 切片 → WSS 二进制帧 → 接收端 MediaSource 追加 buffer
```

代价：延迟升到 300–800ms，且 TCP 会累积缓冲。必须实现**丢弃保延迟**：

```js
if (ws.bufferedAmount > 1_000_000 && !isKeyFrame(chunk)) return; // 宁丢帧不积压
```

---

## 5. 播放控制协议

单一 `control-protocol`，JSON over WSS，双通道复用同一套消息（无效指令返回 `unsupported`，UI 据此隐藏控件）。

```jsonc
// sender → receiver
{ "c": "hello",    "role": "sender", "pin": "482913", "token": null }
{ "c": "offer",    "sdp": "..." }
{ "c": "control",  "action": "seek",  "t": 123.4, "id": 17 }
{ "c": "control",  "action": "rate",  "v": 1.25 }
{ "c": "present",  "action": "fit" }    // 镜像模式专用：contain/cover/zoom

// receiver → sender
{ "c": "pair_ok",  "token": "eyJ...", "caps": ["seek","rate","subtitle"] }
{ "c": "state",    "playing": true, "t": 123.5, "dur": 600, "paused": false }
{ "c": "stats",    "rtt": 8, "fps": 60, "kbps": 11800, "jbMs": 24, "loss": 0.001 }
{ "c": "accepted" | "rejected" | "busy", "from": "DESKTOP-7F2A" }
```

设计要点：
- **指令带 `id`，接收端回 `ack(id)`，2s 无 ack 重发一次**——会议室 Wi-Fi 丢包时用户不会觉得"点了没反应"。
- **状态以接收端为准**（source of truth），sender 只做镜像显示，避免两端状态漂移。
- **接收端遥控器可反向控制**：方向键/OK/返回映射为 `control` 回传给 sender（sender 侧需处于"被控"状态）。镜像模式下遥控器只能控制呈现层。
- **抢占**：接收端同时只接受 1 个 active sender；第二个请求进入 `busy`，需当前 sender 释放或现场遥控器确认。
- **心跳 5s / 超时 10s**：sender 崩溃未释放时，接收端自动回待机页，避免"幽灵占用"。

---

## 6. 画质与延迟优化

### 6.1 延迟预算（镜像模式，1080p60，有线千兆）

| 环节 | 典型耗时 | 可优化手段 |
|---|---|---|
| 浏览器捕获/合成 | 16–33ms | 关闭多余合成层、避免窗口缩放 |
| 硬编 H264 | 8–16ms | 无 B 帧、`low_latency` 模式、关键帧间隔 2s |
| 网络（有线） | 5–15ms | 有线优先；Wi-Fi 必用 5GHz |
| 接收端 jitter buffer | 20–40ms | `jitterBufferTarget = 30` |
| 硬解 | 8–16ms | 首选 H264 硬解 |
| 显示 vsync | 16–33ms | 全屏独占、关闭叠加层 |
| **投影仪内部处理** | **30–60ms** | 无法优化，只能选"游戏/低延迟模式" |

结论：软件侧可做到 **~80ms**，加上投影仪自身 30–60ms，用户感知 **120–150ms**。这就是这套架构的真实下限，任何宣称"零延迟"的方案都在骗人。若目标场景是"鼠标跟随演示"，必须提示用户把投影仪切到低延迟模式，并改用直投通道。

### 6.2 画质档位

| 档位 | 分辨率 | 帧率 | 码率 | 编码 | 适用 |
|---|---|---|---|---|---|
| 影院 | 1920×1080 | 60 | 12–20 Mbps | H264 High | 视频、动画 |
| 标准 | 1920×1080 | 30 | 6–10 Mbps | H264 Main | 通用默认 |
| 省流 | 1280×720 | 30 | 2.5–4 Mbps | H264 Main | Wi-Fi 弱信号 |
| 4K | 3840×2160 | 30 | 25–40 Mbps | H264 L5.1 | 需接收端硬解支持 |

补充优化：
- **静止画面降帧**：PPT/代码场景检测画面变化，静止 2s 后降到 10fps，可省 40–60% 带宽且肉眼无感。
- **发送端缩放优先用 GPU**：让浏览器合成器缩放到目标分辨率，避免接收端软解后再缩放两次损失。
- **`maintain-resolution`**：投屏场景宁可掉帧也不要糊字，这与视频会议相反，务必显式设置。
- **关键帧策略**：场景切换（slide change）后主动 `requestKeyFrame()`，否则新画面要等一个 GOP 才清晰。
- **HDR 必须 tonemap 或关闭**：直接投 HDR 内容到 SDR 投影仪会出现整体发灰，建议捕获前关闭系统 HDR。

---

## 7. 音画同步

同步的根本前提是：**音频轨与视频轨承载在同一个 `RTCPeerConnection` 内**。WebRTC 会通过 RTCP SR 把两条流对齐到同一时钟域，接收端 `<video>` 元素播放时天然同步，不需要任何手工补偿。

如果为省事把音频走 WebSocket、视频走 WebRTC（能想到的"偷懒方案"），就必须自己用 RTCP SR 的 NTP 时间戳做对齐计算，工程量和出错率都上一个量级。**不要这么做。**

具体参数：

| 项 | 设置 | 原因 |
|---|---|---|
| Opus | 48kHz, `ptime=20`, `stereo=1`, `useinbandfec=1` | 抗丢包，会议室 Wi-Fi 必备 |
| jitter buffer | `jitterBufferTarget = 30ms` | 低于 20ms 会因轻微抖动频繁卡顿 |
| 音视频缓冲 | **只用整体值，不要分别设** | 分开设会破坏 lipsync |
| 播放速率 | 固定 1.0，不做 speed up | 追赶会破坏音画对齐 |

可接受偏差：< 80ms 无感，80–150ms 可察觉，> 200ms 明显（演讲视频会"嘴不对音"）。

特殊场景处理：
- **蓝牙音箱/接收端外接音频**：额外 100–200ms 延迟会打破同步，方案是把视频也延迟同等时长（`jitterBufferTarget` 同步上调），并在 UI 提供"音频延迟校准"滑块。
- **电脑与接收端同时出声**：默认 sender `muted`，声音只从接收端出。
- **自动播放拦截**：接收端 `<video autoplay muted playsinline>` 先起播，再通过一次用户手势（现场按遥控器 OK 或扫码确认）解禁音频。

---

## 8. 权限与安全

局域网不是可信网络。会议室、公司内网里"任何同网段设备都能投屏"是真实事故来源（误投、恶意投、看别人屏幕）。

### 8.1 三层防护

**第一层：安全上下文（这不是安全设计，是功能前提）**
`navigator.mediaDevices.getDisplayMedia` 是 `[SecureContext]` 接口。在 `http://192.168.1.20:8080` 下它直接是 `undefined`，整个镜像通道不可用。

必须做：
- 接收端启动时生成自签证书（或部署时用 `mkcert` 一次性签发），以 HTTPS 提供服务；
- 电脑端首次访问会遇证书警告，引导"高级 → 继续前往"，或提供根证书安装脚本；
- 备用手段（仅限内网可控环境）：Chrome 企业策略 `OverrideSecurityRestrictionsOnInsecureOrigin`。

这一步漏掉，整套系统在真实环境里第一天就跑不起来，是本类项目最常见的翻车点。

**第二层：配对**
- 接收端待机页显示 6 位 PIN + 二维码（二维码内含 PIN 与设备 ID，扫码免手输）；
- PIN 5 分钟有效，3 次错误锁 60 秒，防暴力穷举；
- 配对成功签发 token（HMAC/JWT），绑定 UA + 网段，12h 有效，接收端可一键吊销全部。

**第三层：会话准入**
- 只接受 RFC1918 私有网段来源，直接拒绝其他地址；
- 校验 `Origin`，拒绝 `null`；
- 单 sender 独占，抢占需确认；
- WSS 消息限流 30 条/秒，单帧上限 64KB（SDP 放宽到 256KB）；
- 接收端提供物理"停止投射"（遥控器长按返回），无需 sender 配合。

### 8.2 明确不做的事

- **不绕过 DRM**。EME 加密内容捕获会得到黑屏，这是规范行为，我们不提供任何规避手段。UI 上直接提示"该内容受版权保护，不支持投射"。
- **不暴露公网**，不做端口映射，不内置内网穿透。
- **默认不录制**。若 V2 增加录制，必须每次显式勾选并留审计日志。
- 传输本身由 DTLS-SRTP 加密（WebRTC 原生），直投通道由 HTTPS 保护，局域网内不做额外加密层。

---

## 9. 设备兼容性

### 9.1 接收端选型（决定项目成败，优先选"能跑现代 Chrome"的设备）

| 设备 | 可行性 | 1080p60 | 4K30 | 备注 |
|---|---|---|---|---|
| 迷你 PC（N100/J4125）+ Chrome kiosk | ★★★★★ | ✔ | ✔ | **首选**，最稳，可跑 4K |
| 树莓派 5 + Chromium | ★★★★ | ✔（硬解） | 勉强 | 需开启 hw accel，功耗低 |
| 安卓 TV 盒子 + WebView App | ★★★★ | ✔ | 多为 ✔ | WebView 版本差异需测 |
| 智能电视 Tizen/webOS | ★★★ | ✔ | ✔ | 需原生 App，不能用网页 |
| 智能投影仪内置浏览器 | ★★ | 视型号 | ✘ | 内核老旧，常缺 MSE/WebRTC |
| 智能投影仪 + 侧载接收端 APK | ★★★★ | ✔ | 不必要 | 见附录 A（哈趣 Q1 Pro Max 实测） |
| 老投影仪（仅 HDMI） | — | — | — | 必须外接上述任一设备，无软件方案 |

关键提醒：**投影仪本身几乎都不是"接收端"**。99% 的投影仪只有 HDMI 输入，没有可编程运行环境。真正的接收端是接在它背后的那个盒子/迷你主机。需求里"接收端连接投影仪"这个提法是对的，落地时不要试图直接投到投影仪。

### 9.2 发送端浏览器

| 浏览器 | 镜像 | 直投 | 备注 |
|---|---|---|---|
| Chrome / Edge ≥ 110 | ✔ 完整 | ✔ | 一级支持 |
| Chrome + 扩展 | ✔ 最佳 | ✔ 最强 | 可捕 tab 音频、提取媒体地址 |
| Safari ≥ 17 | 部分 | 部分 | 无标签页音频，编码弱 |
| Firefox | 可用 | 部分 | H264 编码支持差，建议 VP8 |

### 9.3 网络

- 接收端**强烈建议有线**（千兆），发送端可无线；
- Wi-Fi 必须 5GHz/6GHz，2.4GHz 上 1080p60 会出现规律性卡顿；
- 关闭路由器的"客户端隔离/AP 隔离"，否则 P2P 建不起来；
- 企业网若有组播/广播抑制，mDNS 发现会失效 —— 必须有"手动输入 IP"兜底入口。

---

## 10. 常见失败场景与处理

这张表是整个方案最值钱的部分。每一条都是真实会遇到、且不处理就会被判定为"产品不可用"的问题。

| # | 现象 | 根因 | 系统自动处理 | 给用户的提示 |
|---|---|---|---|---|
| 1 | 捕获成功但画面全黑 | EME/DRM 保护；或受保护叠加层（部分播放器用 GPU 直通） | 检测 `getStats` 帧率为 0 持续 2s → 判定无帧 | "该内容受版权保护，无法投射。请改用其他方式" |
| 2 | 完全没有声音 | 标签页音频未勾选；macOS 不支持系统音频 | 检测 `audio track` 存在但能量恒为 0 | "请重新投射并在弹窗勾选『分享标签页音频』" |
| 3 | WebRTC 一直 `connecting` | **mDNS 候选混淆**：Chrome 把本地 IP 变成 `xxxx.local`，接收端无 mDNS resolver | 信令侧把 candidate 里的 `.local` 重写为实际源 IP；失败则 ICE 超时 8s 后降级 WS+MSE | "正在切换到兼容模式…" |
| 4 | 延迟越来越大 | 走了 TCP 降级通道且未丢帧；或 `jitterBufferTarget` 未设 | `bufferedAmount` 阈值丢帧；接收端强制低缓冲 | 状态栏显示实时延迟 |
| 5 | 画面糊、字看不清 | 编码器按"流畅优先"降了分辨率 | 强制 `maintain-resolution` + 提高 `minBitrate` | 提供"清晰度优先"档位 |
| 6 | 切到别的标签页后画面卡住 | 后台标签页节流（rAF/timer 降频） | 检测帧率骤降 → 提示；扩展模式可彻底规避 | "请保持投射标签页在前台，或安装扩展" |
| 7 | 接收端黑屏但 sender 显示正常 | 接收端解码器不支持该 profile（如 VP9 Profile 2 / 10bit） | 协商阶段用 `setCodecPreferences` 强制 H264 | 无需提示，静默处理 |
| 8 | 局域网内连不上 | 访问了 `http://`（非安全上下文）；或 AP 隔离；或防火墙 | 启动自检：协议/端口/网段/证书 | 逐项列出"未通过项"及修复方法 |
| 9 | 投屏中声音有回音 | 电脑与接收端同时出声 | 默认 sender 静音；检测双路音频播放则自动静音本地 | 无需提示 |
| 10 | 接收端被上一个会话占住 | sender 崩溃未发 release | 心跳 10s 超时自动释放，回待机页 | "上一会话已异常结束" |
| 11 | 4K 投到 1080p 投影后发虚 | 双重缩放（源→4K→1080p） | 按接收端上报的原生分辨率反向约束捕获尺寸 | "已按投影仪分辨率优化" |
| 12 | Wi-Fi 漫游后断流 | ICE 失效 | `restartIce()` + 重新协商，3 次失败回待机 | "网络已切换，正在重连" |
| 13 | 证书警告阻止访问 | 自签证书不受信 | 提供根证书安装脚本；或提示继续前往 | 附一次性引导页 |
| 14 | 视频发灰、对比度怪 | HDR 内容无 tonemap | 捕获前提示关闭 HDR；可选 SDR tonemap | "检测到 HDR 内容，建议关闭系统 HDR" |
| 15 | 点击"投射"无反应 | 非用户手势调用 `getDisplayMedia` | 严格绑定 click 事件，禁用自动触发 | — |

---

## 11. 可落地实现范围

### MVP（约 2–3 周，单人可以完成）

- 接收端 Node.js 单服务：HTTPS（自签）+ 静态页 + WSS 信令 + WebRTC 收流
- 电脑端 `sender-console` 单页：发现/输入 IP、PIN 配对、`getDisplayMedia` 捕获、H264 优先
- 镜像通道 1080p30/60，音量/静音/全屏/停止
- 心跳与超时释放、基本 `getStats` 面板
- 验收：会议室连续投 30 分钟不崩、延迟 ≤ 150ms、音画偏差 < 80ms

### V1（+2–3 周）

- 直投通道（mp4 / HLS + 本地反代）、播放指令 + 状态回传、漂移纠正
- 接收端遥控器反向控制、断线重连与 ICE restart
- mDNS 自动发现 + 手动 IP 兜底
- 画质档位、自动降档、失败场景 1/2/3 的自动处理
- 审计日志

### V2（按需）

- Chrome 扩展（`tabCapture` 解决后台节流与音频捕获，`debugger` 提升媒体地址提取成功率）
- WebTransport（QUIC）超低延迟通道
- 多发送者排队与主持人接管
- 字幕外挂、画面裁切/缩放、静态画面降帧
- 4K / AV1（依赖接收端硬件）

### 明确排除

DRM 内容传输、公网穿透、跨网段发现、把画面投到"没有可编程环境的投影仪"。

---

## 12. 关键模块与接口骨架

```
receiver/
├─ server.js            启动 HTTPS + WSS + 静态资源；生成/加载证书
├─ mdns.js              广播 _lancast._tcp，携带 devName / pinRequired
├─ session.js           会话状态机：idle → pairing → active → draining
├─ signaling.js         offer/answer/ice 转发 + candidate IP 重写
├─ auth.js              PIN 校验、token 签发与吊销、网段白名单
├─ proxy.js             直投模式反代：注入 Referer/Cookie、补 CORS、Range 透传
├─ player/              index.html + player.js（<video>、遮罩层、全屏、遥控键位）
└─ logs/                滚动日志（谁、何时、分辨率、时长）

sender/
├─ index.html           控制台
├─ discover.js          mDNS(不支持则手输 IP)
├─ pair.js              PIN/二维码 → token 持久化
├─ capture.js           getDisplayMedia 封装、约束、无帧检测、降级
├─ rtc.js               PeerConnection、codec 偏好、码率、ICE restart
├─ control.js           指令队列、id/ack、重试、状态镜像
└─ stats.js             1s 采样 → 健康度评分 → 自动降档

shared/
└─ protocol.md          消息定义（唯一真源，双端生成类型）
```

核心状态机（会话）：

```
idle ──pair(ok)──► paired ──offer/answer──► negotiating
  ▲                                        │ connected
  │                                        ▼
  └──timeout/release── draining ◄────── active ──(sender 抢占)──► busy
```

---

## 13. 参数速查表

| 项 | 推荐值 |
|---|---|
| 默认码率 / 分辨率 | 8 Mbps / 1080p30 |
| 影院档 | 16 Mbps / 1080p60 |
| 关键帧间隔 | 2s（切场景额外请求 IDR） |
| `jitterBufferTarget` | 30ms |
| Opus ptime | 20ms，`useinbandfec=1` |
| 心跳 / 超时 | 5s / 10s |
| PIN 有效期 | 5min，3 次错误锁 60s |
| token 有效期 | 12h |
| 消息限流 | 30 msg/s，单帧 64KB |
| 端口 | HTTPS/WSS 8443，mDNS 5353 |

---

## 14. 一句话总结

**接收端当服务端、电脑端零安装、直投优先镜像兜底、音视频同一条 PeerConnection、HTTPS 是硬门槛、投影仪不是接收端。** 这六句话决定了这套系统能不能真正在会议室里跑起来。

---

# 附录 A：哈趣 Q1 Pro Max（192.168.31.117）现场适配

## A.1 实测结论（2026-12-07 实测）

| 检测项 | 结果 | 含义 |
|---|---|---|
| ICMP ping | 通，延迟 2ms | 设备在线，链路质量好（2ms 说明大概率 5GHz 同 AP 或弱电直连） |
| 端口 80 / 443 / 8080 / 8443 | 全关 | 无内建 Web 服务，不能当普通"网页接收端" |
| 端口 5555（ADB） | 关 | 网络调试默认未开启，需手动打开 |
| 端口 8008/8009（Cast）、4321、7001 | 关 | 无 Google Cast 端点 |
| SSDP / DLNA（1900） | 无响应 | 无可发现的 DLNA 渲染器 |

**结论：这是一台封闭的 Android 智能投影系统，出厂状态下不能直接作为本方案的接收端宿主。**

这句结论很重要，它把需求从"设计一个协议"变成了"先解决接收端在哪"。

## A.2 硬件画像与由此推导的硬约束

| 项目 | 参数 | 对方案的影响 |
|---|---|---|
| 主控 | 联发科 MT9269（4×A55 + Mali-G31 级 TV SoC） | H.264/HEVC 4K 硬解；**VP9 支持不稳、AV1 不支持** → 必须锁 H264 |
| 系统 | Android 9.0（当贝超级 AI OS） | WebView 版本偏旧，`jitterBufferTarget`(Chrome 105+) 可能缺失，需降级到 `playoutDelayHint` |
| 物理分辨率 | **真 1080P**（支持 4K 解码，非 4K 显示） | 捕获端按 1920×1080 出帧，发 4K 只会双重缩放变糊 |
| 网络 | **无网口**，仅 Wi-Fi 6 + 蓝牙 5.3 | 全链路只能走无线，码率必须收敛，QoS 要配 |
| 音频 | 内置 6W 哈曼音响 | 声音直接从投影仪出，无需外接，音画同步压力小 |
| 接口 | HDMI 2.1、USB 3.0、3.5mm | HDMI 2.1 让"外接盒子"路线可用且不损失画质 |
| 功耗 | 90W | 常开可接受（约 0.09 度/小时） |
| 特性 | 有"游戏模式"（低输入延迟） | 投屏时应开启，可省 25–40ms |

## A.3 三条落地路线（按推荐顺序）

### 路线 1：侧载接收端 APK —— 推荐，最干净，无外接硬件

把 `receiver` 打包成 Android APK 装进投影仪：内嵌 NanoHTTPD/Ktor（HTTPS + WSS）+ 全屏播放器（WebView 或原生 libwebrtc）。投影仪即接收端，电脑端用浏览器打开 `https://192.168.31.117:8443`。

- **优点**：零外接、单设备、成本最低、符合原方案架构
- **前提**：系统允许安装未知来源 APK（当贝系通常支持 U 盘安装，需在设置里放开"允许安装"）
- **风险**：Android 9 的 WebView 老，1080p60 软解可能掉帧 → 用原生 `MediaCodec` + `SurfaceView` 硬解，别用 WebView 播放

### 路线 2：开启 ADB 网络调试 —— 与路线 1 配套，解决"装不上/自动化"

```
设置 → 关于本机 → 连续点击版本号 5 次（开启开发者选项）
设置 → 开发者选项 → 打开「网络调试 / ADB 调试」
```
（不同固件菜单名称略有差异；若找不到该项则退回路线 1 的 U 盘安装。）

```bash
adb connect 192.168.31.117:5555
adb install -r lancast-receiver.apk
adb shell am start -n com.lancast.receiver/.MainActivity
adb shell settings put global policy_control immersive.full=*   # 全屏沉浸
adb shell dumpsys media.codec | findstr avc                      # 确认硬解器存在
```
ADB 通了的额外价值：可远程重启接收端、抓 `logcat` 排障、批量部署多台。

### 路线 3：外接盒子走 HDMI 2.1 —— 兜底，最稳

若 APK 装不上或 WebView 太旧：接一个安卓 TV 棒 / 迷你主机（N100）/ 树莓派 5，投影仪退化为纯显示器。

- **优点**：接收端算力不受限，1080p60 稳、可上 4K、Chrome 版本新、`getDisplayMedia` 之外的一切能力都有
- **缺点**：多一个设备、多一根 HDMI、多一个遥控器
- **注意**：投影仪 HDMI 2.1 支持 4K60 输入，但面板是 1080P，输入 4K 会被机身缩放，**仍建议发送端出 1080p**

### 明确不推荐的路线

- **用投影仪自带"无线同屏"（Miracast/AirPlay）**：投的是整个桌面而非浏览器里的视频，无法做我们设计的播放控制、音画同步与降级策略；Windows 端 Miracast 还依赖 Wi-Fi Direct，成功率低。只能作为应急。
- **直接投到投影仪的 DLNA 渲染器**：实测 1900 无响应，且 DLNA 无低延迟能力。

## A.4 针对这台机器的参数收敛

原方案参数需要按"无网口 + 1080P 物理 + MT9269"收紧：

| 项 | 原推荐 | **本机收敛值** | 理由 |
|---|---|---|---|
| 捕获分辨率 | 1080p / 4K | **1920×1080 固定** | 面板物理 1080P，4K 只会二次缩放 |
| 帧率 | 60 | **30 默认，60 手动开** | Wi-Fi 承载 60fps 余量小 |
| 码率 | 8–16 Mbps | **6–8 Mbps(30fps) / 12 Mbps(60fps)** | 无网口，只能靠 5GHz 空口 |
| 编码 | H264 优先 | **强制 H264，禁 VP9/AV1** | MT9269 硬解只认 H264/HEVC |
| 关键帧间隔 | 2s | **1s** | 无线丢包多，缩短恢复等待 |
| jitter buffer | 30ms | **40–60ms** | 无线抖动大，30ms 会频繁卡顿 |
| 直投 4K/HEVC 源 | 支持 | **转码或降级** | 4K HEVC 硬解可行，但输出仍是 1080P |

## A.5 投影仪独有的三个坑（软件无法修复，必须现场处理）

1. **MEMC / 运动补偿必须关闭**
   投影仪的插帧与降噪会对我们推送的 60fps 画面做二次处理，产生"果冻效应"和额外 20–40ms 延迟，且与源帧率不同步时抖动明显。投屏前进图像设置关掉"运动补偿/流畅模式"。这与"开游戏模式"是同一件事的两面——游戏模式通常正是关掉 MEMC。

2. **自动梯形校正 / 自动对焦会在投屏中触发黑屏**
   机身移动或光线变化时触发，画面中断 1–2s。固定摆放后关闭"自动校正/自动对焦"，改手动。

3. **Android 待机会让 Wi-Fi 降频、CPU 降频**
   接收端 APK 必须：`FLAG_KEEP_SCREEN_ON` + `WifiManager.WifiLock(WIFI_MODE_FULL_HIGH_PERF)` + 前台服务。漏掉这条，投屏 10 分钟后必卡。

## A.6 这台机器的部署清单

```
1. 路由器给 192.168.31.117 做 DHCP 静态绑定（MAC 固定）
   —— mDNS 在当贝 OS 上不可靠，直接填 IP 更省事

2. 电脑与投影仪确认在同一网段、同一 5GHz SSID
   （192.168.31.x 说明已同网段；若路由器开了 AP 隔离必须关闭）

3. 签发 IP 证书（解决 getDisplayMedia 的安全上下文硬门槛）
   mkcert -install
   mkcert 192.168.31.117
   → 得到 192.168.31.117.pem / -key.pem，内置进 APK 的 assets
   → 电脑端装一次 mkcert 根证书，之后访问不再有警告

4. 投影仪安装 lancast-receiver.apk（U 盘 或 adb install）

5. 启动 App → 全屏显示 6 位 PIN + 二维码

6. 电脑浏览器打开 https://192.168.31.117:8443 → 输 PIN → 开始投射

7. 投屏前：开游戏模式、关 MEMC、关自动校正
```

## A.7 本机新增的失败场景

| 现象 | 根因 | 处理 |
|---|---|---|
| APK 装不上，提示"已阻止安装" | 当贝 OS 限制未知来源 | 设置中放开"允许安装未知来源"；或改走路线 3 |
| 装了但播放黑屏 | Android 9 WebView 无 MSE 或编码不支持 | 切原生 MediaCodec 播放器，不要用 WebView 播 |
| 前 10 分钟正常，之后越来越卡 | 系统省电让 Wi-Fi/CPU 降频 | 补 WakeLock + WifiLock + 前台服务 |
| 画面有轻微"拖影/果冻" | MEMC 插帧 | 关运动补偿，开游戏模式 |
| 投屏中突然黑屏 1–2 秒 | 自动梯形校正/对焦被触发 | 固定机位后关闭自动校正 |
| 1080p60 周期性掉帧 | 5GHz 空口被占（邻居 AP / 微波炉 / 大文件下载） | 降 30fps，或路由器给投影仪开 WQoS 优先 |
| 电脑能打开页面但连不上 WS | 路由器 AP 隔离 / 防火墙拦截 8443 | 关 AP 隔离；Windows 放行出站 |
| 声音从投影仪出但比画面慢 | 投影仪音频处理链延迟 | 用 A/V 延迟校准把视频缓冲 +80ms 对齐 |

## A.8 一句话交付判断

这台机器**不能开箱即投**，但**装上我们的接收端 APK 后就是合格接收端**——它的短板是"封闭系统 + 无网口 + 1080P"，长板是"MT9269 硬解 + 1080P 物理点对点 + 游戏模式低延迟 + 内置音响"。把分辨率锁 1080P、编码锁 H264、码率压到 8Mbps、关掉 MEMC，就能得到一套延迟约 130ms、画质点对点的局域网投屏，不需要再买任何硬件。

