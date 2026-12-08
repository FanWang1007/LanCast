package com.lancast.receiver.util

import android.content.Context
import android.util.Log
import com.lancast.receiver.ReceiverApp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 现场诊断。投影仪上拿不到 adb 和 logcat，出问题只能靠屏幕提示和这个日志文件。
 * 文件位置：/sdcard/Android/data/com.lancast.receiver/files/lancast.log
 * 用投影仪自带的文件管理就能直接打开。
 */
object Diag {

    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    private var file: File? = null

    fun init(ctx: Context) {
        runCatching {
            val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            file = File(dir, "lancast.log")
        }
    }

    fun log(msg: String) {
        Log.i(ReceiverApp.TAG, msg)
        append("I", msg, null)
    }

    fun err(msg: String, t: Throwable? = null) {
        Log.e(ReceiverApp.TAG, msg, t)
        append("E", msg, t)
    }

    /** 把异常压成一行可读文本，方便直接显示在屏幕上 */
    fun describe(t: Throwable?): String {
        if (t == null) return "未知原因"
        val msg = t.message?.takeIf { it.isNotBlank() }
        return t.javaClass.simpleName + (msg?.let { ": $it" } ?: "")
    }

    /** 读取日志尾部，供 /api/log 直接在浏览器里看，省掉 ADB 和 U 盘来回 */
    fun tail(maxLines: Int = 200): String {
        val f = file ?: return "(日志不可用)"
        return runCatching {
            if (!f.exists()) return "(还没有日志)"
            val text = if (f.length() > 512_000L) {
                java.io.RandomAccessFile(f, "r").use { raf ->
                    raf.seek(f.length() - 256_000L)
                    val buf = ByteArray(256_000)
                    val n = raf.read(buf)
                    String(buf, 0, if (n > 0) n else 0, Charsets.UTF_8)
                }
            } else {
                f.readText()
            }
            text.split('\n').takeLast(maxLines).joinToString("\n")
        }.getOrElse { "读取失败: ${it.message}" }
    }

    private fun append(level: String, msg: String, t: Throwable?) {
        val f = file ?: return
        runCatching {
            val sb = StringBuilder()
            sb.append(fmt.format(Date())).append(' ').append(level).append(' ').append(msg)
            if (t != null) {
                sb.append('\n').append(Log.getStackTraceString(t))
            }
            sb.append('\n')
            f.appendText(sb.toString())
        }
    }
}
