package com.umedjon.livetranslator

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.*
import okio.ByteString
import org.json.JSONObject

enum class State { STOPPED, PAUSED, WAITING, CONNECTING, LIVE, RETRY, QUOTA, BLOCKED, KEY, OPTIONS, AUDIO, DENIED }
fun Context.describe(s: State): String = when (s) {
    State.STOPPED -> tr("Остановлено","Stopped")
    State.PAUSED -> tr("На паузе. Звук не отправляется","Paused. No audio is sent")
    State.WAITING -> tr("Перевод включён. Жду медиазвук","Ready. Waiting for media audio")
    State.CONNECTING -> tr("Подключение к Gemini","Connecting to Gemini")
    State.LIVE -> tr("Перевод активен","Translation active")
    State.RETRY -> tr("Связь прервалась. Переподключение","Connection lost. Reconnecting")
    State.QUOTA -> tr("Лимит Gemini. Автоповтор после паузы","Gemini quota reached. Retrying after a delay")
    State.BLOCKED -> tr("Нет звука. Возможно, источник запретил захват или видео без звука","No sound. The source may block capture or the video may be silent")
    State.KEY -> tr("Проверьте API-ключ и доступ в Google AI Studio","Check your API key and access in Google AI Studio")
    State.OPTIONS -> tr("Gemini отклонил запрос. Проверьте модель, язык и голос","Gemini rejected the request. Check model, language and voice")
    State.AUDIO -> tr("Ошибка аудио. Повторите запуск","Audio error. Start again")
    State.DENIED -> tr("Для захвата медиазвука нужны разрешения Android","Android permissions are required to capture media")
}

fun failureKind(code: Int, reason: String): State {
    val detail = reason.lowercase()
    return when {
        code == 429 || code == 1013 || listOf("quota","resource_exhausted","rate limit","429").any { it in detail } -> State.QUOTA
        code == 409 || (code == 1008 && ("inactiv" in detail || "idle" in detail)) -> State.WAITING
        code == 401 || code == 403 || "api key" in detail || "api_key" in detail || "permission_denied" in detail -> State.KEY
        code in listOf(400,404,1003,1007,1008) || "invalid_argument" in detail -> State.OPTIONS
        else -> State.RETRY
    }
}

// Input may have ended automatically before the user presses Pause.
// Only Session writes this state. The playback thread reads waiting without taking its lock.
internal class LiveTurn {
    @Volatile var waiting = false
        private set
    private var endSent = false
    val finishing get() = endSent && waiting

    fun input() { endSent = false; waiting = true }
    fun end(): Boolean {
        if (endSent) return false
        endSent = true
        waiting = true
        return true
    }
    fun audio() { waiting = true }
    fun complete() { waiting = false }
    fun reset() { endSent = false; waiting = false }
}

// The capture thread and OkHttp callbacks serialize state changes on this object.
// A retired socket can drain its last utterance but can never send new media.
class Session(private val c: Context, private val secret: String, private val status: (State)->Unit,
              private val fatal: (State)->Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val setup = GoogleLive.setup(c.modelId,c.target,c.prefs.getBoolean("echo",false),c.voiceId)
    private var current: WebSocket? = null
    @Volatile private var draining: WebSocket? = null
    private val pending = Uplink()
    private val retry = Runnable { start() }
    private val resumeSend = Runnable { synchronized(this) { flushPending() } }
    private class Metrics(val start: Long) {
        val turn = TurnTiming()
        var open = start
        var opened = false
        var queueBucket = 0
    }
    private var metrics = Metrics(0)
    private var retired: Metrics? = null
    private var drainingSince = 0L
    private fun send(ws: WebSocket, packet: Packet): Boolean {
        val ok = ws.send(packet.text)
        if (packet.text == GoogleLive.end) Diagnostics.log(Event.END,"audioStreamEnd sent=$ok")
        if (ok) metrics.turn.sent(SystemClock.elapsedRealtime(),packet.text == GoogleLive.end,packet.preRoll)
        else Diagnostics.log(Event.NETWORK,"send=false")
        return ok
    }
    private fun queueSize(ws: WebSocket): Long {
        val size = ws.queueSize()
        val bucket = (size/16000).toInt()
        if (bucket != metrics.queueBucket)
            Diagnostics.log(Event.BACKLOG,"queueSize=$size")
        metrics.queueBucket = bucket
        return size
    }
    private fun flushPending() {
        val ws = current ?: return
        if (!ready) return
        main.removeCallbacks(resumeSend)
        if (!pending.flush(SystemClock.elapsedRealtime(),{ queueSize(ws) },{ send(ws,it) })) {
            failed(ws,State.RETRY)
        } else if (pending.size > 0) {
            // Also resume after capture goes silent or the user presses Pause.
            main.postDelayed(resumeSend,150)
        }
    }

    private val deferred = ArrayDeque<ByteArray>()
    private var ready = false
    private var closed = false
    private var failures = 0
    private var retryAt = 0L
    private var previous = State.STOPPED
    private var active = false
    private var paused = false
    private val turn = LiveTurn()
    private val speaker = Speaker(c, { turn.waiting || draining != null }) { fatal(State.AUDIO) }
    private fun show(s: State) {
        if (previous != s && !closed && !paused) { previous = s; status(s) }
    }

    @Synchronized fun start() {
        if (!closed && !paused && current == null && SystemClock.elapsedRealtime() >= retryAt) connect()
    }

    @Synchronized fun networkRestored() {
        if (closed || paused || previous != State.RETRY || current != null) return
        main.removeCallbacks(retry)
        failures = 0
        retryAt = 0
        Diagnostics.log(Event.COOLDOWN,"networkRestored=true cooldownMs=0 immediateReconnect=true")
        start()
    }

    @Synchronized fun pause(done: (Boolean) -> Unit) {
        if (closed || paused) return
        paused = true
        main.removeCallbacksAndMessages(null)
        main.postDelayed({ done(true) },4000)
        val ws = current
        if (ws != null && turn.end()) pending.add(Packet(GoogleLive.end))
        flushPending()
        if (ws == null) turn.reset()
        speaker.whenDrained { main.post { done(false) } }
    }

    @Synchronized fun reset() {
        if (closed || paused) return
        turn.reset()
        val old = current
        val retiring = draining
        current = null
        draining = null
        ready = false
        active = false
        pending.clear()
        deferred.clear()
        if (previous != State.QUOTA) main.removeCallbacksAndMessages(null)
        speaker.reset()
        old?.cancel()
        retiring?.cancel()
        // Honour quota backoff even when input restarts repeatedly.
        if (previous != State.QUOTA) {
            retryAt = 0
            failures = 0
        }
        start()
    }

    @Synchronized fun translating() = turn.finishing || draining != null || speaker.active()

    @Synchronized fun blocked(value: Boolean) {
        if (value && translating()) return
        if (value && previous in listOf(State.LIVE,State.WAITING)) show(State.BLOCKED)
        if (!value && previous == State.BLOCKED) show(if (ready && active) State.LIVE else State.WAITING)
    }

    fun push(frame: ByteArray?) = push(frame,false)
    @Synchronized fun push(frame: ByteArray?, preRoll: Boolean) {
        if (closed || paused) return
        if (current == null && frame == null && pending.size == 0) return
        if (previous == State.QUOTA && SystemClock.elapsedRealtime() < retryAt) return
        if (frame != null) turn.input() else if (!turn.end()) return
        if (frame != null && !active) {
            active = true
            if (ready) show(State.LIVE)
        }
        pending.add(Packet(frame?.let(GoogleLive::frame) ?: GoogleLive.end,preRoll))
        flushPending()
        if (current == null) start()
    }

    private fun connect() {
        main.removeCallbacks(retry)
        pending.reconnect()
        show(State.CONNECTING)
        metrics = Metrics(SystemClock.elapsedRealtime())
        Diagnostics.log(Event.CONNECT,"WebSocket")
        val ws = GoogleLive.http.newWebSocket(GoogleLive.request(secret),listener)
        current = ws
        main.postDelayed({ synchronized(this) {
            if (current === ws && !metrics.opened) {
                Diagnostics.log(Event.NETWORK,"openTimeoutMs=30000")
                failed(ws,State.RETRY)
            }
        } },30000)
    }

    private fun finishDrain() {
        val old = draining ?: return
        Diagnostics.log(Event.DRAIN,"drainingMs=${SystemClock.elapsedRealtime()-drainingSince} deferred=${deferred.size}")
        retired = null
        old.close(1000,null)
        speaker.endPhrase()
        while (deferred.isNotEmpty()) {
            val part = deferred.removeFirst()
            if (part.isEmpty()) speaker.endPhrase() else speaker.play(part)
        }
        // Keep playback open until every deferred packet is in Playout.
        draining = null
        speaker.wake()
    }

    @Synchronized private fun failed(ws: WebSocket, kind: State) {
        if (closed) return
        if (ws === draining) { finishDrain(); return }
        if (ws !== current) return
        current = null
        ready = false
        ws.cancel()
        main.removeCallbacks(resumeSend)
        active = false
        if (paused || kind != State.RETRY) pending.clear()
        if (pending.size == 0) {
            turn.reset()
            speaker.wake()
        }
        if (paused) return
        when (kind) {
            State.OPTIONS,State.KEY -> { fatal(kind); return }
            State.WAITING -> retryAt = 0L
            else -> {
                val delay = cooldown(failures++,kind == State.QUOTA)
                Diagnostics.log(Event.COOLDOWN,"kind=$kind cooldownMs=$delay attempt=$failures")
                retryAt = SystemClock.elapsedRealtime() + delay
                main.postDelayed(retry,delay)
            }
        }
        show(kind)
    }

    @Synchronized private fun receive(ws: WebSocket, text: String) {
        if (closed || (ws !== current && ws !== draining)) return
        if (paused && ws === current && !turn.waiting) return
        val now = SystemClock.elapsedRealtime()
        val clock = if (ws === current) metrics else retired ?: return
        try {
            val data = JSONObject(text)
            data.optJSONObject("error")?.let {
                val kind = failureKind(it.optInt("code"),it.toString())
                Diagnostics.log(Event.API,"code=${it.optInt("code")} kind=$kind")
                failed(ws,kind)
                return
            }
            if (ws === current && data.has("setupComplete")) {
                Diagnostics.log(Event.READY,"setupComplete ms=${now-clock.open} totalMs=${now-clock.start} pending=${pending.size}")
                ready = true
                show(if (active || pending.size > 0) State.LIVE else State.WAITING)
                flushPending()
                if (current !== ws) return
                if (!paused) main.postDelayed({ synchronized(this) { if (current === ws) failures = 0 } },90000)
            }
            GoogleLive.audio(data) {
                clock.turn.audio(now) { event, delay ->
                    val metric = if (event == Event.FIRST) "TTFA" else "jitter"
                    Diagnostics.log(event,"${metric}Ms=$delay draining=${ws === draining} queueSize=${ws.queueSize()}")
                }
                if (ws === current) turn.audio()
                if (ws === current && draining != null) {
                    if (deferred.size >= 50) finishDrain()
                    if (draining != null) deferred.addLast(it) else speaker.play(it)
                } else speaker.play(it)
            }
            if (data.optJSONObject("serverContent")?.optBoolean("turnComplete") == true) {
                clock.turn.complete()
                Diagnostics.log(Event.TURN,"turnComplete draining=${ws === draining}")
                if (ws === draining) finishDrain()
                else {
                    if (draining == null) speaker.endPhrase() else deferred.addLast(ByteArray(0))
                    turn.complete()
                    speaker.wake()
                }
            }
            if (!paused && ws === current && data.has("goAway")) {
                finishDrain()
                Diagnostics.log(Event.AWAY,"goAway")
                if (turn.end()) send(ws,Packet(GoogleLive.end))
                retired = metrics
                drainingSince = now
                draining = ws
                turn.reset()
                ready = false
                connect()
                main.postDelayed({ synchronized(this) { if (ws === draining) finishDrain() } },3500)
            }
        } catch (e: Exception) { Diagnostics.log(Event.API,"receive",e); failed(ws,State.RETRY) }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(this@Session) {
                if (webSocket === current && !closed) {
                    metrics.open = SystemClock.elapsedRealtime()
                    metrics.opened = true
                    Diagnostics.log(Event.OPEN,"onOpen ms=${metrics.open-metrics.start} HTTP=${response.code}")
                    if (!webSocket.send(setup)) {
                        Diagnostics.log(Event.NETWORK,"setup send=false")
                        failed(webSocket,State.RETRY)
                        return
                    }
                    main.postDelayed({ synchronized(this@Session) {
                        if (current === webSocket && !ready) {
                            Diagnostics.log(Event.NETWORK,"setupTimeoutMs=30000")
                            failed(webSocket,State.RETRY)
                        }
                    } },30000)
                } else webSocket.cancel()
            }
        }
        override fun onMessage(webSocket: WebSocket, text: String) = receive(webSocket,text)
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = receive(webSocket,bytes.utf8())
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Diagnostics.log(Event.CLOSING,"onClosing code=$code reason=${SafeLog.reason(reason)} kind=${failureKind(code,reason)}")
            webSocket.close(1000,null)
            failed(webSocket,failureKind(code,reason))
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            synchronized(this@Session) {
                if (!closed && (webSocket === current || webSocket === draining))
                    Diagnostics.log(Event.NETWORK,"onFailure HTTP=${response?.code ?: 0}",t)
            }
            failed(webSocket,if (response?.code == 400) State.KEY else failureKind(response?.code ?: 0,""))
        }
    }
    @Synchronized fun close() {
        closed = true
        current?.cancel()
        draining?.cancel()
        current = null
        draining = null
        pending.clear()
        deferred.clear()
        speaker.close()
        main.removeCallbacksAndMessages(null)
    }
}
