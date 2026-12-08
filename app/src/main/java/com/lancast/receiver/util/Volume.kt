package com.lancast.receiver.util

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * 系统媒体音量读写。
 *
 * 设计原则：设备音量只有一个事实来源，就是 AudioManager 自己。
 * 接收端既不持久化、也不在启动时主动写回，这样用户用遥控器调过的值
 * 不会在下次打开应用时被"还原"成某个默认数字。
 */
object Volume {

    private const val TAG = "LanCast"

    /** 当前媒体音量百分比 0..100；读不到返回 -1 */
    fun percent(ctx: Context): Int = runCatching {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return -1
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return -1
        Math.round(am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max)
    }.getOrElse {
        Log.w(TAG, "读取音量失败: ${it.message}")
        -1
    }

    /** 按百分比设置媒体音量；0 表示不弹系统音量条 */
    fun setPercent(ctx: Context, v: Int) {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return@runCatching
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max <= 0) return@runCatching
            am.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                Math.round(max * v.coerceIn(0, 100) / 100f),
                0
            )
        }.onFailure { Log.w(TAG, "设置音量失败: ${it.message}") }
    }
}
