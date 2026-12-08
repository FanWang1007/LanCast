package com.lancast.receiver.server

import android.content.Context
import android.util.Log
import com.lancast.receiver.ReceiverApp
import com.lancast.receiver.SessionState
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONObject

/**
 * 会话总线：同一时刻只允许一个发送端占用接收端。
 * 第二个设备连进来会收到 busy，需要现场用遥控器/当前设备主动释放。
 */
object Hub {

    @Volatile private var active: SenderSocket? = null

    fun newSenderSocket(ctx: Context, handshake: NanoHTTPD.IHTTPSession): NanoWSD.WebSocket =
        SenderSocket(ctx, handshake)

    fun rejected(handshake: NanoHTTPD.IHTTPSession, reason: String): NanoWSD.WebSocket =
        RejectedSocket(handshake, reason)

    fun isBusy(): Boolean = active?.paired == true

    fun current(): SenderSocket? = active

    fun attach(s: SenderSocket) {
        active = s
        ReceiverApp.activeSender = s.clientName
        ReceiverApp.state = SessionState.PAIRED
    }

    fun detach(s: SenderSocket) {
        if (active === s) {
            active = null
            ReceiverApp.activeSender = null
            ReceiverApp.state = SessionState.IDLE
        }
    }
}

/** 路径不匹配等情况的兜底 socket：发一条错误就关掉，避免悬挂连接。 */
class RejectedSocket(
    handshake: NanoHTTPD.IHTTPSession,
    private val reason: String
) : NanoWSD.WebSocket(handshake) {

    override fun onOpen() {
        runCatching {
            send(JSONObject().put("c", "error").put("msg", reason).toString())
            close(NanoWSD.WebSocketFrame.CloseCode.NormalClosure, "rejected", false)
        }.onFailure { Log.w(ReceiverApp.TAG, "reject send failed") }
    }

    override fun onClose(code: NanoWSD.WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {}
    override fun onException(e: java.io.IOException) {}
    override fun onMessage(payload: NanoWSD.WebSocketFrame) {}
    override fun onPong(payload: NanoWSD.WebSocketFrame) {}
}
