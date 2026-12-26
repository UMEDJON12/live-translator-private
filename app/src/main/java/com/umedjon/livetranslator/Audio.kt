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
import android.os.Build
import kotlin.concurrent.thread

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

class MediaInput(private val c: Context, projection: MediaProjection, private val failure: ()->Unit) {
    val excludedIds = excluded(c)
    private class Route(val session: Session) {
        val gate = VoiceGate()
        var silent = 0
        var warned = false
    }
    @Volatile private var route: Route? = null
    @Synchronized fun attach(session: Session?) { route = session?.let { Route(it) } }
    @Synchronized fun reset() {
        val session = route?.session ?: return
        attach(session)
        session.reset()
    }
    @Synchronized private fun accept(frame: ByteArray, manager: AudioManager, token: Route?) {
        if (token == null || token !== route) return
        val session = token.session
        val sound = token.gate.accept(frame,{
            if (c.prefs.getBoolean("autoReset",true)) session.reset()
        },session::push)
        token.silent = if (sound) 0 else token.silent+1
        val warning = token.silent >= 100 && manager.isMusicActive
        if (warning != token.warned) { token.warned = warning; session.blocked(warning) }
    }
    private val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
        .addMatchingUsage(AudioAttributes.USAGE_MEDIA).apply { excludedIds.forEach { excludeUid(it) } }.build()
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
                while (!closed) {
                    val token = route
                    val frame = ByteArray(3200)
                    var at = 0
                    while (at < frame.size && !closed) {
                        val n = recorder.read(frame,at,frame.size-at,AudioRecord.READ_BLOCKING)
                        check(n>0)
                        at += n
                    }
                    if (closed) break
                    accept(frame,manager,token)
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
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs).setOnAudioFocusChangeListener { }.build()
    // Serialize non-blocking writes and flush. Nothing dequeued can escape a reset.
    private val lock = Object()
    private var stream = Playout()
    private var track: AudioTrack? = null
    private var held = false
    private var closed = false
    private var pending: ByteArray? = null
    private var offset = 0
    private var written = 0L
    private var emptySince = -1L
    private var lastWrite = 0L
    private var playing = false

    init {
        thread(name="TranslatedPCM") {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val player = AudioTrack.Builder().setAudioAttributes(attrs)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(400*48,AudioTrack.getMinBufferSize(24000,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)*2))
                    .setTransferMode(AudioTrack.MODE_STREAM).build()
                synchronized(lock) {
                    track = player
                    if (Build.VERSION.SDK_INT >= 31) player.setStartThresholdInFrames(1)
                    while (!closed) {
                        val waitMs = pump(player)
                        if (waitMs > 0) lock.wait(waitMs)
                    }
                }
            } catch (_: Exception) {
                if (synchronized(lock) { !closed }) failure()
            } finally {
                synchronized(lock) {
                    clear()
                    track?.release()
                    track = null
                }
            }
        }
    }

    private fun releaseFocus() {
        if (held) runCatching { manager.abandonAudioFocusRequest(focus) }
        held = false
    }

    private fun pump(player: AudioTrack): Long {
        val now = SystemClock.elapsedRealtime()
        val volume = c.volume
        val duck = volume > 0 && c.prefs.getBoolean("duck",true)
        if (!duck && held) releaseFocus()
        if (pending == null) {
            val buffered = if (playing && Build.VERSION.SDK_INT >= 31)
                (written - (player.playbackHeadPosition.toLong() and 0xffffffffL))/24 else null
            pending = stream.next(now,volume,buffered)
            offset = 0
        }
        val part = pending
        if (part == null) {
            if (!stream.idle()) return 10
            if (!playing) return 500
            val played = player.playbackHeadPosition.toLong() and 0xffffffffL
            if (played < written && now-lastWrite < 1000) {
                // Before API 31 the platform can require a full track to start a short phrase.
                if (Build.VERSION.SDK_INT < 31 && written < player.bufferSizeInFrames) {
                    pending = ByteArray(((player.bufferSizeInFrames-written)*2).toInt())
                    return 0
                }
                return 20
            }
            if (emptySince < 0) emptySince = now
            if (now-emptySince < 500) return 20
            releaseFocus()
            player.pause()
            player.flush()
            playing = false
            written = 0
            stream.drained()
            return 500
        }
        if (part.isEmpty()) { pending = null; return 0 }
        emptySince = -1
        if (duck && !held) held = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        val count = player.write(part,offset,part.size-offset,AudioTrack.WRITE_NON_BLOCKING)
        check(count >= 0)
        if (count == 0) return 5
        if (!playing) { player.play(); playing = true }
        lastWrite = now
        written += count/2
        offset += count
        if (offset == part.size) pending = null
        return 0
    }

    fun play(bytes: ByteArray) = synchronized(lock) {
        if (!closed) {
            val now = SystemClock.elapsedRealtime()
            for (i in bytes.indices step 4800)
                stream.add(bytes.copyOfRange(i,minOf(i+4800,bytes.size)),now)
            lock.notifyAll()
        }
    }
    fun endPhrase() = synchronized(lock) {
        if (!closed) { stream.add(ByteArray(0),SystemClock.elapsedRealtime()); lock.notifyAll() }
    }
    private fun clear() {
        stream = Playout()
        pending = null
        offset = 0
        written = 0
        emptySince = -1
        playing = false
        runCatching { track?.pause(); track?.flush() }
        releaseFocus()
        lock.notifyAll()
    }
    fun reset() = synchronized(lock) { clear() }
    fun close() = synchronized(lock) { closed = true; clear() }
}
