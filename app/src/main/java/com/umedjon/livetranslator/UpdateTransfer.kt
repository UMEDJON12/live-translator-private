package com.umedjon.livetranslator

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import kotlin.math.ceil

const val REPO = "https://github.com/UMEDJON12/live-translator-updates/releases/"
const val CHANNEL_FILE = REPO+"latest/download/update.json"
const val MAX_APK = 128L * 1024 * 1024

fun trusted(url: HttpUrl, redirect: Boolean = false): Boolean {
    if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) return false
    if (url.fragment != null) return false
    if (url.toString().substringBefore('?') == STABLE && url.queryParameterNames == setOf("check") &&
        url.querySize == 1 && url.queryParameter("check")?.toLongOrNull() != null) return true
    if (redirect && url.host in setOf("release-assets.githubusercontent.com","objects.githubusercontent.com")) return true
    return url.toString().startsWith(REPO+"download/") || url.toString() == CHANNEL_FILE
}

internal fun validateStable(json: String) {
    val obj = JSONObject(json)
    require(obj.getBoolean("ready") && obj.getString("publishedAt").isNotBlank())
    require(obj.getString("tagName") == "v"+obj.getString("versionName"))
    require(obj.getString("packageName") == BuildConfig.APPLICATION_ID)
    require(obj.has("certificateSha256") && obj.getLong("size") > 0)
    Update.parse(json,BuildConfig.APPLICATION_ID,0,Int.MAX_VALUE)
}

data class Update(val name: String, val code: Long, val url: String, val hash: String,
                  val size: Long, val ruNotes: String, val enNotes: String, val json: String, val minSdk: Int = 29) {
    val filename get() = "Live-Translator-$name.apk"

    companion object {
        fun parse(json: String, pkg: String, installed: Long, sdk: Int): Update? {
            val obj = JSONObject(json)
            require(obj.getString("packageName") == pkg)
            if (obj.optBoolean("testOnly",false)) return null
            if (obj.has("certificateSha256")) require(obj.getString("certificateSha256").equals(
                "9f84112cff295a42100489801ec07dcb1b7c8e1f754107d846acbcba5f5aec83",true))
            val code = obj.getLong("versionCode")
            if (code <= installed || obj.optInt("minSdk",29) > sdk) return null
            val name = obj.getString("versionName")
            val url = obj.getString("apkUrl")
            val hash = obj.getString("sha256").lowercase()
            val size = obj.optLong("size",0)
            require(name.matches(Regex("[0-9A-Za-z._-]{1,64}")))
            require(url == REPO+"download/v$name/Live-Translator-$name.apk" && trusted(url.toHttpUrl()))
            require(hash.matches(Regex("[0-9a-f]{64}")) && size in 0..MAX_APK)
            val fallback = obj.getString("changelog")
            fun note(lang: String) = obj.optJSONObject("changelogs")?.optString(lang)?.takeIf { it.isNotBlank() } ?: fallback
            return Update(name,code,url,hash,size,note("ru"),note("en"),json,obj.optInt("minSdk",29))
        }
    }
}

// All lengths describe the identity representation. A server ignoring Range must
// replace the partial file, never append the complete response to the prefix.
data class DownloadPlan(val offset: Long, val total: Long)
fun planDownload(status: Int, local: Long, expected: Long, length: Long, range: String?): DownloadPlan {
    require(local in 0..MAX_APK && expected in 0..MAX_APK)
    val plan = when (status) {
        200 -> DownloadPlan(0, if (expected > 0) expected else length)
        206 -> {
            val m = requireNotNull(Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(range.orEmpty()))
            val (start,end,total) = m.groupValues.drop(1).map { it.toLong() }
            require(start == local && start < total && end == total-1)
            DownloadPlan(start,total)
        }
        else -> throw IOException("HTTP $status")
    }
    require(plan.total in 1..MAX_APK && (expected == 0L || plan.total == expected))
    require(length < 0 || length == plan.total-plan.offset)
    return plan
}

fun writePartial(file: File, input: InputStream, plan: DownloadPlan, checkActive: ()->Unit,
                 progress: (Long)->Unit) {
    checkActive()
    if (plan.offset > 0) require(file.length() == plan.offset)
    FileOutputStream(file,plan.offset > 0).use { out ->
        var position = plan.offset
        val buffer = ByteArray(32768)
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count == -1) break
            require(position+count <= plan.total)
            out.write(buffer,0,count)
            position += count
            progress(position)
        }
        if (position != plan.total) throw IOException("Incomplete response")
        out.fd.sync()
    }
}

fun sizeText(bytes: Long, ru: Boolean): String {
    val units = if (ru) listOf("Б","КБ","МБ") else listOf("B","KB","MB")
    val unit = if (bytes >= 1048576) 2 else if (bytes >= 1024) 1 else 0
    val value = if (unit == 0) bytes.toString() else
        String.format(if (ru) Locale.forLanguageTag("ru") else Locale.US,"%.1f",bytes / (1L shl (unit*10)).toDouble())
    return "$value "+units[unit]
}

data class TransferStats(val received: Long, val total: Long, val start: Long, val elapsed: Long) {
    val percent get() = if (total <= 0) -1 else (received*100/total).toInt().coerceIn(0,100)
    val speed get() = if (elapsed < 1000 || received <= start) 0L else (received-start)*1000/elapsed
    val remaining get() = (total-received).coerceAtLeast(0)
    val seconds get() = if (speed == 0L) -1L else ceil(remaining.toDouble()/speed).toLong()
    fun describe(ru: Boolean): String {
        fun size(n: Long) = sizeText(n,ru)
        val first = if (ru) "Скачано ${size(received)} из ${size(total)} · $percent%\nОсталось ${size(remaining)}"
            else "Downloaded ${size(received)} of ${size(total)} · $percent%\nRemaining ${size(remaining)}"
        if (seconds <= 0) return first
        val time = if (seconds >= 60) "${(seconds+59)/60} "+(if (ru) "мин" else "min")
            else "$seconds "+(if (ru) "с" else "s")
        return first + if (ru) "\nСкорость ${size(speed)}/с · примерно $time"
            else "\nSpeed ${size(speed)}/s · about $time"
    }
}
