package com.umedjon.livetranslator

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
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
val Context.stopLabel get() = tr("Полностью остановить","Stop completely")
fun Context.dp(value: Int) = (resources.displayMetrics.density*value+0.5f).toInt()

object Control {
    var live: LiveService? = null
    var state = State.STOPPED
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
        if (!running) action(startLabel,openIntent(START))
        else if (controls != "float" || !Settings.canDrawOverlays(c)) {
            if (state == State.PAUSED) action(resumeLabel, command("resume")) else action(pauseLabel,command("pause"))
            action(stopLabel,command("stop"))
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

class LiveService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var session: Session? = null
    private var input: MediaInput? = null
    private var generation = 0
    private var bubble: LinearLayout? = null
    private val windows by lazy { getSystemService(WindowManager::class.java)!! }
    private val revocation = object : MediaProjection.Callback() {
        override fun onStop() { if (projection != null) stop() }
    }
    private val accessObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) { reconfigure() }
    }
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (projection == null) {
                try {
                    val consent = intent.getParcelableExtra<Intent>("consent") ?: error("Consent missing")
                    Control.live = this
                    Control.state = State.WAITING
                    startForeground(19,Control.notification(this),ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                    val mp = getSystemService(MediaProjectionManager::class.java)!!
                        .getMediaProjection(Activity.RESULT_OK,consent) ?: error("Projection unavailable")
                    projection = mp
                    mp.registerCallback(revocation,main)
                    for (name in listOf(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,Settings.Secure.TTS_DEFAULT_SYNTH))
                        contentResolver.registerContentObserver(Settings.Secure.getUriFor(name),false,accessObserver)
                    begin()
                } catch (_: Exception) { stop(State.DENIED) }
            }
            "pause" -> if (session != null) toggle()
            "resume" -> if (projection != null && session == null) begin()
            "stop" -> stop()
        }
        if (projection == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun begin() {
        val mp = projection ?: return
        val key = Vault.read(this)
        if (key.isEmpty()) { stop(State.KEY); return }
        val id = ++generation
        fun fail(state: State) { main.post { if (id == generation) stop(state) } }
        try {
            val s = Session(this,key,{ state -> main.post { if (id == generation) Control.update(this,state) } },::fail)
            session = s
            input = MediaInput(this,mp,s::push,s::blocked) { fail(State.AUDIO) }
            input!!.start()
            Control.update(this,State.WAITING)
        } catch (_: Exception) { stop(State.AUDIO) }
    }
    private fun silence() {
        generation++
        session?.close()
        session = null
        input?.close()
        input = null
    }
    fun toggle() {
        if (session == null) begin() else {
            silence()
            Control.update(this,State.PAUSED)
        }
    }
    fun reconfigure() {
        if (session != null) { silence(); begin() } else refresh()
    }
    fun stop(reason: State = State.STOPPED) {
        silence()
        contentResolver.unregisterContentObserver(accessObserver)
        val old = projection
        projection = null
        old?.unregisterCallback(revocation)
        runCatching { old?.stop() }
        removeBubble()
        if (Control.live === this) Control.live = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        Control.update(this,reason)
        if (reason != State.STOPPED) Toast.makeText(this,describe(reason),Toast.LENGTH_LONG).show()
        stopSelf()
    }

    fun refresh() {
        if (Control.live !== this) return
        notifications.notify(19,Control.notification(this))
        if (controls == "panel" || !Settings.canDrawOverlays(this)) { removeBubble(); return }
        if (bubble == null) {
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(0xff073732.toInt())
                setPadding(dp(4),dp(4),dp(4),dp(4))
            }
            val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
            for (i in 0..1) panel.addView(Button(this).apply {
                isAllCaps = false
                minHeight = dp(48)
                isFocusable = true
                setOnClickListener { if (i == 0) toggle() else stop() }
                setOnLongClickListener {
                    params.gravity = if (params.gravity and Gravity.END == Gravity.END)
                        Gravity.START or Gravity.CENTER_VERTICAL else Gravity.END or Gravity.CENTER_VERTICAL
                    windows.updateViewLayout(panel,params)
                    true
                }
            })
            runCatching { windows.addView(panel,params); bubble = panel }.onFailure {
                save("controls","panel")
                notifications.notify(19,Control.notification(this))
            }
        }
        (bubble?.getChildAt(0) as? Button)?.apply {
            text = if (session == null) resumeLabel else pauseLabel
            contentDescription = "$text. " + describe(Control.state)
        }
        (bubble?.getChildAt(1) as? Button)?.apply { text = tr("Стоп","Stop"); contentDescription = stopLabel }
    }
    private fun removeBubble() {
        bubble?.let { runCatching { windows.removeViewImmediate(it) } }
        bubble = null
    }
    override fun onDestroy() {
        if (Control.live === this) stop()
        super.onDestroy()
    }
}
