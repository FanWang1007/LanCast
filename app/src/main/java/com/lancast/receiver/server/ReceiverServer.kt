package com.lancast.receiver.server

import android.content.Context
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject
import javax.net.ssl.SSLServerSocketFactory

/**
 * 接收端本体：HTTPS 静态资源 + /api/status + /ws 信令。
 * 注意 makeSecure() 必须在 start() 之前调用，否则拿到的仍是明文 socket。
 */
class ReceiverServer(
    private val ctx: Context,
    private val port: Int = com.lancast.receiver.ReceiverApp.DEFAULT_PORT,
    sslFactory: SSLServerSocketFactory? = null
) : NanoWSD(port) {

    init {
        if (sslFactory != null) {
            // NanoWSD 没有 SSL 构造器，只能靠 NanoHTTPD 的 makeSecure 挂上 SSLServerSocketFactory，
            // 且必须在 start() 之前调用，否则拿到的还是明文 socket。
            //
            // 协议列表不能写死。部分 Android 9 机型的 SSLSocket 并不支持 "TLSv1.3"，
            // 此时 setEnabledProtocols 抛的是 IllegalArgumentException（不是 IOException），
            // 整个服务会直接起不来，而日志里只会看到"端口被占用"这种误导性提示。
            // 探一个临时端口问出这台机器到底支持哪些协议，再取交集。
            val wanted = probeProtocols(sslFactory)
            makeSecure(sslFactory, wanted)
            com.lancast.receiver.ReceiverApp.tls = true
            com.lancast.receiver.util.Diag.log(
                "TLS 就绪，启用协议: ${wanted?.joinToString(",") ?: "系统默认"}"
            )
        } else {
            com.lancast.receiver.ReceiverApp.tls = false
        }
    }

    /** 返回 null 表示交给 NanoHTTPD 用系统支持的协议，避免和某些厂商 ROM 的 SSLSocket 打架 */
    private fun probeProtocols(f: SSLServerSocketFactory): Array<String>? {
        return runCatching {
            // createServerSocket(0) 返回的是 ServerSocket，要转成 SSLServerSocket 才有协议列表
            val probe = f.createServerSocket(0) as? javax.net.ssl.SSLServerSocket ?: return@runCatching null
            try {
                val arr = probe.supportedProtocols
                    .filter { it == "TLSv1.2" || it == "TLSv1.3" }
                    .toTypedArray()
                if (arr.isEmpty()) null else arr
            } finally {
                runCatching { probe.close() }
            }
        }.getOrNull()
    }

    override fun serve(session: IHTTPSession): Response {
        // 必须先把 WebSocket 升级请求交回 NanoWSD，否则 /ws 会被当成静态资源返回 404，
        // 浏览器永远连不上信令通道（配对页会一直卡在"连接已断开"）。
        if (isWebsocketRequested(session)) return super.serve(session)

        val uri = session.uri.substringBefore('?')
        if (uri == "/api/status") return statusJson()
        // 排查"配对成功但画面不切换"用的：浏览器直接打开这个地址就能看清卡在哪一步
        if (uri == "/api/diag") return diagJson()
        // 省掉"取 U 盘、插投影仪、翻文件"这一整圈，直接看接收端日志
        if (uri == "/api/log") {
            return newFixedLengthResponse(
                Response.Status.OK,
                NanoHTTPD.MIME_PLAINTEXT,
                com.lancast.receiver.util.Diag.tail(250)
            ).apply { addHeader("Cache-Control", "no-store") }
        }
        if (uri == "/healthz") {
            return newFixedLengthResponse(Response.Status.OK, NanoHTTPD.MIME_PLAINTEXT, "ok")
        }
        if (uri == "/" || uri == "/index.html") {
            return asset("web/index.html")
                ?: newFixedLengthResponse(Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "no index")
        }
        return asset("web$uri")
            ?: newFixedLengthResponse(Response.Status.NOT_FOUND, NanoHTTPD.MIME_PLAINTEXT, "not found")
    }

    private fun statusJson(): Response {
        val body = JSONObject().apply {
            put("name", com.lancast.receiver.ReceiverApp.deviceName)
            put("ip", com.lancast.receiver.ReceiverApp.localIp)
            put("port", port)
            put("tls", com.lancast.receiver.ReceiverApp.tls)
            put("state", com.lancast.receiver.ReceiverApp.state.name)
            put("model", android.os.Build.MODEL)
            put("sdk", android.os.Build.VERSION.SDK_INT)
            put("busy", Hub.isBusy())
        }.toString()
        return newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun diagJson(): Response {
        val app = com.lancast.receiver.ReceiverApp
        val body = JSONObject().apply {
            put("state", app.state.name)
            put("stage", app.stage)
            put("paired", Hub.current()?.paired == true)
            put("sender", Hub.current()?.clientName ?: JSONObject.NULL)
            put("pcState", app.pcState)
            put("iceState", app.iceState)
            put("frames", app.frames)
            put("videoSize", app.videoSize)
            put("pendingIce", app.pendingIce)
            put("msgCount", app.msgCount)
            put("lastMsg", app.lastMsg)
            put("webrtcReady", com.lancast.receiver.rtc.RtcCore.ready)
            put("rendererReady", com.lancast.receiver.rtc.RenderSink.renderer != null)
            put("playing", com.lancast.receiver.rtc.RenderSink.isPlaying)
            put("tls", app.tls)
            put("port", port)
            put("ip", app.localIp)
            put("error", app.lastError ?: JSONObject.NULL)
            put("clientError", app.clientError ?: JSONObject.NULL)
            put("stalls", app.stalls)
            put("lastGapMs", app.lastGapMs)
            put("maxGapMs", app.maxGapMs)
            put("volume", com.lancast.receiver.util.Volume.percent(ctx))
        }.toString()
        return newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", body)
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun asset(path: String): Response? {
        val stream = runCatching { ctx.assets.open(path) }.getOrNull() ?: return null
        return newChunkedResponse(Response.Status.OK, mimeOf(path), stream)
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun mimeOf(path: String): String = when {
        path.endsWith(".html") -> "text/html; charset=utf-8"
        path.endsWith(".js") -> "application/javascript; charset=utf-8"
        path.endsWith(".css") -> "text/css; charset=utf-8"
        path.endsWith(".svg") -> "image/svg+xml"
        path.endsWith(".json") -> "application/json; charset=utf-8"
        else -> "application/octet-stream"
    }

    /** NanoWSD 会让你在这里返回一个 WebSocket 实例，open() 由框架负责调用。 */
    override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): WebSocket {
        val uri = handshake.uri.substringBefore('?')
        return if (uri == "/ws") Hub.newSenderSocket(ctx, handshake)
        else Hub.rejected(handshake, "unknown path: $uri")
    }
}
