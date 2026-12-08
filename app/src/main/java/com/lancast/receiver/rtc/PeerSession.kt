package com.lancast.receiver.rtc

import android.util.Log
import com.lancast.receiver.ReceiverApp
import com.lancast.receiver.SessionState
import com.lancast.receiver.server.SenderSocket
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack

/**
 * 接收端的一个 PeerConnection。接收端永远是 answerer：
 * 电脑端发 offer → 这里 setRemoteDescription → createAnswer → 回传。
 *
 * 音视频必须落在同一个 PeerConnection 内，lip-sync 由 RTCP SR 自动对齐，
 * 不要把音频拆到另一条通道上，否则要自己算 NTP 对齐。
 */
class PeerSession(private val socket: SenderSocket) : PeerConnection.Observer {

    private val pc: PeerConnection? = runCatching {
        RtcCore.factory.createPeerConnection(RtcCore.rtcConfig(), this)
    }.onFailure { Log.e(ReceiverApp.TAG, "PeerConnection 创建失败", it) }.getOrNull()

    @Volatile private var closed = false

    /** 远端 SDP 是否已应用。未应用就 addIceCandidate 会直接失败，候选必须排队。 */
    @Volatile private var remoteSet = false

    private val pendingIce = ArrayList<IceCandidate>()

    /** 最近一次应用的 offer 与生成的 answer，用来识别"重发的同一份 offer" */
    @Volatile private var lastOffer: String? = null
    @Volatile private var lastAnswer: String? = null

    fun isDuplicateOffer(sdp: String): Boolean = sdp == lastOffer && lastAnswer != null

    /** 重复的 offer 不重新应用（那会抛 InvalidStateError），直接把上次的 answer 再回一遍 */
    fun resendAnswer() {
        val a = lastAnswer ?: return
        socket.sendSignal(JSONObject().put("c", "answer").put("sdp", a))
        ReceiverApp.stage = "已重发 answer，等待 ICE 连通"
    }

    init {
        // 这里以前是静默 return，于是"配对成功但画面不动"在屏幕上毫无线索。
        // 现在把原因同时送到屏幕和电脑端。
        if (pc == null) {
            val why = if (!RtcCore.ready) {
                "WebRTC 内核未初始化，无法接收画面（见 lancast.log）"
            } else {
                "PeerConnection 创建失败（见 lancast.log）"
            }
            ReceiverApp.stage = why
            socket.sendSignal(JSONObject().put("c", "error").put("msg", why))
        }
    }

    fun handleRemoteOffer(sdp: String) {
        if (closed) return
        val conn = pc ?: return
        lastOffer = sdp
        ReceiverApp.stage = "收到 offer，正在应答"
        conn.setRemoteDescription(
            object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onSetSuccess() {
                    remoteSet = true
                    flushPendingIce()
                    createAnswer()
                }

                override fun onCreateFailure(p0: String?) {}
                override fun onSetFailure(p0: String?) {
                    Log.e(ReceiverApp.TAG, "setRemoteDescription 失败: $p0")
                    ReceiverApp.stage = "SDP 解析失败：$p0"
                    socket.sendSignal(JSONObject().put("c", "error").put("msg", "接收端解析 SDP 失败：$p0"))
                }
            },
            SessionDescription(SessionDescription.Type.OFFER, sdp)
        )
    }

    fun handleRemoteIce(cand: JSONObject) {
        if (closed) return
        val c = IceCandidate(
            if (cand.isNull("sdpMid")) null else cand.optString("sdpMid"),
            if (cand.isNull("sdpMLineIndex")) 0 else cand.optInt("sdpMLineIndex"),
            cand.optString("candidate")
        )
        synchronized(pendingIce) {
            if (!remoteSet) {
                // Chrome 在 setLocalDescription 之后立刻开始吐候选，而这边 SDP 还没应用完。
                // 之前这些候选全被丢掉，ICE 只能靠对端反射候选兜底，连接时快时慢甚至不通。
                if (pendingIce.size < 128) pendingIce.add(c)
                ReceiverApp.pendingIce = pendingIce.size
                return
            }
        }
        addIce(c)
    }

    private fun flushPendingIce() {
        val list: List<IceCandidate>
        synchronized(pendingIce) {
            list = ArrayList(pendingIce)
            pendingIce.clear()
            ReceiverApp.pendingIce = 0
        }
        if (list.isNotEmpty()) {
            Log.i(ReceiverApp.TAG, "补投 ${list.size} 个早到的 ICE 候选")
            list.forEach { addIce(it) }
        }
    }

    private fun addIce(c: IceCandidate) {
        val conn = pc ?: return
        runCatching { conn.addIceCandidate(c) }
            .onFailure { Log.w(ReceiverApp.TAG, "addIceCandidate 失败: ${it.message}") }
    }

    private fun createAnswer() {
        val conn = pc ?: return
        // Unified Plan 下这两条 legacy 约束其实被忽略，m-line 方向由 offer 决定，
        // 保留只是为了兼容老版本内核。
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        }
        conn.createAnswer(
            object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription) {
                    conn.setLocalDescription(
                        object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onSetSuccess() {
                                lastAnswer = desc.description
                                socket.sendSignal(
                                    JSONObject().put("c", "answer").put("sdp", desc.description)
                                )
                                ReceiverApp.stage = "answer 已发送，等待 ICE 连通"
                            }

                            override fun onCreateFailure(p0: String?) {}
                            override fun onSetFailure(p0: String?) {
                                Log.e(ReceiverApp.TAG, "setLocalDescription 失败: $p0")
                                ReceiverApp.stage = "设置本地 SDP 失败：$p0"
                            }
                        },
                        desc
                    )
                }

                override fun onSetSuccess() {}
                override fun onCreateFailure(p0: String?) {
                    Log.e(ReceiverApp.TAG, "createAnswer 失败: $p0")
                    ReceiverApp.stage = "生成 answer 失败：$p0"
                    socket.sendSignal(JSONObject().put("c", "error").put("msg", "接收端生成 answer 失败：$p0"))
                }

                override fun onSetFailure(p0: String?) {}
            },
            constraints
        )
    }

    // ---------- 轨道接入 ----------

    private fun handleTrack(track: MediaStreamTrack?) {
        when (track) {
            is VideoTrack -> {
                RenderSink.onStats = { fps, w, h -> socket.sendStats(fps, w, h) }
                RenderSink.attach(track)
                Log.i(ReceiverApp.TAG, "视频轨已挂载: ${track.id()}")
            }
            is org.webrtc.AudioTrack -> {
                // 远端音频由 AudioDeviceModule 自动播放，无需手动挂 sink
                Log.i(ReceiverApp.TAG, "音频轨已挂载: ${track.id()}")
            }
            else -> Log.w(ReceiverApp.TAG, "未知轨道: ${track?.kind()}")
        }
    }

    override fun onTrack(transceiver: RtpTransceiver?) {
        handleTrack(transceiver?.receiver?.track())
    }

    override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<MediaStream>?) {
        handleTrack(receiver?.track())
    }

    // ---------- PeerConnection.Observer ----------

    override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}

    override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
        ReceiverApp.iceState = newState?.name ?: "-"
        Log.i(ReceiverApp.TAG, "ICE: $newState")
        if (newState == PeerConnection.IceConnectionState.CHECKING) {
            ReceiverApp.stage = "ICE 正在连通…"
        }
        if (newState == PeerConnection.IceConnectionState.CONNECTED ||
            newState == PeerConnection.IceConnectionState.COMPLETED
        ) {
            ReceiverApp.stage = "ICE 已连通，等待画面"
        }
        if (newState == PeerConnection.IceConnectionState.DISCONNECTED ||
            newState == PeerConnection.IceConnectionState.FAILED
        ) {
            RenderSink.detach()
            ReceiverApp.state = SessionState.PAIRED
            ReceiverApp.stage = "ICE 断开（$newState），检查 AP 隔离 / 5G 频段"
        }
    }

    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
    override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}
    override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>?) {}

    override fun onIceCandidate(candidate: IceCandidate?) {
        val c = candidate ?: return
        val payload = JSONObject()
            .put("candidate", c.sdp)
            .put("sdpMid", c.sdpMid ?: JSONObject.NULL)
            .put("sdpMLineIndex", c.sdpMLineIndex)
        socket.sendSignal(JSONObject().put("c", "ice").put("cand", payload))
    }

    override fun onAddStream(stream: MediaStream?) {}
    override fun onRemoveStream(stream: MediaStream?) {}
    override fun onDataChannel(dataChannel: DataChannel?) {}

    override fun onRenegotiationNeeded() {
        Log.i(ReceiverApp.TAG, "需要重新协商")
    }

    override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
        ReceiverApp.pcState = newState?.name ?: "-"
        Log.i(ReceiverApp.TAG, "连接状态: $newState")
        when (newState) {
            PeerConnection.PeerConnectionState.CONNECTED -> {
                ReceiverApp.state = SessionState.STREAMING
                // 注意：连接建立不代表有画面。首帧由 RenderSink 的探测器负责，
                // 这样"连上了但解码不出画面"才会被看出来，而不是停在一个说不清的界面上。
                if (!RenderSink.isPlaying) ReceiverApp.stage = "连接已建立，等待首帧…"
            }
            PeerConnection.PeerConnectionState.DISCONNECTED,
            PeerConnection.PeerConnectionState.FAILED -> {
                RenderSink.detach()
                ReceiverApp.state = SessionState.PAIRED
                ReceiverApp.stage = "媒体连接断开（$newState）"
            }
            PeerConnection.PeerConnectionState.CLOSED -> {
                RenderSink.detach()
                ReceiverApp.state = SessionState.IDLE
            }
            else -> {}
        }
    }

    fun close() {
        if (closed) return
        closed = true
        RenderSink.onStats = null
        RenderSink.detach()
        synchronized(pendingIce) { pendingIce.clear() }
        runCatching {
            val conn = pc ?: return@runCatching
            conn.close()
            conn.dispose()
        }
        ReceiverApp.pcState = "-"
        ReceiverApp.iceState = "-"
    }
}
