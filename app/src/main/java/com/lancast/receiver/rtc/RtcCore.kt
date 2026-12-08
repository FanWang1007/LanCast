package com.lancast.receiver.rtc

import android.content.Context
import android.media.AudioAttributes
import android.os.SystemClock
import android.util.Log
import com.lancast.receiver.ReceiverApp
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack

/**
 * WebRTC 全局内核。只初始化一次。
 * 解码器用 DefaultVideoDecoderFactory → 优先走 MediaCodec 硬件解码，这是 1080p60 能稳住的前提。
 */
object RtcCore {

    private var initialized = false
    private var audioModule: JavaAudioDeviceModule? = null

    /** WebRTC native 是否可用。不可用时降级为纯信令模式，不让 App 崩溃。 */
    @Volatile
    var ready: Boolean = false
        private set

    lateinit var eglBase: EglBase
        private set
    lateinit var factory: PeerConnectionFactory
        private set

    @Synchronized
    fun init(ctx: Context) {
        if (initialized) return
        try {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            eglBase = EglBase.create()

            // 接收端不做采集，关掉 AEC/NS 省算力；音频按影视内容走媒体通路
            audioModule = JavaAudioDeviceModule.builder(ctx)
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .setUseStereoInput(true)
                .setUseStereoOutput(true)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .createAudioDeviceModule()

            factory = PeerConnectionFactory.builder()
                .setOptions(PeerConnectionFactory.Options())
                .setAudioDeviceModule(audioModule)
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
                .createPeerConnectionFactory()

            initialized = true
            ready = true
            Log.i(ReceiverApp.TAG, "WebRTC 内核初始化完成")
        } catch (t: Throwable) {
            Log.e(ReceiverApp.TAG, "WebRTC 初始化失败", t)
        }
    }

    /** 局域网直连：不需要 STUN/TURN，host candidate 足够。 */
    fun rtcConfig(): PeerConnection.RTCConfiguration =
        PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
}

/** 渲染目标。Activity 创建 SurfaceViewRenderer 后注册到这里，PeerSession 收到视频轨就挂上去。 */
object RenderSink {

    @Volatile var renderer: SurfaceViewRenderer? = null
    @Volatile private var current: VideoTrack? = null

    /** 首帧是否已到达。注意：挂上轨道 ≠ 有画面，解码器不认这个编码时轨道照样挂着但永远不出帧。 */
    @Volatile private var firstFrameFired = false

    /** 每秒统计回调，由 PeerSession 注册，把 fps/分辨率回传给电脑端 */
    var onStats: ((Int, Int, Int) -> Unit)? = null

    /** 首帧到达/断开时通知 Activity 切换全屏画面 */
    var onVideoActive: ((Boolean) -> Unit)? = null

    private var framesInWindow = 0
    private var windowStart = SystemClock.elapsedRealtime()
    private var lastW = 0
    private var lastH = 0
    private var shownW = -1
    private var shownH = -1

    /** 上一帧到达时刻，用来算帧间隔；0 表示还没收到过帧 */
    private var lastFrameAt = 0L

    val isPlaying: Boolean get() = firstFrameFired

    /**
     * 挂在这个 sink 上的是"首帧探测器"。画面切换必须以真实出帧为准：
     * 之前直接拿 addSink 当"开始播放"，一旦解码失败就会永远停在配对页且毫无提示。
     */
    private val tap = object : VideoSink {
        override fun onFrame(frame: VideoFrame) {
            val w = frame.rotatedWidth
            val h = frame.rotatedHeight
            lastW = w
            lastH = h
            framesInWindow++
            ReceiverApp.frames++
            // 分辨率稳定后不要每帧都写字符串，避免 30/60 fps 的无谓分配
            if (w != shownW || h != shownH) {
                shownW = w
                shownH = h
                ReceiverApp.videoSize = "${w}×${h}"
            }

            val now = SystemClock.elapsedRealtime()

            /*
             * 帧间隔统计。
             *
             * "每隔几秒卡一下"这种描述无法定位问题：可能是编码端降帧、可能是无线丢包、
             * 也可能是本机渲染跟不上。帧间隔能把这三种直接分开：
             *   - 间隔周期性拉到 500ms~2s，且 fps 均值明显低于设定值 → 帧没来（编码/网络）
             *   - 间隔稳定在 33/66ms，但画面仍顿 → 帧来了，渲染或显示环节慢
             * 阈值取 200ms：30fps 的正常间隔是 33ms，200ms 已经等于连丢 6 帧，算一次卡顿。
             */
            if (lastFrameAt > 0L) {
                val gap = now - lastFrameAt
                ReceiverApp.lastGapMs = gap
                if (gap > 200L) {
                    ReceiverApp.stalls++
                    if (gap > ReceiverApp.maxGapMs) ReceiverApp.maxGapMs = gap
                }
            }
            lastFrameAt = now

            if (!firstFrameFired) {
                firstFrameFired = true
                ReceiverApp.stage = "首帧已到达 ${w}×${h}"
                if (renderer != null) onVideoActive?.invoke(true)
            }
            val dt = now - windowStart
            if (dt >= 1000) {
                onStats?.invoke((framesInWindow * 1000L / dt).toInt(), lastW, lastH)
                framesInWindow = 0
                windowStart = now
            }
        }
    }

    /** 已挂载轨道的 id，用来识别重复挂载（见 attach 注释） */
    @Volatile private var attachedId: String? = null

    fun attach(track: VideoTrack) {
        val id = runCatching { track.id() }.getOrNull()
        /*
         * 同一条轨道被重复挂载必须拦住。
         *
         * Unified Plan 下 PeerConnection.Observer 的 onTrack 和 onAddTrack 有可能
         * 对同一条视频轨各回调一次（不同内核版本行为不一致）。以前这里无条件
         * addSink，两次挂载就是两份 sink：每一帧被渲染两遍、被统计两遍，
         * 渲染线程和 GPU 直接做双份工，帧率腰斩、卡顿倍增——
         * 而且表面症状和"网络卡"一模一样，极难往这里想。
         */
        if (current === track && id != null && id == attachedId && renderer != null) {
            Log.i(ReceiverApp.TAG, "视频轨 $id 已挂载，忽略重复挂载")
            return
        }
        current?.let { old ->
            renderer?.let { r -> runCatching { old.removeSink(r) } }
            runCatching { old.removeSink(tap) }
        }
        current = track
        attachedId = id
        firstFrameFired = false
        framesInWindow = 0
        windowStart = SystemClock.elapsedRealtime()
        shownW = -1
        shownH = -1
        lastFrameAt = 0L
        ReceiverApp.frames = 0L
        ReceiverApp.stalls = 0
        ReceiverApp.lastGapMs = 0L
        ReceiverApp.maxGapMs = 0L

        runCatching { track.addSink(tap) }
        renderer?.let { r -> runCatching { track.addSink(r) } }
        ReceiverApp.stage = if (renderer == null) {
            "已收到画面轨，但渲染器不可用（WebRTC 未初始化）"
        } else {
            "已收到画面轨，等待首帧"
        }
    }

    /** Activity 重建时把新的渲染器接上已经存在的轨道 */
    fun rebind(r: SurfaceViewRenderer) {
        renderer = r
        current?.let { t ->
            runCatching { t.removeSink(r) }
            runCatching { t.addSink(r) }
        }
    }

    fun detach() {
        val t = current
        if (t != null) {
            renderer?.let { r -> runCatching { t.removeSink(r) } }
            runCatching { t.removeSink(tap) }
        }
        current = null
        attachedId = null
        firstFrameFired = false
        framesInWindow = 0
        onVideoActive?.invoke(false)
    }
}
