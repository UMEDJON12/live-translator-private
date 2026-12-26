package com.umedjon.livetranslator

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

internal object PreviewTts {
    const val PRIMARY = "gemini-3.8-flash-lite-tts"
    const val BACKUP = "gemini-2.5-flash-tts"

    fun body(model: String, id: String, phrase: String): String {
        val voice = if (model == PRIMARY) JSONObject().put("voice",id)
            else JSONObject().put("prebuiltVoiceConfig",JSONObject().put("voiceName",id))
        val generation = JSONObject().put("responseModalities",JSONArray().put("AUDIO"))
            .put("speechConfig",JSONObject().put("voiceConfig",voice))
        val part = JSONObject().put("text",phrase)
        return JSONObject().put("contents",JSONArray().put(JSONObject().put("parts",JSONArray().put(part))))
            .put("generationConfig",generation).toString()
    }

    fun load(synthesize: (String) -> ByteArray): ByteArray = try {
        synthesize(PRIMARY)
    } catch (e: GoogleLive.HttpError) {
        if (e.code !in setOf(404,410,500,501,502,503,504)) throw e
        Diagnostics.log(Event.PREVIEW,"fallback HTTP=${e.code}")
        synthesize(BACKUP)
    }

    fun phrase(target: String, ru: Boolean) = when (target.substringBefore('-')) {
        "ru" -> "Здравствуйте! Так звучит мой голос при переводе."
        "en" -> "Hello! This is how my voice sounds in translation."
        "de" -> "Hallo! So klingt meine Stimme bei der Übersetzung."
        "fr" -> "Bonjour ! Voici ma voix pour la traduction."
        "es" -> "¡Hola! Así suena mi voz al traducir."
        "it" -> "Ciao! Ecco la mia voce per la traduzione."
        "pt" -> "Olá! Esta é a minha voz na tradução."
        "uz" -> "Salom! Tarjima paytida ovozim shunday eshitiladi."
        "uk" -> "Вітаю! Так звучить мій голос під час перекладу."
        "fa" -> "سلام! صدای من هنگام ترجمه این‌طور است."
        "ar" -> "مرحباً! هكذا يبدو صوتي أثناء الترجمة."
        "tr" -> "Merhaba! Çeviri yaparken sesim böyle duyulur."
        "zh" -> "你好！这就是我翻译时的声音。"
        "ja" -> "こんにちは。翻訳するときの私の声です。"
        "ko" -> "안녕하세요. 번역할 때 제 목소리는 이렇게 들립니다."
        "hi" -> "नमस्ते! अनुवाद करते समय मेरी आवाज़ ऐसी लगती है।"
        else -> if (ru) "Здравствуйте! Так звучит мой голос при переводе."
            else "Hello! This is how my voice sounds in translation."
    }
}

// A dialog owns one preview. All AudioTrack operations and UI changes are on
// the main thread. A retired request cannot start playback or update a new row.
internal class VoicePreview(
    private val context: Context,
    private val changed: (String?) -> Unit
) {
    private class Job(val id: String) {
        @Volatile var call: Call? = null
    }
    private val main = Handler(Looper.getMainLooper())
    private val cache = PreviewCache(File(context.cacheDir,"voice-previews"))
    private val phrase = PreviewTts.phrase(context.target,context.ru)
    @Volatile private var current: Job? = null
    private var player: AudioTrack? = null
    val id get() = current?.id
    val loading get() = current != null && player == null

    fun toggle(voice: Voice) {
        val same = id == voice.id
        stop()
        if (same) return
        val job = Job(voice.id)
        current = job
        Diagnostics.log(Event.PREVIEW,"loading")
        changed(null)
        thread(name="VoicePreview") {
            val result = runCatching {
                cache.read(job.id,phrase)?.also { Diagnostics.log(Event.PREVIEW,"cached") }
                    ?: download(job)
            }
            main.post {
                if (current === job) result.onSuccess { pcm ->
                    runCatching { play(job,pcm) }.onFailure { fail(it) }
                }.onFailure { fail(it) }
            }
        }
    }

    private fun download(job: Job): ByteArray {
        val key = Vault.read(context)
        if (key.isEmpty()) throw GoogleLive.HttpError(401)
        val pcm = PreviewTts.load { model ->
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val body = PreviewTts.body(model,job.id,phrase).toRequestBody("application/json".toMediaType())
            val call = GoogleLive.http.newCall(GoogleLive.request(key,url).newBuilder().post(body).build())
            job.call = call
            check(current === job)
            call.execute().use { response ->
                val data = checkNotNull(response.body)
                if (!response.isSuccessful) {
                    val status = response.code
                    if (status == 400 || status == 403) {
                        val error = response.peekBody(8192).string()
                        if (error.contains("API_KEY_INVALID",true) || error.contains("API key",true))
                            throw GoogleLive.HttpError(401)
                        if (error.contains(model,true) && error.contains("model",true))
                            throw GoogleLive.HttpError(404)
                    }
                    throw GoogleLive.HttpError(status)
                }
                require(!data.source().request(2L*1024*1024))
                PreviewAudio.decode(JSONObject(data.string()))
            }
        }
        runCatching { cache.save(job.id,phrase,pcm) }
            .onFailure { Diagnostics.log(Event.PREVIEW_ERROR,"cache write") }
        return pcm
    }

    private fun play(job: Job, pcm: ByteArray) {
        val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size).build()
        player = track
        check(track.write(pcm,0,pcm.size) == pcm.size)
        track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(track: AudioTrack) { if (current === job) stop() }
            override fun onPeriodicNotification(track: AudioTrack) {}
        },main)
        track.setNotificationMarkerPosition(pcm.size/2)
        track.play()
        // Some devices miss the last-frame marker on static tracks.
        main.postDelayed({ if (current === job) stop() },pcm.size/48L+500)
        Diagnostics.log(Event.PREVIEW,"playing")
        changed(null)
    }

    fun stop() {
        val old = current ?: return
        current = null
        old.call?.cancel()
        main.removeCallbacksAndMessages(null)
        player?.let {
            runCatching { it.pause() }
            runCatching { it.release() }
        }
        player = null
        Diagnostics.log(Event.PREVIEW,"stopped")
        changed(null)
    }

    private fun fail(error: Throwable) {
        val status = (error as? GoogleLive.HttpError)?.code
        Diagnostics.log(Event.PREVIEW_ERROR,"HTTP=$status network=${error is IOException}")
        stop()
        changed(with(context) {
            when {
                status == 429 -> tr("Лимит запросов исчерпан. Повторите позже.","Rate limit reached. Try again later.")
                status == 401 || status == 403 -> describe(State.KEY)
                error is IOException -> tr("Не удалось загрузить пример. Проверьте подключение к интернету.",
                    "Couldn't load the preview. Check your internet connection.")
                else -> tr("Не удалось воспроизвести пример. Попробуйте другой голос или повторите позже.",
                    "Couldn't play the preview. Try another voice or try again later.")
            }
        })
    }
}
