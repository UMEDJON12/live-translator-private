package com.umedjon.livetranslator

import java.io.IOException
import java.io.FileNotFoundException
import javax.net.ssl.SSLException

internal const val AUTO_CHECK = "updates_auto_check"
internal const val POLL_MS = 60000L
internal const val CACHE_MS = 86400000L
internal const val STABLE = "https://raw.githubusercontent.com/UMEDJON12/live-translator-updates/main/updates/stable.json"

internal class UpdateVisit {
    private var entered = false
    private var offered = 0L
    private var failures = 0
    fun leave(rotating: Boolean) {
        if (!rotating) { entered = false; offered = 0 }
    }
    fun enter(): Boolean {
        if (entered) return false
        entered = true
        return true
    }
    fun offer(code: Long, manual: Boolean): Boolean {
        if (!manual && offered == code) return false
        offered = code
        return true
    }
    fun interval(success: Boolean): Long {
        failures = if (success) 0 else failures+1
        return if (failures in 1..2) 5000L else POLL_MS
    }
    fun fresh(now: Long, checked: Long) = checked > 0 && now-checked in 0..CACHE_MS
}

internal class HttpStatus(val status: Int, val retryAfter: Int, val apk: Boolean) : IOException("HTTP $status")
internal fun retryDelay(e: IOException, attempt: Int): Long? {
    if (attempt >= 3 || e is SSLException || e is FileNotFoundException) return null
    if (e is HttpStatus) {
        if (e.status !in listOf(408,429,500,502,503,504) && !(e.apk && e.status == 404)) return null
        if (e.retryAfter > 0) return e.retryAfter.coerceAtMost(10)*1000L
    }
    return if (attempt == 1) 1000L else 3000L
}
