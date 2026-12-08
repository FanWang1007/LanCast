package com.lancast.receiver

import android.os.Build

/**
 * 全局共享状态。APK 是单 Activity 应用，用一个 object 承载跨层状态，
 * 比传 Intent / LiveData 更直接，也避免引入 AndroidX 依赖。
 */
object ReceiverApp {

    const val DEFAULT_PORT = 8443
    const val TAG = "LanCast"

    /**
     * socket 读超时，单位毫秒。
     *
     * 这个值必须显式给大一点。NanoHTTPD.start(timeout) 会对每个 accept 出来的 socket
     * 调 setSoTimeout(timeout)，而 WebSocket 的读循环（NanoWSD.readWebsocket）一旦遇到
     * SocketTimeoutException 就当成 IOException 处理，直接 doClose 把连接关掉。
     * 用库自带的 SOCKET_READ_TIMEOUT(5000) 时，5 秒没收到数据就断线，
     * 而电脑端心跳恰好也是 5 秒一次、压在边界上，于是连接周期性地被踢，
     * 投影仪屏幕就在"已配对"和"等待连接"之间来回跳。
     */
    const val SOCKET_TIMEOUT_MS = 30_000

    /** 实际监听端口。8443 被占用时会顺延到 8444/8445，界面必须显示真实端口 */
    @Volatile var port: Int = DEFAULT_PORT

    /** 最近一次启动/运行错误，直接显示在待机页上（投影仪上没有 adb，报错只能靠屏幕看） */
    @Volatile var lastError: String? = null

    /** 设备名，显示在电脑端设备列表与接收端待机页 */
    var deviceName: String = "LanCast-" + (Build.MODEL ?: "Receiver").replace(" ", "")

    /** 局域网 IPv4，服务启动后填充 */
    @Volatile var localIp: String = "0.0.0.0"

    /** 是否成功启用了 TLS。false 时说明证书有问题，getDisplayMedia 会不可用 */
    @Volatile var tls: Boolean = false

    /** 当前会话状态 */
    @Volatile var state: SessionState = SessionState.IDLE
        set(value) {
            field = value
            onStatusChanged?.invoke()
        }

    /**
     * 协商阶段。之前"配对成功但画面不切换"之所以查不出来，就是因为这条链路上
     * 每一步失败都只写日志，屏幕上和配对前长得一模一样。现在把阶段直接显示出来：
     * 收到 offer / answer 已发送 / ICE 连通 / 首帧已到达 —— 停在哪一步一目了然。
     */
    @Volatile var stage: String = "等待连接"
        set(value) {
            if (field == value) return
            field = value
            onStatusChanged?.invoke()
        }

    /** WebRTC 观测值，同时供屏幕与 /api/diag 读取 */
    @Volatile var pcState: String = "-"
    @Volatile var iceState: String = "-"
    @Volatile var frames: Long = 0L
    @Volatile var videoSize: String = "-"
    @Volatile var pendingIce: Int = 0

    /**
     * 收到的信令消息计数与最后一条的类型/长度。
     * 排查"配对成功但画面不切"时，这一项能一眼分清是
     * "电脑端压根没发 offer" 还是 "发了但接收端没处理"。
     */
    @Volatile var msgCount: Int = 0
    @Volatile var lastMsg: String = "-"

    /**
     * 电脑端自报的异常。
     * getDisplayMedia / RTCPeerConnection 这类失败只发生在浏览器里，接收端无从感知，
     * 以前只能靠人跑到电脑前看一眼红字。现在电脑端把 err() 原文回传到这里，
     * 投影仪屏幕会直接显示，省掉一轮"你屏幕上写的什么"。
     */
    @Volatile var clientError: String? = null
        set(value) {
            field = value
            onStatusChanged?.invoke()
        }

    /**
     * 卡顿统计：帧间隔超过 200ms 的次数、最近一次间隔、历史最大间隔。
     * 这三个数能把"帧没来（编码/网络）"和"帧来了但渲染慢"分开，
     * 比只看 fps 均值有用——均值会把周期性掉帧抹平。
     */
    @Volatile var stalls: Int = 0
    @Volatile var lastGapMs: Long = 0L
    @Volatile var maxGapMs: Long = 0L

    /** 当前投射方名字（电脑端 UA 简化名） */
    @Volatile var activeSender: String? = null
        set(value) {
            field = value
            onStatusChanged?.invoke()
        }

    /** UI 状态刷新回调 */
    var onStatusChanged: (() -> Unit)? = null

    /** 最近一次接收统计，用于待机页/调试浮层 */
    @Volatile var lastStats: String = ""
}

enum class SessionState { IDLE, PAIRED, STREAMING, ERROR }
