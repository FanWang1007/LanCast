package com.lancast.receiver.server

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.lancast.receiver.ReceiverApp
import com.lancast.receiver.SessionState
import com.lancast.receiver.auth.Pairing
import com.lancast.receiver.rtc.PeerSession
import com.lancast.receiver.util.Diag
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * 单条发送端连接。所有信令都走这条 WebSocket：
 * hello → pair_ok → offer/answer/ice → 持续 control / ping / stats。
 */
class SenderSocket(
    private val ctx: Context,
    handshake: NanoHTTPD.IHTTPSession
) : NanoWSD.WebSocket(handshake) {

    @Volatile var clientName: String = "未知设备"
    @Volatile var paired: Boolean = false
    @Volatile private var released: Boolean = false
    @Volatile private var lastSeen: Long = System.currentTimeMillis()

    private var session: PeerSession? = null

    /** offer 之前到达的 ICE 候选先留在这里，别像以前那样直接丢 */
    private val earlyIce = ArrayList<JSONObject>()

    /** 主动索要 offer 的剩余次数。见 offerPuller 的注释。 */
    private var pullLeft = 0

    /**
     * 所有定时任务与出站写都放到独立线程。
     *
     * 以前这里是 Looper.getMainLooper()：心跳、看门狗、fps 上报都跑在 UI 线程上，
     * 而 NanoWSD 的 sendFrame 是同步写 socket——对方接收窗口一满，write 就会阻塞。
     * 投影仪解码出来的每一帧都要靠 UI 线程派发，主线程被 socket 写卡住，
     * 画面就表现为"每隔几秒顿一下"。挪到独立线程后，解码和渲染不再被信令拖住。
     */
    private val ioThread = HandlerThread("lancast-io").apply { start() }
    private val handler = Handler(ioThread.looper)

    private val watchdog = object : Runnable {
        override fun run() {
            if (System.currentTimeMillis() - lastSeen > TIMEOUT_MS) {
                Log.w(ReceiverApp.TAG, "心跳超时，释放会话")
                release()
                return
            }
            handler.postDelayed(this, 3000)
        }
    }

    /**
     * 主动索要 offer。
     *
     * 原来的流程完全靠电脑端"配对完成后一定会自己发 offer"这一个假设。一旦这条
     * 假设不成立（浏览器侧提前退出、offer 落在一条未配对/正在重连的连接上、
     * 用户点了共享但页面里某一步抛了异常），接收端就只能干等，屏幕上永远停在
     * "已配对，等待电脑开始共享"，既没有超时也没有任何线索。
     *
     * 现在改成拉取式：配对后如果 6 秒内还没拿到 offer，就主动问一次，
     * 电脑端收到 need_offer 会重发；确实没开始共享就回 no_stream，
     * 接收端据此显示"电脑端尚未开始共享"，歧义到此为止。
     */
    private val offerPuller = object : Runnable {
        override fun run() {
            if (released) return
            if (paired && session == null && pullLeft > 0) {
                pullLeft--
                sendJson(JSONObject().put("c", "need_offer").put("left", pullLeft))
            }
            handler.postDelayed(this, 6000)
        }
    }

    /**
     * 服务端主动保活。
     * 这里不是锦上添花：以前只有电脑端在"开始投射之后"才发 ping，
     * 而超时又只有 10 秒，于是"配对完 → 在浏览器里挑窗口"这段时间足以把连接掐掉，
     * offer 恰好发在一条已经断开的连接上，表现就是配对成功但画面永远不切。
     */
    private val keepAlive = object : Runnable {
        override fun run() {
            sendJson(JSONObject().put("c", "ping").put("t", System.currentTimeMillis()))
            handler.postDelayed(this, 5000)
        }
    }

    override fun onOpen() {
        lastSeen = System.currentTimeMillis()
        ReceiverApp.msgCount = 0
        ReceiverApp.lastMsg = "-"
        handler.postDelayed(watchdog, 3000)
        handler.postDelayed(keepAlive, 5000)
    }

    override fun onMessage(payload: NanoWSD.WebSocketFrame) {
        lastSeen = System.currentTimeMillis()
        val text = payload.textPayload ?: return
        val m = runCatching { JSONObject(text) }.getOrNull() ?: run {
            ReceiverApp.lastMsg = "解析失败(${text.length}B)"
            ReceiverApp.msgCount++
            return
        }
        val c = m.optString("c")
        ReceiverApp.msgCount++
        ReceiverApp.lastMsg = "$c(${text.length}B)"
        when (c) {
            "hello" -> onHello(m)
            "offer" -> onOffer(m)
            "ice" -> onIce(m)
            "control" -> onControl(m)
            "ping" -> sendJson(JSONObject().put("c", "pong").put("t", m.optLong("t")))
            "pong" -> lastSeen = System.currentTimeMillis()
            "no_stream" -> ReceiverApp.stage = "已配对 · 电脑端点了开始投射，但没有共享流"
            // 浏览器端的异常原文。投影仪屏幕直接显示，人不用再跑到电脑前看红字。
            "client_error" -> {
                val msg = m.optString("msg").take(220)
                if (msg.isNotBlank()) {
                    ReceiverApp.clientError = msg
                    ReceiverApp.stage = "电脑端报错：$msg"
                    Diag.log("电脑端报错: $msg")
                }
            }
            // 停止投射只结束媒体会话，不再连信令一起拆掉。
            // 以前发 bye 会让服务端关连接，电脑端只能重连重配，offer 经常发在重连的空档里被丢掉。
            "stop_cast" -> stopCast()
            "bye" -> release()
        }
    }

    override fun onPong(payload: NanoWSD.WebSocketFrame) {
        lastSeen = System.currentTimeMillis()
    }

    override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
        // 屏幕上"已配对 / 等待连接"来回跳，本质就是这条连接在反复断。
        // 以前断了只回收状态、不留原因，现在把关闭码和方向记下来，下次一眼能看出是谁关的。
        Diag.log("WebSocket 关闭 code=$code remote=$initiatedByRemote reason=${reason ?: "-"}")
        release("对端关闭 ${code ?: ""}".trim() + (reason?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: ""))
    }

    override fun onException(e: IOException) {
        Diag.log("WebSocket 异常: ${e.message}")
        release("异常：${e.message}")
    }

    // ---------- 协议处理 ----------

    private fun onHello(m: JSONObject) {
        val token = m.optString("token")
        val pin = m.optString("pin")

        val tokenOk = Pairing.verifyToken(token)
        val pinOk = if (tokenOk) false else Pairing.verifyPin(pin)

        if (!tokenOk && !pinOk) {
            val locked = Pairing.lockedSeconds()
            sendJson(
                JSONObject().put("c", "pair_err").put(
                    "msg",
                    if (locked > 0) "尝试次数过多，请等待 $locked 秒" else "配对码错误或已过期"
                )
            )
            return
        }

        val cur = Hub.current()
        if (cur != null && cur !== this && cur.paired) {
            // 以前的策略是"只要别人占着就回 busy"。问题是网络抖动之后，旧连接的
            // TCP 往往还没被回收（服务端仍认为它 paired），于是同一台电脑重连上来
            // 会被自己上一秒的幽灵连接挡住，浏览器停在"被占用"，offer 永远发不进来。
            // 现在：持有 token 的一方在旧连接明显沉默之后可以直接接管。
            if (tokenOk && cur.idleMs() > 8000) {
                runCatching { cur.evict() }
            } else {
                sendJson(JSONObject().put("c", "busy").put("msg", "接收端正在被 ${cur.clientName} 使用"))
                return
            }
        }

        m.optJSONObject("device")?.optString("name")
            ?.takeIf { it.isNotBlank() }
            ?.let { clientName = it }

        paired = true
        val issued = if (tokenOk) token else Pairing.issueToken()
        Hub.attach(this)
        ReceiverApp.stage = "已配对，等待电脑开始共享"
        sendJson(
            JSONObject()
                .put("c", "pair_ok")
                .put("token", issued)
                .put("name", ReceiverApp.deviceName)
                // 把设备当前音量告诉网页，让滑块"跟随设备"而不是"决定设备"。
                // 以前网页在配对上就回推一次默认值 70，于是每次连上都把用户
                // 用遥控器调好的音量冲掉——这就是"每次打开软件音量被重置"。
                .put("volume", com.lancast.receiver.util.Volume.percent(ctx))
                .put("caps", JSONArray().put("volume").put("mute").put("stop"))
        )
        // 配对完成后开始索要 offer（见 offerPuller）
        pullLeft = 4
        handler.removeCallbacks(offerPuller)
        handler.postDelayed(offerPuller, 6000)
    }

    private fun onOffer(m: JSONObject) {
        if (!paired) {
            // 以前这里是静默 return。如果电脑端把 offer 发在了一条还没配对的连接上，
            // 双方就各自等着对方，屏幕上什么都不会变。现在明确回一条，让它重新配对后再发。
            Log.w(ReceiverApp.TAG, "未配对就收到 offer，要求重新配对")
            sendJson(JSONObject().put("c", "unpaired").put("msg", "这条连接还没配对"))
            return
        }
        val sdp = m.optString("sdp")
        if (sdp.isBlank()) return
        ReceiverApp.stage = "收到 offer（${sdp.length} 字节），正在应答"
        // offer 真的到了，说明电脑端已经走出上一次的报错，清掉旧的错误提示
        ReceiverApp.clientError = null
        val ps = session
        if (ps != null && ps.isDuplicateOffer(sdp)) {
            // 电脑端没等到 answer 又补发了一次。重复应用同一份 offer 会抛
            // InvalidStateError，把它误判成"协商失败"反而更难查，这里直接重发 answer。
            Log.i(ReceiverApp.TAG, "收到重复 offer，重发上次的 answer")
            ps.resendAnswer()
            return
        }
        val target = ps ?: PeerSession(this).also { session = it }
        flushEarlyIce(target)
        target.handleRemoteOffer(sdp)
    }

    private fun onIce(m: JSONObject) {
        val cand = m.optJSONObject("cand") ?: return
        val ps = session
        if (ps == null) {
            // 候选抢在 offer 前面到（顺序不保证），先存着，别丢。
            synchronized(earlyIce) {
                if (earlyIce.size < 128) earlyIce.add(cand)
                ReceiverApp.pendingIce = earlyIce.size
            }
            return
        }
        ps.handleRemoteIce(cand)
    }

    private fun flushEarlyIce(ps: PeerSession) {
        val list: List<JSONObject>
        synchronized(earlyIce) {
            list = ArrayList(earlyIce)
            earlyIce.clear()
            ReceiverApp.pendingIce = 0
        }
        if (list.isNotEmpty()) {
            Log.i(ReceiverApp.TAG, "补投 ${list.size} 个早于 offer 的 ICE 候选")
            list.forEach { ps.handleRemoteIce(it) }
        }
    }

    private fun onControl(m: JSONObject) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        when (m.optString("action")) {
            "volume" -> {
                // 只有用户真的拖动滑块才走到这里。配对、重连、刷新页面都不再写音量。
                com.lancast.receiver.util.Volume.setPercent(ctx, m.optInt("v", 50))
            }
            "mute" -> am?.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (m.optBoolean("on", true)) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                0
            )
            "stop" -> {
                stopCast()
                return
            }
        }
        sendJson(
            JSONObject()
                .put("c", "control_ack")
                .put("id", m.optInt("id", -1))
                // 回读真实音量：音量可能被系统取整，网页按设备值显示才不会有偏差
                .put("volume", com.lancast.receiver.util.Volume.percent(ctx))
        )
    }

    /** 只结束这一路投屏，保留配对关系与 WebSocket */
    private fun stopCast() {
        runCatching { session?.close() }
        session = null
        pullLeft = 0
        synchronized(earlyIce) { earlyIce.clear() }
        ReceiverApp.stage = "已停止，等待重新共享"
        ReceiverApp.state = SessionState.PAIRED
        sendJson(JSONObject().put("c", "stop_ok"))
    }

    // ---------- 对外 ----------

    fun sendSignal(obj: JSONObject) = sendJson(obj)

    fun sendStats(fps: Int, w: Int, h: Int) {
        // 这一条由解码线程（VideoSink.onFrame）调用。绝不能在这里同步写 socket：
        // 一旦阻塞，阻塞的就是视频解码线程，画面直接停。投递到 IO 线程即可，
        // 统计丢一两帧无所谓，图像不能卡。
        if (released) return
        handler.post {
            sendJson(JSONObject().put("c", "stats").put("fps", fps).put("w", w).put("h", h))
        }
    }

    private fun sendJson(obj: JSONObject) {
        runCatching { if (isOpen) send(obj.toString()) }
            .onFailure { Log.w(ReceiverApp.TAG, "send failed: ${it.message}") }
    }

    /** 距离上次收到任何消息过了多久。用来判断这条连接是不是"幽灵连接"。 */
    fun idleMs(): Long = System.currentTimeMillis() - lastSeen

    /** 让新连接接管：关掉这条已经不再发消息的旧连接 */
    fun evict() {
        Log.i(ReceiverApp.TAG, "旧连接被接管（已 ${idleMs()}ms 无消息）")
        release()
    }

    private fun release(note: String? = null) {
        if (released) return
        released = true
        paired = false
        handler.removeCallbacksAndMessages(null)
        runCatching { session?.close() }
        session = null
        synchronized(earlyIce) { earlyIce.clear() }
        Hub.detach(this)
        // 只有当前确实没人占用时才回到"等待连接"。
        // 否则旧连接释放的瞬间会把新连接刚写好的阶段文案覆盖掉。
        if (Hub.current() == null) {
            ReceiverApp.stage = if (note.isNullOrBlank()) "等待连接"
            else "等待连接（上次断开：$note）"
        }
        runCatching { close(NanoWSD.WebSocketFrame.CloseCode.NormalClosure, "bye", false) }
        runCatching { ioThread.quitSafely() }
    }

    companion object {
        /**
         * 以前是 10 秒。配对成功后用户要在浏览器弹窗里挑一个窗口再点共享，
         * 十几秒完全正常，于是连接会在共享真正开始之前就被自己掐掉。
         */
        private const val TIMEOUT_MS = 45_000L
    }
}
