package com.lancast.receiver.server

import android.content.Context
import android.util.Log
import com.lancast.receiver.R
import com.lancast.receiver.ReceiverApp
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory

/**
 * 从 res/raw/lancast.p12 载入自签证书。
 * 证书由 tools/gen-cert.ps1 用 keytool 生成，SAN 里带投影仪 IP，
 * 这样浏览器只需接受一次警告，之后就是安全上下文（getDisplayMedia 的前提）。
 */
object Tls {

    private const val PASS = "lancast"

    fun serverSocketFactory(ctx: Context): SSLServerSocketFactory? = runCatching {
        val ks = KeyStore.getInstance("PKCS12")
        ctx.resources.openRawResource(R.raw.lancast).use { input ->
            ks.load(input, PASS.toCharArray())
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, PASS.toCharArray())
        val sc = SSLContext.getInstance("TLS")
        sc.init(kmf.keyManagers, null, null)
        sc.serverSocketFactory
    }.onFailure {
        Log.e(ReceiverApp.TAG, "TLS 初始化失败，将回退到 HTTP（此时网页捕获不可用）", it)
    }.getOrNull()
}
