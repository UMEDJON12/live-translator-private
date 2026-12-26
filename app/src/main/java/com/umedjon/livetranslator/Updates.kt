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

internal fun Response.validate(apk: Boolean) {
    if (!isSuccessful) throw HttpStatus(code,header("Retry-After")?.toIntOrNull() ?: 0,apk)
    require(header("Content-Encoding").let { it == null || it.equals("identity",true) })
}

internal fun Context.updateError(error: Throwable) = when (error) {
    is java.net.SocketTimeoutException -> tr("Сервер не ответил вовремя. Повторите попытку.","The server timed out. Try again.")
    is java.net.UnknownHostException -> tr("Не удалось найти сервер обновлений. Проверьте подключение.","Update server not found. Check your connection.")
    is javax.net.ssl.SSLException -> tr("Не удалось установить защищённое соединение.","Could not establish a secure connection.")
    is HttpStatus -> tr("Сервер обновлений вернул код","Update server returned HTTP")+" "+error.status
    is java.net.SocketException, is java.io.EOFException -> tr("Соединение с сервером прервано.","The server connection was interrupted.")
    else -> tr("Проверьте подключение к интернету и свободное место.","Check your internet connection and available storage.")
}

object Updates {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(30,java.util.concurrent.TimeUnit.SECONDS).readTimeout(45,java.util.concurrent.TimeUnit.SECONDS).build()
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
    var checking = false
        private set
    @Volatile private var serial = 0
    @Volatile private var checkCall: Call? = null
    private var initialized = false

    fun display(next: UpdateWindow) {
        window = next
        if (active == null && next != UpdateWindow.DOWNLOAD) background = false
        render?.invoke()
    }
    fun show(text: String) { status = text; render?.invoke() }
    fun fetch(url: String, offset: Long = 0L, probe: Boolean = false, call: (Call)->Unit = {}): Response {
        var next = url.toHttpUrl()
        repeat(6) { index ->
            require(trusted(next,index>0))
            val request = Request.Builder().url(next).header("Accept-Encoding","identity")
            request.header("Cache-Control","no-cache")
            if (probe) request.header("Range","bytes=0-0")
            else if (offset > 0) request.header("Range","bytes=$offset-")
            val task = (if (url.startsWith(STABLE)) fast else http).newCall(request.build())
            call(task)
            val start = SystemClock.elapsedRealtime()
            val response = task.execute()
            Diagnostics.log(Event.UPDATE,"HTTP=${response.code} redirect=$index offset=$offset waitMs=${SystemClock.elapsedRealtime()-start}")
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
    }
    fun allowed(c: Context, channel: String) = c.notifications.areNotificationsEnabled() &&
        c.notifications.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE

    fun schedule(c: Context, existing: Boolean) {
        if (!c.prefs.contains(AUTO_CHECK)) {
            val enabled = c.prefs.getBoolean("frequent",false) || c.prefs.getBoolean("auto",existing)
            c.prefs.edit().putBoolean(AUTO_CHECK,enabled).remove("frequent").remove("auto").apply()
        }
        if (!initialized) {
            initialized = true
            channels(c)
            if (c.notifications.getNotificationChannel("releases") != null) {
                c.notifications.cancel(40)
                c.notifications.deleteNotificationChannel("releases")
            }
            available = c.readUpdate(c.value("latestRelease"))
            if (c.savedUpdate == null) c.prefs.edit().remove("savedRelease").remove("savedUri").remove("savedLength").apply()
        }
        val jobs = c.getSystemService(JobScheduler::class.java)!!
        if (jobs.getPendingJob(173) == null) jobs.schedule(JobInfo.Builder(173,ComponentName(c,UpdateJob::class.java))
            .setPeriodic(6*3600000L).build())

    }

    fun fromNotice(c: Context) {
        if (checking && (available != null || c.savedUpdate != null)) cancelCheck()
        background = false
        when {
            active != null -> display(UpdateWindow.DOWNLOAD)
            window == UpdateWindow.RETRY -> display(UpdateWindow.RETRY)
            c.savedUpdate != null && (available == null || c.savedUpdate?.hash == available?.hash) -> display(UpdateWindow.SAVED)
            available != null -> { offeredItem = available; display(UpdateWindow.OFFER) }
            else -> check(c)
        }
    }
    fun due(c: Context) = System.currentTimeMillis()-c.prefs.getLong("lastCheck",0L)>=86400000L
    fun cancelCheck() {
        if (!checking) return
        serial++
        checkCall?.cancel()
        synchronized(checkWait) { checkWait.notifyAll() }
        checking = false
        busy = false
        status = ""
        display(UpdateWindow.NONE)
    }
    internal val visit = UpdateVisit()
    var scheduleNext: ((Long) -> Unit)? = null
    private var offeredItem: Update? = null
    val offer get() = offeredItem ?: available

    private fun present(item: Update, manual: Boolean) {
        if (!foreground || active != null || background || window !in listOf(UpdateWindow.CHECK,UpdateWindow.NONE)) return
        if (!visit.offer(item.code,manual)) return
        offeredItem = item
        Diagnostics.log(Event.UPDATE,"offer versionCode=${item.code} manual=$manual")
        display(UpdateWindow.OFFER)
    }

    fun enter(c: Context) {
        if (!c.prefs.getBoolean(AUTO_CHECK,false) || active != null || window != UpdateWindow.NONE) return
        if (visit.enter()) check(c,true)
        else cached(c)?.let { present(it,false) }
    }
    private fun cached(c: Context) = available?.takeIf {
        visit.fresh(System.currentTimeMillis(),c.prefs.getLong("lastCheck",0))
    }
    private val fast = http.newBuilder().connectTimeout(8,java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(10,java.util.concurrent.TimeUnit.SECONDS).build()

    private fun metadata(id: Int, c: Context): Update? {
        fun bind(call: Call) {
            synchronized(checkWait) {
                if (id != serial) { call.cancel(); error("Cancelled") }
                checkCall = call
            }
        }
        fun read(url: String): String? = fetch(url,call=::bind).use { r ->
            if (r.code == 404) return null
            r.validate(false)
            val source = r.body!!.source()
            require(!source.request(131073))
            source.readUtf8()
        }
        val quick = runCatching {
            read("$STABLE?check=${System.currentTimeMillis()/POLL_MS}")?.also { json ->
                validateStable(json)
            }
        }.onFailure { if (id == serial) Diagnostics.log(Event.UPDATE_ERROR,"stable",it) }.getOrNull()
        check(id == serial)
        val json = quick ?: read(CHANNEL_FILE) ?: return null
        val item = Update.parse(json,c.packageName,BuildConfig.VERSION_CODE.toLong(),Int.MAX_VALUE) ?: return null
        if (quick == null && c.savedUpdate?.hash != item.hash) {
            fetch(item.url,probe=true,call=::bind).use { r ->
                r.validate(true)
                val length = r.body!!.contentLength()
                if (r.code == 206) {
                    val range = requireNotNull(r.header("Content-Range"))
                    require(range.startsWith("bytes 0-0/") && (item.size==0L || range=="bytes 0-0/${item.size}"))
                } else require(r.code==200 && (length < 0 || item.size==0L || length==item.size))
                require(r.body!!.source().request(1))
            }
        }
        return item
    }
    private fun checked(id: Int, c: Context): Update? {
        for (attempt in 1..3) {
            try { return metadata(id,c) } catch (e: java.io.IOException) {
                if (id != serial) throw e
                val delay = retryDelay(e,attempt) ?: throw e
                Diagnostics.log(Event.UPDATE_ERROR,"metadata attempt=$attempt retryMs=$delay",e)
                synchronized(checkWait) { if (id == serial) checkWait.wait(delay) }
                check(id == serial)
            }
        }
        error("Check failed")
    }
    private val checkWait = Object()

    fun check(context: Context, quiet: Boolean = false, done: ()->Unit = {}) {
        val c = context.applicationContext
        if (active != null || busy && !checking || window != UpdateWindow.NONE) {
            if (!quiet && active != null) fromNotice(c)
            done()
            return
        }
        if (foreground) cached(c)?.let { present(it,!quiet) }
        if (!quiet && window == UpdateWindow.NONE) display(UpdateWindow.CHECK)
        if (checking) { done(); return }
        val id = ++serial
        checking = true
        busy = true
        Diagnostics.log(Event.UPDATE,"check manual=${!quiet}")
        thread(name="ReleaseCheck") {
            val result = runCatching { checked(id,c) }
                .onFailure { if (id == serial) Diagnostics.log(Event.UPDATE_ERROR,"check",it) }
            main.post {
                if (id != serial) { done(); return@post }
                checkCall = null
                checking = false
                busy = false
                val manual = window == UpdateWindow.CHECK
                result.onSuccess { candidate ->
                    val item = candidate?.takeIf { it.minSdk <= Build.VERSION.SDK_INT }
                    c.prefs.edit().putLong("lastCheck",System.currentTimeMillis())
                        .putString("latestRelease",item?.json.orEmpty()).apply()
                    available = item
                    Diagnostics.log(Event.UPDATE,"available=${item?.code ?: 0}")
                    status = when {
                        candidate != null && item == null -> c.tr("Для версии ${candidate.name} требуется Android API ${candidate.minSdk} или новее.",
                            "Version ${candidate.name} requires Android API ${candidate.minSdk} or later.")
                        item == null -> c.tr("У вас установлена версия ${BuildConfig.VERSION_NAME}. Более новая версия пока не опубликована.",
                            "Version ${BuildConfig.VERSION_NAME} is installed. No newer release is available.")
                        else -> c.tr("Доступна версия","New version")+" "+item.name
                    }
                    if (manual && item == null) window = UpdateWindow.MESSAGE
                    else if (item != null && (manual || c.prefs.getBoolean(AUTO_CHECK,false))) {
                        if (foreground) present(item,manual)
                        else if (manual) { offeredItem = item; window = UpdateWindow.OFFER }
                    }
                }.onFailure {
                    if (manual) {
                        status = c.updateError(it)
                        window = UpdateWindow.MESSAGE
                    }
                }
                render?.invoke()
                scheduleNext?.invoke(visit.interval(result.isSuccess))
                done()
            }
        }
    }
    fun download(c: Context, item: Update? = available) {
        if (checking) cancelCheck()
        if (item == null || active != null || busy) return
        available = item
        background = false
        busy = true
        percent = -1
        phase = c.tr("Подключение к серверу…","Connecting…")
        status = phase
        display(UpdateWindow.DOWNLOAD)
        runCatching { c.startForegroundService(Intent(c,UpdateDownloadService::class.java)) }.onFailure {
            Diagnostics.log(Event.UPDATE_ERROR,"startDownload",it)
            busy = false
            status = c.tr("Не удалось запустить загрузку","Could not start download")
            display(UpdateWindow.RETRY)
        }
    }

    fun install(context: Context) {
        if (checking) cancelCheck()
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
            }.onFailure { Diagnostics.log(Event.UPDATE_ERROR,"install",it) }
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
        if (!prefs.getBoolean(AUTO_CHECK,false) || !Updates.due(this) || Updates.busy || Updates.active != null) return false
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
