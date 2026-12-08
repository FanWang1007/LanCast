package com.lancast.receiver.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.lancast.receiver.ReceiverApp

/**
 * mDNS 广播 _lancast._tcp，方便电脑端自动发现。
 * 当贝 OS 上 mDNS 不一定可靠，所以电脑端必须保留"手输 IP"的兜底入口。
 */
class Advertiser(private val ctx: Context, private val port: Int) {

    private var nsd: NsdManager? = null

    /** unregisterService 必须传入注册时的同一个 listener 实例，否则永远注销不掉 */
    private var listener: NsdManager.RegistrationListener? = null

    fun start() {
        runCatching {
            nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = ReceiverApp.deviceName
                serviceType = "_lancast._tcp."
                setPort(port)
            }
            val l = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) {
                    Log.i(ReceiverApp.TAG, "mDNS 已广播: ${info.serviceName}")
                }

                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    Log.w(ReceiverApp.TAG, "mDNS 广播失败: $errorCode")
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            }
            listener = l
            nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        }.onFailure { Log.w(ReceiverApp.TAG, "mDNS 不可用，忽略: ${it.message}") }
    }

    fun stop() {
        val l = listener ?: return
        runCatching { nsd?.unregisterService(l) }
        listener = null
    }
}
