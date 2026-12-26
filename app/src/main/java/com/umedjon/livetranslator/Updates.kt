package com.umedjon.livetranslator

import android.app.*
import android.app.job.*
import android.content.*
import android.content.pm.PackageInstaller
import android.os.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import kotlin.concurrent.thread

enum class UpdateWindow { NONE, CHECK, OFFER, DOWNLOAD, SAVED, RETRY, MESSAGE }

object Updates {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .readTimeout(25,java.util.concurrent.TimeUnit.SECONDS).build()
    private val main = Handler(Looper.getMainLooper())
    var render: (() -> Unit)? = null
    var active: UpdateDownloadService? = null
    var available: Update? = null
    var status = ""
    var busy = false
    var foreground = false
    var window = UpdateWindow.NONE
    var background = false
    var percent = -1
    var phase = ""
    private var checking = false
    @Volatile private var serial = 0
    @Volatile private var checkCall: Call? = null
    private var initialized = false
    private var offered = 0L

    fun display(next: UpdateWindow) {
        window = next
        if (active == null && next != UpdateWindow.DOWNLOAD) background = false
        render?.invoke()
    }
    fun show(text: String) { status = text; render?.invoke() }
    fun fetch(url: String, offset: Long = 0L, call: (Call)->Unit = {}): Response {
        var next = url.toHttpUrl()
        repeat(6) { index ->
            require(trusted(next,index>0))
            val request = Request.Builder().url(next).header("Accept-Encoding","identity")
            if (offset > 0) request.header("Range","bytes=$offset-")
            val task = http.newCall(request.build())
            call(task)
            val response = task.execute()
            if (!response.isRedirect) return response
            response.use { next = requireNotNull(next.resolve(it.header("Location")!!)) }
        }
        error("Redirect limit")
    }
    fun channels(c: Context) {
        fun channel(id: String, label: String, importance: Int) =
            c.notifications.createNotificationChannel(NotificationChannel(id,label,importance))
        channel("transfer",c.tr("Загрузка обновлений","Update downloads"),NotificationManager.IMPORTANCE_LOW)
        channel("updates",c.tr("Результат загрузки","Download result"),NotificationManager.IMPORTANCE_DEFAULT)
        channel("releases",c.tr("Новые версии","New releases"),NotificationManager.IMPORTANCE_DEFAULT)
    }
    fun allowed(c: Context, channel: String) = c.notifications.areNotificationsEnabled() &&
        c.notifications.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE

    fun schedule(c: Context) {
        if (!initialized) {
            initialized = true
            channels(c)
            available = c.readUpdate(c.value("latestRelease"))
            if (c.savedUpdate == null) c.prefs.edit().remove("savedRelease").remove("savedUri").remove("savedLength").apply()
        }
        val jobs = c.getSystemService(JobScheduler::class.java)!!
        if (jobs.getPendingJob(173) == null) jobs.schedule(JobInfo.Builder(173,ComponentName(c,UpdateJob::class.java))
            .setPeriodic(6*3600000L).build())
        if ((c.prefs.getBoolean("auto",true) || c.prefs.getBoolean("alerts",false)) && due(c)) check(c,true)
    }

    fun offer(c: Context) {
        val item = available ?: return
        if (foreground && !busy && active == null && window == UpdateWindow.NONE &&
            (c.prefs.getBoolean("auto",true) || c.prefs.getBoolean("frequent",false)) && offered < item.code) {
            offered = item.code
            display(UpdateWindow.OFFER)
        }
    }
    fun fromNotice(c: Context) {
        background = false
        when {
            active != null -> display(UpdateWindow.DOWNLOAD)
            window == UpdateWindow.RETRY -> display(UpdateWindow.RETRY)
            c.savedUpdate != null && (available == null || c.savedUpdate?.hash == available?.hash) -> display(UpdateWindow.SAVED)
            available != null -> display(UpdateWindow.OFFER)
            else -> check(c)
        }
    }
    fun due(c: Context) = System.currentTimeMillis()-c.prefs.getLong("lastCheck",0L)>=86400000L
    fun cancelCheck() {
        if (!checking) return
        serial++
        checkCall?.cancel()
        checking = false
        busy = false
        status = ""
        display(UpdateWindow.NONE)
    }
    fun check(context: Context, quiet: Boolean = false, done: ()->Unit = {}) {
        if (busy || active != null || (quiet && window != UpdateWindow.NONE)) {
            if (!quiet && checking) display(UpdateWindow.CHECK)
            done()
            return
        }
        val c = context.applicationContext
        val id = ++serial
        checking = true
        busy = true
        if (!quiet) display(UpdateWindow.CHECK)
        thread(name="ReleaseCheck") {
            val result = runCatching {
                fetch(CHANNEL_FILE) { check(id == serial); checkCall = it }.use { r ->
                    if (r.code == 404) return@use null
                    require(r.isSuccessful)
                    val source = r.body!!.source()
                    require(!source.request(131073))
                    Update.parse(source.readUtf8(),c.packageName,BuildConfig.VERSION_CODE.toLong(),Build.VERSION.SDK_INT)
                }
            }
            main.post {
                if (id != serial) { done(); return@post }
                checkCall = null
                checking = false
                busy = false
                val manual = window == UpdateWindow.CHECK
                result.onSuccess { item ->
                    c.prefs.edit().putLong("lastCheck",System.currentTimeMillis())
                        .putString("latestRelease",item?.json.orEmpty()).apply()
                    available = item
                    status = if (item == null) c.tr("Нет опубликованных обновлений","No published updates")
                        else c.tr("Доступна версия","New version")+" "+item.name
                    if (item != null && !manual) announce(c,item)
                    if (manual) {
                        offered = item?.code ?: 0L
                        window = if (item == null) UpdateWindow.MESSAGE else UpdateWindow.OFFER
                    } else offer(c)
                }.onFailure {
                    if (manual) {
                        status = c.tr("Не удалось проверить обновления. Проверьте подключение к интернету.",
                            "Update check failed. Check your connection.")
                        window = UpdateWindow.MESSAGE
                    }
                }
                render?.invoke()
                done()
            }
        }
    }

    private fun announce(c: Context, item: Update) {
        if (!c.prefs.getBoolean("alerts",false) || c.prefs.getLong("notified",0)>=item.code) return
        channels(c)
        if (!allowed(c,"releases")) return
        val notice = Notification.Builder(c,"releases").setSmallIcon(R.drawable.wave)
            .setContentTitle(c.titleLive+" "+item.name)
            .setContentText(c.tr("Доступно обновление. Посмотреть изменения","Update available. View changes"))
            .setContentIntent(c.openIntent(UPDATES)).setAutoCancel(true).build()
        c.notifications.notify(40,notice)
        c.prefs.edit().putLong("notified",item.code).apply()
    }

    fun download(c: Context) {
        if (available == null || active != null || busy) return
        background = false
        busy = true
        percent = -1
        phase = c.tr("Подключение к серверу…","Connecting…")
        status = phase
        display(UpdateWindow.DOWNLOAD)
        runCatching { c.startForegroundService(Intent(c,UpdateDownloadService::class.java)) }.onFailure {
            busy = false
            status = c.tr("Не удалось запустить загрузку","Could not start download")
            display(UpdateWindow.RETRY)
        }
    }

    fun install(context: Context) {
        if (busy || active != null) return
        val c = context.applicationContext
        val info = c.savedUpdate ?: return
        busy = true
        status = c.tr("Проверка сохранённого APK…","Verifying saved APK…")
        display(UpdateWindow.NONE)
        thread(name="VerifiedInstall") {
            val result = runCatching {
                val file = UpdateFiles.snapshot(c,info)
                try { c.commitInstall(file) } finally { file.delete() }
            }
            main.post {
                busy = false
                if (result.isSuccess) {
                    c.notifications.cancel(41)
                    show(c.tr("Подтвердите установку Android","Confirm installation in Android"))
                } else {
                    c.prefs.edit().remove("savedRelease").remove("savedUri").remove("savedLength").apply()
                    if (available == null) available = info
                    status = c.tr("APK удалён, повреждён или недоступен для установки. Скачайте его повторно.",
                        "APK missing, damaged or unavailable. Download it again.")
                    display(UpdateWindow.RETRY)
                }
            }
        }
    }
    private fun Context.commitInstall(file: File) {
        val pi = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        val id = pi.createSession(params)
        try {
            pi.openSession(id).use { session ->
                session.openWrite("base.apk",0,file.length()).use { output ->
                    file.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                val mutable = if (Build.VERSION.SDK_INT>=31) PendingIntent.FLAG_MUTABLE else 0
                val callback = PendingIntent.getBroadcast(this,id,Intent(this,InstallReceiver::class.java),
                    mutable or PendingIntent.FLAG_UPDATE_CURRENT)
                session.commit(callback.intentSender)
            }
        } catch (e: Exception) { pi.abandonSession(id); throw e }
    }
}
class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if ((!prefs.getBoolean("auto",true) && !prefs.getBoolean("alerts",false)) || !Updates.due(this) || Updates.busy || Updates.active != null) return false
        Updates.check(this,true) { jobFinished(params,false) }
        return true
    }
    override fun onStopJob(params: JobParameters) = false
}
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS,-1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val launch = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (Updates.foreground) c.startActivity(launch)
                else c.notifications.notify(39,Notification.Builder(c,"updates").setSmallIcon(R.drawable.wave)
                    .setContentTitle(c.tr("Установить обновление","Install update"))
                    .setContentIntent(PendingIntent.getActivity(c,1,launch,IMMUTABLE)).setAutoCancel(true).build())
            }
            PackageInstaller.STATUS_SUCCESS -> Updates.show(c.tr("Обновлено","Updated"))
            else -> Updates.show(c.tr("Установка отменена или не выполнена","Installation cancelled or failed"))
        }
    }
}
