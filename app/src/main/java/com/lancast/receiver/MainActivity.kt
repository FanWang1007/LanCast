package com.lancast.receiver

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.lancast.receiver.auth.Pairing
import com.lancast.receiver.net.Advertiser
import com.lancast.receiver.rtc.RenderSink
import com.lancast.receiver.rtc.RtcCore
import com.lancast.receiver.server.ReceiverServer
import com.lancast.receiver.server.Tls
import com.lancast.receiver.util.Diag
import com.lancast.receiver.util.Net
import fi.iki.elonen.NanoHTTPD
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

class MainActivity : Activity() {

    private var renderer: SurfaceViewRenderer? = null
    private lateinit var pinText: TextView
    private lateinit var infoText: TextView
    private lateinit var statusText: TextView
    private lateinit var overlay: LinearLayout

    private val hud = Handler(Looper.getMainLooper())
    private var backAt = 0L
    private var streamingSince = 0L
    private var server: ReceiverServer? = null
    private var advertiser: Advertiser? = null

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            hud.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUi()

        // 必须先初始化 WebRTC，否则渲染器建不出来（init 内部幂等）
        RtcCore.init(applicationContext)
        if (!RtcCore.ready) {
            // 这条以前只写进 logcat，投影仪上看不到，结果就是"配对成功但永远没画面"而毫无线索
            ReceiverApp.lastError = "WebRTC 内核初始化失败，无法接收画面（详见 lancast.log）"
            ReceiverApp.stage = "WebRTC 未初始化"
        }

        overlay = buildOverlay()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val full = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        if (RtcCore.ready) {
            val r = SurfaceViewRenderer(this).apply {
                init(RtcCore.eglBase.eglBaseContext, null)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                /*
                 * 硬件缩放器必须保持开启（这是 WebRTC 的默认值）。
                 *
                 * 上一版把它关掉，理由是"面板和码流都是 1080p，GL 再缩放是白烧 GPU"。
                 * 这个推理只在"码流恰好等于面板尺寸"时成立，而关掉之后行为会变成：
                 *   updateSurfaceSize() 里 enableFixedSize=false → 每次 layout 都调
                 *   getHolder().setSizeFromLayout()，Surface 缓冲区固定按视图尺寸分配。
                 * 于是码流一旦不是 1080p（上一版正好把编码端压到了更低分辨率），
                 * 放大这一步就从"硬件合成器（overlay 平面）"挪到了"GL 逐帧全屏 blit"，
                 * 由 GPU 和 YUV→RGB 抢同一份算力，帧率反而掉。开启时缓冲区尺寸
                 * 与码流一致，缩放交给合成器，稳定尺寸时还会提前 return，不碰 Surface。
                 */
                setEnableHardwareScaler(true)
                visibility = View.INVISIBLE
            }
            renderer = r
            // rebind 而不是直接赋值：Activity 重建时若已有轨道在推，需要把新渲染器接上去
            RenderSink.rebind(r)
            root.addView(r, full)
        }
        root.addView(overlay, full)
        setContentView(root)

        RenderSink.onVideoActive = { active ->
            runOnUiThread {
                renderer?.visibility = if (active) View.VISIBLE else View.INVISIBLE
                overlay.visibility = if (active) View.GONE else View.VISIBLE
            }
        }

        ReceiverApp.onStatusChanged = { runOnUiThread { refresh() } }

        startServiceCompat()
        Thread { bootServer() }.start()
        hud.post(ticker)
    }

    private fun bootServer() {
        Diag.init(applicationContext)

        // 已经起过就不再重复绑定，否则第二次绑定必然 EADDRINUSE
        if (server?.wasStarted() == true) return

        ReceiverApp.localIp = runCatching { Net.localIpv4() }.getOrDefault("0.0.0.0")
        val ssl = Tls.serverSocketFactory(applicationContext)
        if (ssl == null) {
            ReceiverApp.lastError = "证书加载失败，已降级为 HTTP（网页捕获不可用）"
        }

        var last: Throwable? = null
        // 8443 万一被别的应用占着，不要直接报死，顺延到 8444/8445 并显示真实端口
        for (p in listOf(ReceiverApp.DEFAULT_PORT, 8444, 8445)) {
            try {
                val s = ReceiverServer(applicationContext, p, ssl)
                s.start(ReceiverApp.SOCKET_TIMEOUT_MS, false)
                server = s
                ReceiverApp.port = p
                last = null
                Diag.log("服务已启动 ${ReceiverApp.localIp}:$p tls=${ReceiverApp.tls}")
                break
            } catch (t: Throwable) {
                last = t
                Diag.err("端口 $p 启动失败", t)
                if (p != 8445) Thread.sleep(400)
            }
        }

        if (server == null && ssl != null) {
            // 诊断性降级：TLS 全线失败时再用纯 HTTP 试一次。
            // 如果能起来，就说明端口没问题、问题在 TLS 层（证书或协议），
            // 屏幕上会显示真实异常，日志里也有堆栈，不用连 adb 也能定位。
            for (p in listOf(ReceiverApp.DEFAULT_PORT, 8444)) {
                try {
                    val s = ReceiverServer(applicationContext, p, null)
                    s.start(ReceiverApp.SOCKET_TIMEOUT_MS, false)
                    server = s
                    ReceiverApp.port = p
                    ReceiverApp.lastError = "TLS 失败，已降级 HTTP：" + Diag.describe(last)
                    Diag.log("TLS 失败，HTTP 降级成功于 $p")
                    break
                } catch (t: Throwable) {
                    Diag.err("HTTP 降级也失败于端口 $p", t)
                }
            }
        }

        if (server == null) {
            // 把真实异常显示到屏幕上，而不是统一写成"端口被占用"
            ReceiverApp.lastError = "启动失败：" + Diag.describe(last)
            ReceiverApp.state = SessionState.ERROR
            Diag.err("服务启动彻底失败", last)
        }

        Pairing.rotate()
        runCatching { advertiser = Advertiser(applicationContext, ReceiverApp.port).also { it.start() } }
        runOnUiThread { refresh() }
    }

    private fun startServiceCompat() {
        runCatching {
            val i = Intent(this, ReceiverService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(i)
            } else {
                startService(i)
            }
        }.onFailure { Log.w(ReceiverApp.TAG, "前台服务启动失败: ${it.message}") }
    }

    // ---------- UI ----------

    private fun buildOverlay(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(7, 12, 20))
            setPadding(64, 64, 64, 64)
        }

        // 版本号必须显示出来。投影仪上没有应用信息页可查，装的是新包还是旧包，
        // 全靠这一行字判断——之前就因为看不出版本，白白对着旧包排查了一轮。
        val ver = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?"

        val brand = TextView(this).apply {
            text = "LANCAST · v$ver"
            textSize = 15f
            setTextColor(Color.rgb(125, 160, 200))
            letterSpacing = 0.45f
            gravity = Gravity.CENTER
        }

        pinText = TextView(this).apply {
            textSize = 76f
            setTextColor(Color.WHITE)
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.28f
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 8)
        }

        infoText = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.rgb(178, 194, 214))
            gravity = Gravity.CENTER
            setLineSpacing(10f, 1f)
        }

        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(108, 128, 152))
            gravity = Gravity.CENTER
            setPadding(0, 28, 0, 0)
        }

        root.addView(brand, wrap())
        root.addView(pinText, wrap())
        root.addView(infoText, wrap())
        root.addView(statusText, wrap())
        return root
    }

    private fun wrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun refresh() {
        /*
         * 播放中浮层是 GONE 的，此时每秒把这些文字重新赋一遍没有任何可见收益，
         * 只会让 View 树每秒走一次 requestLayout/invalidate。解码 1080p 时这点
         * 开销本身不大，但在 HWC 平面紧张的机型上会让合成路径来回切换 —— 表现
         * 就是一秒一次的轻微顿挫。看不见就别画；停止后下一次 tick 会补上。
         */
        if (RenderSink.isPlaying && overlay.visibility == View.GONE) return

        val scheme = if (ReceiverApp.tls) "https" else "http"
        setIfChanged(pinText, Pairing.currentPin())
        setIfChanged(
            infoText,
            "$scheme://${ReceiverApp.localIp}:${ReceiverApp.port}\n配对码 ${Pairing.remainingSec()} 秒后刷新"
        )
        statusText.maxLines = 5

        // "连上了但没画面"必须和"没人连"区分开，否则用户只能看到同一个配对页
        val streaming = ReceiverApp.state == SessionState.STREAMING
        val playing = RenderSink.isPlaying
        if (streaming && !playing) {
            if (streamingSince == 0L) streamingSince = SystemClock.elapsedRealtime()
        } else {
            streamingSince = 0L
        }
        val noFrameMs = if (streamingSince == 0L) 0L else SystemClock.elapsedRealtime() - streamingSince

        val head = when {
            ReceiverApp.state == SessionState.ERROR ->
                ReceiverApp.lastError ?: "启动失败，详情见 lancast.log"
            streaming && playing -> "正在投射 · ${ReceiverApp.activeSender ?: ""}"
            streaming && noFrameMs > 6000 ->
                "已连接，但 6 秒没有画面：解码失败或码流未到（详见 lancast.log）"
            streaming -> "已连接，等待首帧…"
            ReceiverApp.state == SessionState.PAIRED -> "已配对，等待电脑开始共享"
            !RtcCore.ready -> ReceiverApp.lastError ?: "WebRTC 未初始化，无法接收画面"
            !ReceiverApp.tls -> "警告：TLS 未启用，网页捕获将不可用（请检查证书）"
            else -> "等待连接 · 电脑浏览器打开上面的地址"
        }

        val detail = buildString {
            append("阶段：").append(ReceiverApp.stage)
            if (ReceiverApp.pcState != "-") append(" · PC ").append(ReceiverApp.pcState)
            if (ReceiverApp.iceState != "-") append(" · ICE ").append(ReceiverApp.iceState)
            if (playing) {
                append(" · ").append(ReceiverApp.videoSize)
                // 卡顿次数与最大帧间隔：判断是丢帧还是渲染慢的直接依据
                append(" · 卡顿 ").append(ReceiverApp.stalls).append(" 次")
                if (ReceiverApp.maxGapMs > 200L) append("（最大 ").append(ReceiverApp.maxGapMs).append("ms）")
            }
            // 还没出画面时，把"最近收到了什么"摆在屏幕上。
            // 这一步能把"电脑端没发 offer"和"发了但没处理"彻底分开。
            if (!playing) {
                append("\n最近信号：").append(ReceiverApp.lastMsg)
                append("（共 ").append(ReceiverApp.msgCount).append(" 条）")
            }
            // 浏览器端自己报的错（比如 RTCPeerConnection 构造失败）原样搬到这块屏幕上，
            // 这样"卡在哪一步"不用两台屏幕来回对着猜。
            ReceiverApp.clientError?.let { append("\n电脑端：").append(it) }
        }
        setIfChanged(statusText, head + "\n" + detail)
    }

    /**
     * 只在文字真的变了才赋值。
     *
     * refresh() 每秒跑一次，其中 statusText 带上卡顿计数、剩余秒数等。
     * 直接 text = ... 会让 TextView 每秒都走一遍 measure/layout，
     * 在解码 1080p 的时候这属于跟自己抢 GPU。内容没变就别动它。
     */
    private fun setIfChanged(tv: TextView, value: String) {
        if (tv.text?.toString() != value) tv.text = value
    }

    private fun hideSystemUi() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val now = System.currentTimeMillis()
            if (now - backAt < 2500) {
                finish()
            } else {
                backAt = now
                statusText.text = "再按一次返回键退出接收端"
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        hud.removeCallbacksAndMessages(null)
        RenderSink.onVideoActive = null
        RenderSink.detach()
        RenderSink.renderer = null
        runCatching { advertiser?.stop() }
        runCatching { server?.stop() }
        runCatching { renderer?.release() }
        renderer = null
        super.onDestroy()
    }
}
