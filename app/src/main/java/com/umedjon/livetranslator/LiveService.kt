package com.umedjon.livetranslator

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*

const val START = "com.umedjon.livetranslator.START"
const val UPDATES = "com.umedjon.livetranslator.UPDATES"
const val IMMUTABLE = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
val Context.notifications get() = getSystemService(NotificationManager::class.java)!!
fun Context.openIntent(action: String = "home"): PendingIntent = PendingIntent.getActivity(this,0,
    Intent(this, MainActivity::class.java).setAction(action).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP),IMMUTABLE)
val Context.startLabel get() = tr("Запустить","Start")
val Context.pauseLabel get() = tr("Пауза","Pause")
val Context.resumeLabel get() = tr("Продолжить","Resume")
val Context.resetLabel get() = tr("Сбросить перевод","Reset translation")
val Context.stopLabel get() = tr("Полностью остановить","Stop completely")
fun Context.dp(value: Int) = (resources.displayMetrics.density*value+0.5f).toInt()

object Control {
    var live: LiveService? = null
    var state = State.STOPPED
        set(value) {
            if (value != field) Diagnostics.log(Event.STATE,"$field -> $value")
            field = value
        }
    var render: (() -> Unit)? = null
    val running get() = live != null
    fun update(c: Context, state: State) {
        this.state = state
        render?.invoke()
        if (running) live?.refresh() else idle(c)
    }
    fun notification(c: Context): Notification = with(c) {
        notifications.createNotificationChannel(NotificationChannel("session",titleLive,NotificationManager.IMPORTANCE_LOW))
        val label = describe(state)
        val n = Notification.Builder(c,"session").setSmallIcon(R.drawable.wave)
            .setContentTitle(titleLive).setContentText(label).setStyle(Notification.BigTextStyle().bigText(label))
            .setContentIntent(openIntent()).setOnlyAlertOnce(true).setOngoing(true)
        fun action(name: String, pi: PendingIntent) {
            n.addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?,name,pi).build())
        }
        fun command(cmd: String) = PendingIntent.getService(c,0,Intent(c,LiveService::class.java).setAction(cmd),IMMUTABLE)
        if (!running) action(startLabel,PendingIntent.getActivity(c,1,
            Intent(c,StartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),IMMUTABLE))
        else {
            if (live?.canReset == true) action(resetLabel,command("reset"))
            if (controls != "float" || !Settings.canDrawOverlays(c)) {
                if (state == State.PAUSED) action(resumeLabel, command("resume")) else action(pauseLabel,command("pause"))
                action(stopLabel,command("stop"))
            }
        }
        n.build()
    }
    fun idle(c: Context) {
        if (running) return
        if (c.prefs.getBoolean("persistent",true) && c.controls != "float" && c.notifications.areNotificationsEnabled())
            c.notifications.notify(19,notification(c))
        else c.notifications.cancel(19)
    }
}

// Ignore repeated capability notifications and late loss of the previous network.
internal class NetworkRecovery<T : Any> {
    private var validated: T? = null
    fun update(network: T, online: Boolean): Boolean {
        if (!online) {
            if (validated == network) validated = null
            return false
        }
        if (validated == network) return false
        validated = network
        return true
    }
}

class LiveService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var session: Session? = null
    private var tail: Session? = null
    private var tailAt = 0L
    val canReset get() = session != null || tail != null
    private var input: MediaInput? = null
    private var generation = 0
    private var bubble: LinearLayout? = null
    private val windows by lazy { getSystemService(WindowManager::class.java)!! }
    private var connectivity: ConnectivityManager? = null
    private var recovery = NetworkRecovery<Network>()
    private val changes = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (connectivity == null) return
            val online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (recovery.update(network,online)) session?.networkRestored()
        }
        override fun onLost(network: Network) {
            recovery.update(network,false)
        }
    }
    private fun watchNetwork() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        try {
            manager.registerDefaultNetworkCallback(changes,main)
            connectivity = manager
        } catch (e: RuntimeException) {
            Diagnostics.log(Event.NETWORK,"registerDefaultNetworkCallback",e)
        }
    }
    private val revocation = object : MediaProjection.Callback() {
        override fun onStop() { if (projection != null) { Diagnostics.log(Event.REVOKED,"MediaProjection.onStop"); stop() } }
    }
    private val accessObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            // Never continue using a filter that could include a newly enabled reader.
            val capture = input ?: return
            if (!capture.excludedIds.containsAll(excluded(this@LiveService))) stop()
        }
    }
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (projection == null) {
                try {
                    val consent = intent.getParcelableExtra<Intent>("consent") ?: error("Consent missing")
                    Control.live = this
                    Control.state = State.WAITING
                    Diagnostics.log(Event.FOREGROUND,"startForeground")
                    startForeground(19,Control.notification(this),ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                    val mp = getSystemService(MediaProjectionManager::class.java)!!
                        .getMediaProjection(Activity.RESULT_OK,consent) ?: error("Projection unavailable")
                    Diagnostics.log(Event.PROJECTION,"startForeground=true MediaProjection=true")
                    projection = mp
                    mp.registerCallback(revocation,main)
                    for (name in listOf(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,Settings.Secure.TTS_DEFAULT_SYNTH))
                        contentResolver.registerContentObserver(Settings.Secure.getUriFor(name),false,accessObserver)
                    watchNetwork()
                    begin()
                } catch (e: Exception) { Diagnostics.log(Event.SERVICE,"startForeground",e); stop(State.DENIED) }
            }
            "reset" -> reset()
            "pause" -> if (session != null) toggle()
            "resume" -> if (projection != null && session == null) begin()
            "stop" -> stop()
        }
        if (projection == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun begin() {
        val mp = projection ?: return
        cancelTail()
        val key = Vault.read(this)
        if (key.isEmpty()) { stop(State.KEY); return }
        val id = ++generation
        Diagnostics.log(Event.BEGIN,"generation=$id captureReuse=${input!=null}")
        fun fail(state: State) { main.post { if (id == generation) stop(state) } }
        try {
            val s = Session(this,key,{ state -> main.post { if (id == generation) Control.update(this,state) } },::fail)
            session = s
            s.start()
            if (input == null) {
                val capture = MediaInput(this,mp) {
                    main.post { if (projection === mp) stop(State.AUDIO) }
                }
                input = capture
                capture.attach(s)
                capture.start()
            } else input?.attach(s)
        } catch (e: Exception) { Diagnostics.log(Event.SERVICE,"begin",e); stop(State.AUDIO) }
    }
    private fun cancelTail(reason: String = "interrupted") {
        if (tail != null) Diagnostics.log(Event.TAIL,"tailMs=${SystemClock.elapsedRealtime()-tailAt} reason=$reason")
        tail?.close()
        tail = null
    }
    private fun silence() {
        cancelTail()
        generation++
        input?.attach(null)
        session?.close()
        session = null
    }
    fun reset() {
        Diagnostics.log(Event.RESET,"reset tail=${tail!=null}")
        if (tail != null) {
            cancelTail()
            Control.update(this,State.PAUSED)
        } else input?.reset()
    }
    fun toggle() {
        val old = session
        if (old == null) { begin(); return }
        input?.attach(null)
        generation++
        session = null
        tail = old
        tailAt = SystemClock.elapsedRealtime()
        Diagnostics.log(Event.PAUSE,"tailLimitMs=4000")
        old.pause { timeout ->
            // Runs on main. A resume, reset or stop may have retired this session already.
            if (tail === old) {
                cancelTail(if (timeout) "timeout" else "drained")
                Control.update(this,State.PAUSED)
            }
        }
        Control.update(this,State.PAUSED)
    }
    fun reconfigure() {
        if (session != null) { silence(); begin() } else refresh()
    }
    fun stop(reason: State = State.STOPPED) {
        silence()
        runCatching { connectivity?.unregisterNetworkCallback(changes) }
            .onFailure { Diagnostics.log(Event.NETWORK,"unregisterNetworkCallback",it) }
        connectivity = null
        recovery = NetworkRecovery()
        input?.close()
        input = null
        contentResolver.unregisterContentObserver(accessObserver)
        val old = projection
        projection = null
        old?.unregisterCallback(revocation)
        runCatching { old?.stop() }.onFailure { Diagnostics.log(Event.SERVICE,"projection.stop",it) }
        removeBubble()
        if (Control.live === this) Control.live = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        Control.update(this,reason)
        if (reason != State.STOPPED) Toast.makeText(this,describe(reason),Toast.LENGTH_LONG).show()
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refresh()
    }

    fun refresh() {
        if (Control.live !== this) return
        notifications.notify(19,Control.notification(this))
        if (controls == "panel" || !Settings.canDrawOverlays(this)) { removeBubble(); return }
        val colors = Palette(darkMode)
        if (bubble == null) {
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(6),dp(6),dp(6),dp(6))
                addView(TextView(this@LiveService).apply {
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setPadding(dp(4),dp(6),dp(4),dp(6))
                },LinearLayout.LayoutParams(-1,-2))
            }
            val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
            for (i in 1..3) panel.addView(Button(this).apply {
                isFocusable = true
                setOnClickListener { when (i) { 1 -> toggle(); 2 -> reset(); else -> stop() } }
                setOnLongClickListener {
                    params.gravity = if (params.gravity and Gravity.END == Gravity.END)
                        Gravity.START or Gravity.CENTER_VERTICAL else Gravity.END or Gravity.CENTER_VERTICAL
                    windows.updateViewLayout(panel,params)
                    true
                }
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host,info)
                        info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                            android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK,
                            tr("Переместить к другому краю","Move to other edge")))
                    }
                }
            },LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(3) })
            runCatching { windows.addView(panel,params); bubble = panel }.onFailure {
                Diagnostics.log(Event.SERVICE,"overlay",it)
                save("controls","panel")
                notifications.notify(19,Control.notification(this))
            }
        }
        val panel = bubble ?: return
        panel.background = surface(colors.card,20,colors.edge)
        val caption = when (Control.state) {
            State.LIVE -> tr("Активно","Live")
            State.CONNECTING -> tr("Подключение","Connecting")
            State.WAITING -> tr("Ожидание","Waiting")
            State.PAUSED -> tr("На паузе","Paused")
            State.RETRY -> tr("Повтор","Retrying")
            State.QUOTA -> tr("Лимит","Quota")
            else -> tr("Нет звука","No audio")
        }
        (panel.getChildAt(0) as TextView).apply {
            accessibilityLiveRegion = if (Control.render == null) View.ACCESSIBILITY_LIVE_REGION_POLITE
                else View.ACCESSIBILITY_LIVE_REGION_NONE
            setTextColor(if (Control.state in listOf(State.BLOCKED,State.QUOTA,State.RETRY)) colors.danger else colors.muted)
            if (text.toString() != caption) text = caption
        }
        (panel.getChildAt(1) as Button).apply {
            skin(colors.onAccent,colors.accent,true)
            text = if (session == null) resumeLabel else pauseLabel
        }
        (panel.getChildAt(2) as Button).apply {
            skin(colors.accent,colors.tint,true)
            text = tr("Сбросить","Reset")
            contentDescription = resetLabel
            visibility = if (canReset) View.VISIBLE else View.GONE
        }
        (panel.getChildAt(3) as Button).apply {
            skin(colors.danger,android.graphics.Color.TRANSPARENT,true)
            text = tr("Стоп","Stop")
            contentDescription = stopLabel
        }
    }
    private fun removeBubble() {
        bubble?.let { runCatching { windows.removeViewImmediate(it) }.onFailure { e -> Diagnostics.log(Event.SERVICE,"removeView",e) } }
        bubble = null
    }
    override fun onDestroy() {
        if (Control.live === this) stop()
        super.onDestroy()
    }
}
