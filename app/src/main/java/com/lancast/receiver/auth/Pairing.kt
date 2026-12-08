package com.lancast.receiver.auth

import java.security.SecureRandom
import java.util.Collections
import java.util.UUID

/**
 * 配对与令牌。
 * 规则：6 位 PIN，5 分钟有效；连续错误 3 次锁定 60 秒；成功配对后签发长期 token。
 */
object Pairing {

    private const val PIN_TTL_MS = 5 * 60 * 1000L
    private const val LOCK_MS = 60 * 1000L
    private const val MAX_FAILS = 3

    private val rnd = SecureRandom()
    private var pin: String = ""
    private var expiresAt: Long = 0
    private var fails: Int = 0
    private var lockedUntil: Long = 0
    private val tokens: MutableSet<String> = Collections.synchronizedSet(HashSet())

    @Synchronized
    fun rotate() {
        pin = String.format("%06d", rnd.nextInt(1_000_000))
        expiresAt = System.currentTimeMillis() + PIN_TTL_MS
        fails = 0
    }

    @Synchronized
    fun currentPin(): String {
        if (pin.isEmpty() || System.currentTimeMillis() > expiresAt) rotate()
        return pin
    }

    @Synchronized
    fun remainingSec(): Long {
        val left = (expiresAt - System.currentTimeMillis()) / 1000
        return if (left < 0) 0 else left
    }

    @Synchronized
    fun lockedSeconds(): Long {
        val left = (lockedUntil - System.currentTimeMillis()) / 1000
        return if (left < 0) 0 else left
    }

    @Synchronized
    fun verifyPin(input: String): Boolean {
        val now = System.currentTimeMillis()
        if (now < lockedUntil) return false
        if (now > expiresAt) {
            rotate()
            return false
        }
        if (input.trim() == pin) {
            fails = 0
            return true
        }
        fails++
        if (fails >= MAX_FAILS) {
            lockedUntil = now + LOCK_MS
            fails = 0
            rotate()
        }
        return false
    }

    @Synchronized
    fun issueToken(): String {
        val t = UUID.randomUUID().toString().replace("-", "")
        tokens.add(t)
        return t
    }

    @Synchronized
    fun verifyToken(token: String?): Boolean =
        !token.isNullOrBlank() && tokens.contains(token)

    @Synchronized
    fun revokeAll() = tokens.clear()
}
