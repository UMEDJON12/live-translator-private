package com.umedjon.livetranslator

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

object GoogleLive {
    private const val host = "generativelanguage.googleapis.com"
    const val socket = "wss://$host/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(25,TimeUnit.SECONDS).readTimeout(30,TimeUnit.SECONDS)
        .writeTimeout(25,TimeUnit.SECONDS).pingInterval(22,TimeUnit.SECONDS).build()
    fun request(key: String, url: String = socket) = Request.Builder().url(url)
        .header("x-goog-api-key", key).build().also { require(it.url.isHttps && it.url.host == host) }

    fun setup(model: String, target: String, echo: Boolean, voice: String): String {
        val config = JSONObject().put("responseModalities",JSONArray().put("AUDIO"))
            .put("translationConfig",JSONObject().put("targetLanguageCode",target).put("echoTargetLanguage",echo))
        if (voice.isNotEmpty()) config.put("speechConfig",JSONObject().put("voiceConfig",
            JSONObject().put("prebuiltVoiceConfig",JSONObject().put("voiceName",voice))))
        return JSONObject().put("setup",JSONObject().put("model","models/$model")
            .put("generationConfig",config)).toString()
    }

    fun frame(data: ByteArray) = JSONObject().put("realtimeInput",JSONObject().put("audio",
        JSONObject().put("mimeType","audio/pcm;rate=16000").put("data",Base64.getEncoder().encodeToString(data)))).toString()
    const val end = """{"realtimeInput":{"audioStreamEnd":true}}"""
    fun audio(message: JSONObject, output: (ByteArray) -> Unit) {
        val parts = message.optJSONObject("serverContent")?.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val data = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
            val mime = data.optString("mimeType","audio/pcm").lowercase().replace(" ","")
            if (mime.substringBefore(';') != "audio/pcm" || ("rate=" in mime && "rate=24000" !in mime)) { Diagnostics.log(Event.API,"mimeType"); continue }
            val bytes = Base64.getDecoder().decode(data.getString("data"))
            if (bytes.isNotEmpty() && bytes.size % 2 == 0) output(bytes) else Diagnostics.log(Event.API,"invalidLength=${bytes.size}")
        }
    }

    class HttpError(val code: Int) : Exception()
    fun voices(key: String): List<String> {
        val result = sortedSetOf<String>()
        var next = ""
        val seen = mutableSetOf<String>()
        do {
            check(seen.add(next))
            val url = "https://$host/v1beta/voices?type=prebuilt".toHttpUrl().newBuilder().apply {
                if (next.isNotBlank()) addQueryParameter("page_token",next)
            }.build()
            val page = http.newCall(request(key,url.toString())).execute().use {
                if (!it.isSuccessful) throw HttpError(it.code)
                JSONObject(it.body!!.string())
            }
            val voices = page.optJSONArray("voices") ?: JSONArray()
            for (i in 0 until voices.length()) {
                val v = voices.getJSONObject(i)
                if (v.optString("type","prebuilt").equals("prebuilt",true)) {
                    val id = v.optString("id",v.optString("name")).substringAfterLast('/')
                    if (id.isNotBlank()) result.add(id)
                }
            }
            next = page.optString("next_page_token",page.optString("nextPageToken"))
        } while (next.isNotBlank() && next != "null")
        check(result.isNotEmpty())
        return result.toList()
    }
}

// Capture supplies 100 ms of mono PCM16 at 16 kHz per frame.
class VoiceGate(private val preRoll: ((ByteArray)->Unit)? = null) {
    private var frames = 0
    private val lead = ArrayDeque<ByteArray>(2)
    private var speaking = false
    private var quiet = 0
    private var floor = 12.0
    private var heardSpeech = false
    private val resetFrames = 24 // 2.4 seconds of digital silence
    private var silence = 0
    private var restart = false

    fun accept(frame: ByteArray, onRestart: () -> Unit = {}, send: (ByteArray?) -> Unit): Boolean {
        var peak = 0.0
        var power = 0.0
        for (i in frame.indices step 2) {
            val sample = (frame[i].toInt() and 255) or (frame[i+1].toInt() shl 8)
            power += sample.toDouble()*sample
            if (i % 320 == 318) { peak = maxOf(peak,sqrt(power/160)); power = 0.0 }
        }
        // Only digital silence indicates a stopped source. Keep a soft onset after the gap.
        silence = if (peak == 0.0) minOf(resetFrames,silence+1) else 0
        if (heardSpeech && silence == resetFrames) restart = true
        if (peak < maxOf(45.0, floor*3)) floor = floor*0.9 + peak*0.1
        if (peak >= maxOf(38.0, minOf(140.0,floor*2.6))) {
            if (restart) onRestart()
            if (!speaking) {
                Diagnostics.log(Event.GATE,"peak=${peak.toInt()} floor=${floor.toInt()} threshold=${maxOf(38.0,minOf(140.0,floor*2.6)).toInt()}")
                frames = 0
            }
            frames++
            restart = false
            heardSpeech = true
            quiet = 0
            speaking = true
            while (lead.isNotEmpty()) (preRoll ?: send)(lead.removeFirst())
            send(frame)
        } else if (speaking) {
            frames++
            send(frame)
            if (++quiet == 12) {
                Diagnostics.log(Event.QUIET,"durationMs=${(frames-quiet)*100} tailMs=${quiet*100}")
                speaking = false
                send(null)
            }
        } else {
            if (lead.size == 2) lead.removeFirst()
            lead.addLast(frame)
        }
        return peak > 0
    }
}

fun cooldown(attempt: Int, quota: Boolean): Long =
    ((if (quota) 15000L else 1000L) shl attempt.coerceIn(0,6)).coerceAtMost(if (quota) 300000L else 30000L)
