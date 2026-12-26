package com.umedjon.livetranslator

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.FileProvider
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ReportProvider : FileProvider()

class LiveApp : Application(), SharedPreferences.OnSharedPreferenceChangeListener {
    override fun onCreate() {
        super.onCreate()
        Diagnostics.init(this)
        prefs.registerOnSharedPreferenceChangeListener(this)
    }
    override fun onSharedPreferenceChanged(p: SharedPreferences, key: String?) {
        if (key == null || !Diagnostics.enabled && key != "diagnostics") return
        val value = when (key) {
            "diagnostics" -> { Diagnostics.enabled = p.getBoolean(key,true); return }
            "model","voice","theme","target","controls","ui" -> SafeLog.id(value(key).ifBlank { "default" })
            "speechSpeed" -> speechSpeed
            "volume" -> volume
            "echo","duck","autoSpeed","autoReset","persistent","updates_auto_check" -> p.getBoolean(key,false)
            "secret" -> "changed"
            else -> return
        }
        Diagnostics.log(Event.SETTING,"$key=$value")
    }
}

// Single consumer. Producers never wait on a file, a monitor, or the consumer.
// Leave room for UI commands when a burst of events fills the queue.
internal class LogQueue(private val capacity: Int = 512) {
    private val slots = Semaphore(capacity)
    private val ready = Semaphore(0)
    private val queue = ConcurrentLinkedQueue<() -> Unit>()
    fun offer(command: Boolean = false, task: () -> Unit): Boolean {
        if ((!command && slots.availablePermits() <= 4) || !slots.tryAcquire()) return false
        queue.offer(task)
        ready.release()
        return true
    }
    fun take(): () -> Unit {
        ready.acquireUninterruptibly()
        val task = checkNotNull(queue.poll())
        slots.release()
        return task
    }
}

internal object Diagnostics {
    @Volatile var enabled = false
    @Volatile var fault = false
        private set
    private val queue = LogQueue()
    private val lost = AtomicInteger()
    private lateinit var app: Application
    private val journal by lazy { Journal(app.noBackupFilesDir) }
    private val reports get() = File(app.cacheDir,"reports")
    private val sharing = java.util.concurrent.atomic.AtomicBoolean()
    fun init(context: Application) {
        app = context
        enabled = context.prefs.getBoolean("diagnostics",true)
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                if (enabled) runCatching { journal.append(System.currentTimeMillis(),Event.CRASH,error=error) }
            } finally { system?.uncaughtException(thread,error) }
        }
        thread(name="Diagnostics",isDaemon=true) {
            while (true) {
                val task = queue.take()
                try { task() } catch (_: Exception) { fault = true }
            }
        }
    }

    fun log(event: Event, fields: String = "", error: Throwable? = null) {
        if (!enabled) return
        val now = System.currentTimeMillis()
        if (!queue.offer {
            val count = lost.getAndSet(0)
            if (count > 0) journal.append(now,Event.LOST,"count=$count")
            journal.append(now,event,fields,error)
            fault = false
        }) lost.incrementAndGet()
    }

    fun stats(done: (LogStats?) -> Unit) {
        if (!queue.offer(true) { done(runCatching { journal.stats() }.getOrNull()) }) done(null)
    }
    fun clear(done: (Boolean) -> Unit) {
        if (!queue.offer(true) {
            done(runCatching {
                journal.clear()
                lost.set(0)
                check(!reports.exists() || reports.deleteRecursively())
                fault = false
            }.isSuccess)
        }) done(false)
    }
    fun filename() = "Live-Translator-${BuildConfig.VERSION_NAME}-" +
        LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".txt"

    // Snapshot in FIFO order, then leave slow SAF providers to a separate thread.
    fun export(destination: Uri?, done: (Result<Uri>) -> Unit) {
        fun finish(result: Result<Uri>) {
            sharing.set(false)
            result.onFailure { log(Event.IO,"export",it) }
            done(result)
        }
        if (!sharing.compareAndSet(false,true)) { done(Result.failure(IllegalStateException())); return }
        if (!queue.offer(true) {
            runCatching {
                val snapshot = journal.snapshot()
                val file = if (destination == null) {
                    check(!reports.exists() || reports.deleteRecursively())
                    check(reports.mkdirs())
                    File(reports,filename())
                } else null
                val stream = file?.outputStream()
                thread(name="Report") {
                    finish(runCatching {
                        val ru = app.ru
                        val output = stream
                            ?: requireNotNull(app.contentResolver.openOutputStream(requireNotNull(destination),"wt"))
                        output.bufferedWriter().use { writer ->
                            writer.appendLine(app.header())
                            for (bytes in snapshot) bytes.inputStream().bufferedReader().forEachLine { line ->
                                Entry.parse(line)?.let { writer.appendLine(it.render(ru)) }
                            }
                        }
                        destination ?: FileProvider.getUriForFile(app,app.packageName+".diagnostics",requireNotNull(file))
                    })
                }
            }.onFailure { finish(Result.failure(it)) }
        }) finish(Result.failure(IllegalStateException()))
    }
}

private fun Context.header(): String {
    fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    fun flag(on: Boolean) = if (on) tr("да","yes") else tr("нет","no")
    fun inspect(block: () -> String) = runCatching(block).onFailure { Diagnostics.log(Event.IO,"summary",it) }
        .getOrDefault(tr("недоступно","unavailable"))
    val readers = inspect {
        getSystemService(AccessibilityManager::class.java)!!
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .filter { it.feedbackType and AccessibilityServiceInfo.FEEDBACK_SPOKEN != 0 ||
                it.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE != 0 }
            .map { SafeLog.id(it.resolveInfo.serviceInfo.packageName) }.distinct().joinToString().ifBlank { "—" }
    }
    val tts = inspect { SafeLog.id(Settings.Secure.getString(contentResolver,Settings.Secure.TTS_DEFAULT_SYNTH).orEmpty()).ifBlank { "—" } }
    return buildString {
        appendLine("$titleLive · ${tr("Диагностика","Diagnostics")} · ${java.time.OffsetDateTime.now()}")
        appendLine("versionName=${BuildConfig.VERSION_NAME} versionCode=${BuildConfig.VERSION_CODE} applicationId=$packageName")
        appendLine("${SafeLog.id(Build.MANUFACTURER)} ${SafeLog.id(Build.MODEL)} · Android ${SafeLog.id(Build.VERSION.RELEASE)} SDK ${Build.VERSION.SDK_INT}")
        appendLine("model=${SafeLog.id(modelId)} target=${SafeLog.id(target)} voice=${if (voiceId.isEmpty()) autoVoice else SafeLog.id(voiceId)}")
        appendLine("echo=${flag(prefs.getBoolean("echo",false))} duck=${flag(prefs.getBoolean("duck",true))} autoReset=${flag(prefs.getBoolean("autoReset",true))}")
        appendLine("volume=$volume% speechSpeed=${speechSpeed}x autoSpeed=${flag(autoSpeed)} controls=${SafeLog.id(controls)} persistent=${flag(prefs.getBoolean("persistent",true))}")
        appendLine("theme=${SafeLog.id(value("theme","system"))} dark=${flag(darkMode)} ui=${SafeLog.id(value("ui")).ifEmpty { "system" }} (${if (ru) "ru" else "en"})")
        appendLine("RECORD_AUDIO=${flag(granted(Manifest.permission.RECORD_AUDIO))} POST_NOTIFICATIONS=${if (Build.VERSION.SDK_INT>=33) flag(granted(Manifest.permission.POST_NOTIFICATIONS)) else "N/A"} notifications=${flag(notifications.areNotificationsEnabled())} SYSTEM_ALERT_WINDOW=${flag(Settings.canDrawOverlays(this@header))}")
        appendLine("${tr("Скринридеры","Screen readers")} · $readers")
        appendLine("${tr("Основной синтезатор","Default TTS")} · $tts")
        appendLine("${tr("Исключено UID","Excluded UIDs")} · ${inspect { excluded(this@header).size.toString() }}")
        appendLine(tr("События по времени · длительности в мс","Events in chronological order · durations in ms"))
    }
}
