package com.umedjon.livetranslator

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.media.*
import android.media.projection.MediaProjection
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.accessibility.AccessibilityManager
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.roundToInt

fun excluded(c: Context): Set<Int> {
    val pm = c.packageManager
    val ids = mutableSetOf(Process.myUid())
    val a = c.getSystemService(AccessibilityManager::class.java)!!
    a.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        .forEach { ids.add(it.resolveInfo.serviceInfo.applicationInfo.uid) }
    for (action in listOf(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE,
        "android.accessibilityservice.AccessibilityService")) {
        pm.queryIntentServices(Intent(action),0).forEach { ids.add(it.serviceInfo.applicationInfo.uid) }
    }
    val names = Settings.Secure.getString(c.contentResolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        .orEmpty().split(':').map { it.substringBefore('/') } +
        Settings.Secure.getString(c.contentResolver,Settings.Secure.TTS_DEFAULT_SYNTH).orEmpty()
    names.filter { it.isNotEmpty() }.forEach { name -> runCatching { ids.add(pm.getPackageUid(name,0)) } }
    return ids
}

class MediaInput(private val c: Context, projection: MediaProjection, private val onFrame: (ByteArray?)->Unit,
                 private val blocked: (Boolean)->Unit, private val failure: ()->Unit) {
    private val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
        .addMatchingUsage(AudioAttributes.USAGE_MEDIA).apply { excluded(c).forEach { excludeUid(it) } }.build()
    private val recorder = AudioRecord.Builder().setAudioPlaybackCaptureConfig(capture)
        .setAudioFormat(AudioFormat.Builder().setSampleRate(16000).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setBufferSizeInBytes(maxOf(12800, AudioRecord.getMinBufferSize(16000,
            AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)*2)).build()
    @Volatile private var closed = false
    fun start() {
        recorder.startRecording()
        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        thread(name="MediaOnly") {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val manager = c.getSystemService(AudioManager::class.java)!!
                val gate = VoiceGate()
                var silent = 0
                var warned = false
                while (!closed) {
                    val frame = ByteArray(3200)
                    var at = 0
                    while (at < frame.size && !closed) {
                        val n = recorder.read(frame,at,frame.size-at,AudioRecord.READ_BLOCKING)
                        check(n>0)
                        at += n
                    }
                    if (closed) break
                    silent = if (gate.accept(frame,onFrame)) 0 else silent+1
                    val warning = silent >= 100 && manager.isMusicActive
                    if (warning != warned) { warned = warning; blocked(warning) }
                }
            } catch (_: Exception) { if (!closed) failure() }
        }
    }
    fun close() {
        closed = true
        runCatching { recorder.stop() }
        recorder.release()
    }
}

class Speaker(private val c: Context, private val failure: () -> Unit) {
    private val manager = c.getSystemService(AudioManager::class.java)!!
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs).setOnAudioFocusChangeListener { }.build()
    private val queue = ArrayBlockingQueue<ByteArray>(120)
    @Volatile private var closed = false
    private val worker = thread(name="TranslatedPCM") {
        var track: AudioTrack? = null
        var held = false
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val player = AudioTrack.Builder().setAudioAttributes(attrs)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(9600,AudioTrack.getMinBufferSize(24000,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)*2))
                .setTransferMode(AudioTrack.MODE_STREAM).build()
            track = player
            var through = 0L
            var gain = c.volume/100f
            while (!closed) {
                val part = queue.poll(70,TimeUnit.MILLISECONDS)
                if (part == null) {
                    if (held && SystemClock.elapsedRealtime() > through+300) {
                        manager.abandonAudioFocusRequest(focus)
                        held = false
                    }
                    continue
                }
                if (SystemClock.elapsedRealtime() > through && queue.isEmpty()) {
                    // Brief jitter buffer at the beginning of a phrase.
                    Thread.sleep(65)
                }
                val duck = c.prefs.getBoolean("duck",false)
                if (duck && !held) held = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                if (!duck && held) { manager.abandonAudioFocusRequest(focus); held = false }
                val target = c.volume/100f
                for (i in part.indices step 2) {
                    gain += (target-gain)*0.015f
                    val raw = (part[i].toInt() and 255) or (part[i+1].toInt() shl 8)
                    val sample = (raw*gain).roundToInt().coerceIn(-32768,32767)
                    part[i] = sample.toByte()
                    part[i+1] = (sample shr 8).toByte()
                }
                if (closed) break
                if (player.playState != AudioTrack.PLAYSTATE_PLAYING) player.play()
                through = maxOf(through,SystemClock.elapsedRealtime()) + part.size/48
                var sent = 0
                while (sent < part.size && !closed) {
                    val count = player.write(part,sent,minOf(2400,part.size-sent),AudioTrack.WRITE_BLOCKING)
                    check(count>0)
                    sent += count
                }
            }
        } catch (_: Exception) { if (!closed) failure() }
        finally {
            runCatching { track?.pause(); track?.flush() }
            track?.release()
            if (held) manager.abandonAudioFocusRequest(focus)
        }
    }
    fun play(bytes: ByteArray) {
        for (i in bytes.indices step 4800) {
            if (closed) return
            val chunk = bytes.copyOfRange(i,minOf(i+4800,bytes.size))
            if (!queue.offer(chunk)) { queue.poll(); queue.offer(chunk) }
        }
    }
    fun close() { closed = true; queue.clear(); worker.interrupt() }
}
