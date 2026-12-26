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
    names.filter { it.isNotEmpty() }.forEach { name -> runCatching { ids.add(pm.getPackageUid(name,0)) }.onFailure { Diagnostics.log(Event.AUDIO,"excludeUid",it) } }
    return ids
}

// Count only consecutive silent 100 ms frames with an active media source.
// Our own navigation speech can also make isMusicActive true.
internal class CaptureWarning {
    var silent = 0
        private set

    fun update(sound: Boolean, translating: Boolean, media: () -> Boolean): Boolean {
        silent = if (sound || translating || !media()) 0 else minOf(100,silent+1)
        return silent == 100
    }
}

class MediaInput(private val c: Context, projection: MediaProjection, private val failure: ()->Unit) {
    val excludedIds = excluded(c)
    private class Route(val session: Session) {
        val gate = VoiceGate { session.push(it,true) }
        val warning = CaptureWarning()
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
            if (c.prefs.getBoolean("autoReset",true)) {
                Diagnostics.log(Event.AUTO,"autoReset silenceMs>=2400")
                session.reset()
            }
        },session::push)
        val warning = token.warning.update(sound,!sound && session.translating()) {
            manager.isMusicActive && runCatching {
                manager.activePlaybackConfigurations.any { it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA }
            }.getOrDefault(false)
        }
        if (warning != token.warned) {
            Diagnostics.log(Event.BLOCK,"BLOCKED=$warning silentMs=${token.warning.silent*100L} externalMedia=$warning")
            token.warned = warning
            session.blocked(warning)
        }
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
        Diagnostics.log(Event.INPUT,"AudioRecord USAGE_MEDIA Hz=${recorder.sampleRate} bufferFrames=${recorder.bufferSizeInFrames} excludedUID=${excludedIds.size}")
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
                        if (n <= 0 && !closed) Diagnostics.log(Event.AUDIO,"read=$n")
                        check(n>0)
                        at += n
                    }
                    if (closed) break
                    accept(frame,manager,token)
                }
            } catch (e: Exception) { if (!closed) { Diagnostics.log(Event.AUDIO,"MediaOnly",e); failure() } }
        }
    }
    fun close() {
        closed = true
        runCatching { recorder.stop() }.onFailure { Diagnostics.log(Event.AUDIO,"AudioRecord.stop",it) }
        recorder.release()
    }
}

// Called only after Playout and the non-blocking write have both finished.
// A network gap is not a turn boundary, and elapsed time cannot prove a track has played.
internal class PlaybackProgress {
    private var head = 0L
    private var since = -1L

    fun padding(now: Long, played: Long, written: Long, bufferFrames: Int): Int {
        if (since < 0 || head != played) { head = played; since = now }
        val left = written - played
        if (left <= 0 || left >= bufferFrames) return 0
        // Older devices can require a full buffer both initially and after an underrun.
        if (written >= bufferFrames && now - since < 100) return 0
        return bufferFrames - left.toInt()
    }

    enum class State { BUFFERED, WAITING_FOR_TURN, DRAINED }
    fun state(waiting: Boolean, played: Long, written: Long) = when {
        played < written -> State.BUFFERED
        waiting -> State.WAITING_FOR_TURN
        else -> State.DRAINED
    }
}

class Speaker(private val c: Context, private val waiting: () -> Boolean, private val failure: () -> Unit) {
    private val manager = c.getSystemService(AudioManager::class.java)!!
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attrs).setOnAudioFocusChangeListener { Diagnostics.log(Event.FOCUS,"onAudioFocusChange=$it") }.build()
    // Serialize non-blocking writes and flush. Nothing dequeued can escape a reset.
    private val lock = Object()
    private val jitter = JitterBuffer()
    private var stream = Playout(jitter)
    private var track: AudioTrack? = null
    private val speed = PlaybackSpeed { rate ->
        val player = checkNotNull(track)
        check(player.state == AudioTrack.STATE_INITIALIZED)
        player.setPlaybackParams(PlaybackParams().setSpeed(rate).setPitch(1.0f))
    }
    private var held = false
    private var closed = false
    private var pending: ByteArray? = null
    private var offset = 0
    private var written = 0L
    private var emptySince = -1L
    private var progress = PlaybackProgress()
    private var drained: (() -> Unit)? = null
    private var playing = false
    private var lastUnderruns = 0
    private var checkAt = 0L
    private var peakMs = 0L
    private var trimmedFrames = 0L
    private var reportTrimAt = 0L
    private val outputGate = OutputVoiceGate()
    private var voiceActive = false
    private var retryFocusAt = 0L

    private fun reportTrim() {
        if (trimmedFrames > 0) Diagnostics.log(Event.TRIM,"trimmedMs=${trimmedFrames/24}")
        trimmedFrames = 0
    }

    private fun peak() {
        if (peakMs > 0) Diagnostics.log(Event.PEAK,"peakMs=$peakMs")
        peakMs = 0L
    }

    init {
        thread(name="TranslatedPCM") {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val player = AudioTrack.Builder().setAudioAttributes(attrs)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    // Streaming at 2x requires more than twice the minimum. Add one PCM16 frame.
                    .setBufferSizeInBytes(maxOf(700*48,AudioTrack.getMinBufferSize(24000,
                        AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)*2 + 2))
                    .setTransferMode(AudioTrack.MODE_STREAM).build()
                synchronized(lock) {
                    track = player
                    Diagnostics.log(Event.OUTPUT,"AudioTrack bufferSizeInFrames=${player.bufferSizeInFrames} usage=${attrs.usage} contentType=${attrs.contentType} allowedCapturePolicy=${attrs.allowedCapturePolicy} base=${c.speechSpeed} auto=${c.autoSpeed}")
                    if (Build.VERSION.SDK_INT >= 31) player.setStartThresholdInFrames(1)
                    while (!closed) {
                        val waitMs = pump(player)
                        if (waitMs > 0) lock.wait(waitMs)
                    }
                }
            } catch (e: Exception) {
                Diagnostics.log(Event.AUDIO,"TranslatedPCM",e)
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
            .onSuccess { Diagnostics.log(Event.FOCUS,"abandonAudioFocusRequest=$it") }
            .onFailure { Diagnostics.log(Event.AUDIO,"abandonAudioFocusRequest",it) }
        retryFocusAt = 0L
        held = false
    }

    private fun pump(player: AudioTrack): Long {
        val now = SystemClock.elapsedRealtime()
        val volume = c.volume
        val duck = volume > 0 && c.prefs.getBoolean("duck",true)
        val played = if (playing) player.playbackHeadPosition.toLong() and 0xffffffffL else 0L
        val active = outputGate.active(played,now,duck)
        if (active != voiceActive) {
            voiceActive = active
            Diagnostics.log(Event.OUTPUT_GATE,"active=$active enabled=$duck")
            if (!active) releaseFocus()
        }
        if (active && !held && now >= retryFocusAt) {
            val result = manager.requestAudioFocus(focus)
            Diagnostics.log(Event.FOCUS,"requestAudioFocus=$result")
            held = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            retryFocusAt = now + 250
        }
        val inTrack = (written - played).coerceAtLeast(0)
        val unwritten = pending?.let { (it.size-offset)/2 } ?: 0
        var backlogMs = (inTrack + unwritten + stream.queuedFrames) / 24
        peakMs = maxOf(peakMs,backlogMs)
        if (now >= checkAt && (playing || emptySince >= 0)) {
            checkAt = now + 100
            val underruns = try { player.underrunCount } catch (e: RuntimeException) {
                Diagnostics.log(Event.AUDIO,"getUnderrunCount",e)
                checkAt = Long.MAX_VALUE
                lastUnderruns
            }
            if (underruns > lastUnderruns) {
                stream.underrun(now)
                Diagnostics.log(Event.STARVED,"underrun=${underruns-lastUnderruns} total=$underruns backlogMs=$backlogMs targetMs=${jitter.targetMs}")
            }
            lastUnderruns = underruns
        }
        if (playing && inTrack == 0L && pending == null && stream.idle()) {
            // Stop feeding a dry track even if turnComplete is still in flight.
            // Keep the turn and ducking grace period independent from track state.
            player.pause()
            player.flush()
            playing = false
            written = 0
            progress = PlaybackProgress()
            outputGate.flushed(keepGrace = true)
            stream.drained()
            emptySince = now
            if (waiting()) {
                stream.underrun(now)
                Diagnostics.log(Event.STARVED,"empty waitingForTurn=true targetMs=${jitter.targetMs}")
            }
            peak()
        }
        // Remove excess silence before the rate controller sees the backlog.
        val trimmed = stream.trimSilence(inTrack+unwritten,speed.applied,speed.protectedFrames(now))
        if (trimmed > 0) {
            if (trimmedFrames == 0L) reportTrimAt = now+15000
            trimmedFrames += trimmed
            backlogMs = (inTrack + unwritten + stream.queuedFrames) / 24
        }
        if (trimmedFrames > 0 && (now >= reportTrimAt || !playing && stream.idle())) reportTrim()
        speed.update(now,backlogMs,c.speechSpeed,c.autoSpeed)
        if (pending == null) {
            val buffered = if (playing) speed.bufferedMs(inTrack) else null
            pending = stream.next(now,volume,buffered,speed.applied)
            offset = 0
        }
        val part = pending
        if (part == null) {
            if (!stream.idle()) return 10
            val state = progress.state(waiting(),played,written)
            if (state == PlaybackProgress.State.BUFFERED) {
                if (Build.VERSION.SDK_INT < 31) {
                    val frames = progress.padding(now,played,written,player.bufferSizeInFrames)
                    if (frames > 0) {
                        pending = ByteArray(frames*2)
                        return 0
                    }
                }
                return 5
            }
            val complete = state == PlaybackProgress.State.DRAINED
            if (complete && drained != null) {
                // This callback only posts to main. Never take the Session lock here.
                drained?.invoke()
                drained = null
                return if (voiceActive) 25 else 500
            }
            return if (voiceActive || speed.applied != 1f) 25 else 500
        }
        if (part.isEmpty()) { pending = null; return 0 }
        if (emptySince >= 0) Diagnostics.log(Event.REFILL,"gapMs=${now-emptySince} backlogMs=$backlogMs")
        emptySince = -1
        val count = player.write(part,offset,part.size-offset,AudioTrack.WRITE_NON_BLOCKING)
        if (count < 0) Diagnostics.log(Event.AUDIO,"write=$count")
        check(count >= 0)
        if (count == 0) return 5
        outputGate.written(part,offset,count,volume)
        if (!playing) { player.play(); playing = true }
        written += count/2
        offset += count
        if (offset == part.size) pending = null
        return 0
    }

    fun play(bytes: ByteArray) = synchronized(lock) {
        if (!closed) {
            val now = SystemClock.elapsedRealtime()
            val before = stream.dropped
            stream.add(bytes,now)
            peakMs = maxOf(peakMs,stream.queuedFrames / 24L)
            if (stream.dropped > before) Diagnostics.log(Event.DROPPED,"dropped=${stream.dropped-before} total=${stream.dropped}")
            lock.notifyAll()
        }
    }
    fun endPhrase() = synchronized(lock) {
        if (!closed) {
            val before = stream.dropped
            stream.add(ByteArray(0),SystemClock.elapsedRealtime())
            if (stream.dropped > before) Diagnostics.log(Event.DROPPED,"dropped=1 total=${stream.dropped}")
            peak()
            lock.notifyAll()
        }
    }
    fun active() = synchronized(lock) { playing || pending != null || !stream.idle() }
    fun wake() = synchronized(lock) { lock.notifyAll() }
    fun whenDrained(callback: () -> Unit) = synchronized(lock) {
        drained = callback
        lock.notifyAll()
    }
    private fun clear() {
        drained = null
        progress = PlaybackProgress()
        peak()
        reportTrim()
        jitter.end()
        outputGate.flushed(keepGrace = false)
        if (voiceActive) Diagnostics.log(Event.OUTPUT_GATE,"active=false reset=true")
        voiceActive = false
        stream = Playout(jitter)
        pending = null
        offset = 0
        written = 0
        emptySince = -1
        playing = false
        runCatching { track?.pause(); track?.flush() }.onFailure { Diagnostics.log(Event.AUDIO,"flush",it) }
        releaseFocus()
        lock.notifyAll()
    }
    fun reset() = synchronized(lock) {
        clear()
        if (!closed && track != null) speed.reset(c.speechSpeed,c.autoSpeed)
    }
    fun close() = synchronized(lock) { closed = true; clear() }
}
