package com.umedjon.livetranslator

import android.app.*
import android.app.job.*
import android.content.*
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.*
import com.android.apksig.ApkVerifier
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

const val REPO = "https://github.com/UMEDJON12/live-translator-updates/releases/"
data class Update(val name: String, val code: Long, val url: String, val hash: String, val notes: String)

fun trusted(url: HttpUrl, redirect: Boolean = false): Boolean {
    if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) return false
    if (redirect && url.host in setOf("release-assets.githubusercontent.com","objects.githubusercontent.com")) return true
    return url.toString().startsWith(REPO+"download/") || url.toString() == REPO+"latest/download/update.json"
}

object Updates {
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    private val main = Handler(Looper.getMainLooper())
    var render: (() -> Unit)? = null
    var active: UpdateDownloadService? = null
    var available: Update? = null
    var status = ""
    var busy = false
    var foreground = false

    fun show(text: String) { status = text; render?.invoke() }
    fun fetch(url: String, call: (Call)->Unit = {}): Response {
        var next = url.toHttpUrl()
        repeat(6) { index ->
            require(trusted(next,index>0))
            val task = http.newCall(Request.Builder().url(next).build())
            call(task)
            val response = task.execute()
            if (!response.isRedirect) return response
            response.use { next = requireNotNull(next.resolve(it.header("Location")!!)) }
        }
        error("Redirect limit")
    }
    fun schedule(c: Context) {
        val jobs = c.getSystemService(JobScheduler::class.java)!!
        if (jobs.getPendingJob(173) == null) jobs.schedule(JobInfo.Builder(173,ComponentName(c,UpdateJob::class.java))
            .setPeriodic(6*3600000L).build())
        if (c.prefs.getBoolean("auto",true) && due(c)) check(c,true)
    }
    fun due(c: Context) = System.currentTimeMillis()-c.prefs.getLong("lastCheck",0L)>=86400000L
    fun check(context: Context, quiet: Boolean = false, done: ()->Unit = {}) {
        if (busy || active != null) { done(); return }
        val c = context.applicationContext
        busy = true
        if (!quiet) show(c.tr("Проверка…","Checking…"))
        thread {
            val result = runCatching {
                fetch(REPO+"latest/download/update.json").use { r ->
                    if (r.code == 404) return@use null
                    require(r.isSuccessful)
                    val source = r.body!!.source()
                    require(!source.request(131073))
                    val obj = JSONObject(source.readUtf8())
                    val code = obj.getLong("versionCode")
                    require(obj.getString("packageName")==c.packageName)
                    if (code <= BuildConfig.VERSION_CODE.toLong()) return@use null
                    val url = obj.getString("apkUrl")
                    require(trusted(url.toHttpUrl()) && url.endsWith(".apk"))
                    val notes = obj.optJSONObject("changelogs")?.optString(if (c.ru) "ru" else "en")
                    Update(obj.getString("versionName"),code,url,obj.getString("sha256").lowercase(),
                        notes?.takeIf { it.isNotBlank() } ?: obj.getString("changelog"))
                }
            }
            main.post {
                busy = false
                result.onSuccess { item ->
                    c.prefs.edit().putLong("lastCheck",System.currentTimeMillis()).apply()
                    available = item
                    show(if (item == null) c.tr("Нет опубликованных обновлений","No published updates")
                        else c.tr("Доступно обновление","Update available"))
                }.onFailure { if (!quiet) show(c.tr("Ошибка проверки обновлений","Update check failed")) }
                render?.invoke()
                done()
            }
        }
    }
    fun download(c: Context) {
        if (available != null && active == null && !busy) c.startForegroundService(Intent(c,UpdateDownloadService::class.java))
    }
}

class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if (!prefs.getBoolean("auto",true) || !Updates.due(this) || Updates.busy || Updates.active != null) return false
        Updates.check(this,true) { jobFinished(params,false) }
        return true
    }
    override fun onStopJob(params: JobParameters) = false
}

class UpdateDownloadService : Service() {
    private val cancelled = AtomicBoolean()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var task: Call? = null
    override fun onBind(intent: Intent?) = null
    fun cancel() { cancelled.set(true); task?.cancel() }
    private fun notice(text: String, percent: Int): Notification {
        val cancel = PendingIntent.getService(this,0,Intent(this,javaClass).setAction("cancel"),IMMUTABLE)
        return Notification.Builder(this,"updates").setContentTitle(titleLive).setSmallIcon(R.drawable.wave)
            .setContentIntent(openIntent(UPDATES)).setOnlyAlertOnce(true).setContentText(text)
            .setProgress(100,percent.coerceAtLeast(0),percent<0).setOngoing(true)
            .addAction(R.drawable.wave,tr("Отмена","Cancel"),cancel).build()
    }
    private fun progress(text: String, percent: Int = -1) {
        main.post {
            if (Updates.active === this) {
                Updates.show(text)
                notifications.notify(38,notice(text,percent))
            }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") {
            cancel()
            if (Updates.active == null) stopSelf()
            return START_NOT_STICKY
        }
        if (Updates.active != null) return START_NOT_STICKY
        notifications.createNotificationChannel(NotificationChannel("updates",tr("Обновления","Updates"),NotificationManager.IMPORTANCE_DEFAULT))
        val label = tr("Загрузка","Downloading")
        startForeground(38,notice(label,-1),ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val info = Updates.available ?: run { stopSelf(); return START_NOT_STICKY }
        Updates.active = this
        Updates.show(label)
        thread {
            val file = File(cacheDir,"upgrade.apk")
            val result = runCatching {
                val digest = MessageDigest.getInstance("SHA-256")
                Updates.fetch(info.url) { task = it; check(!cancelled.get()) }.use { r ->
                    require(r.isSuccessful)
                    val total = r.body!!.contentLength()
                    val stream = r.body!!.byteStream()
                    file.outputStream().use { out ->
                        val buffer = ByteArray(32768)
                        var length = 0L
                        var stage = 25
                        while (true) {
                            check(!cancelled.get())
                            val n = stream.read(buffer)
                            if (n<0) break
                            length += n
                            require(length<=128L*1024*1024)
                            digest.update(buffer,0,n)
                            out.write(buffer,0,n)
                            if (total>0 && stage<=100 && length*100/total>=stage) {
                                progress("$label · $stage%",stage)
                                stage += 25
                            }
                        }
                    }
                }
                progress(tr("Проверка подписи и файла","Verifying file and signature"))
                require(digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == info.hash)
                val archive = packageManager.getPackageArchiveInfo(file.path,0)!!
                require(archive.packageName==packageName && archive.longVersionCode == info.code)
                val installed = packageManager.getPackageInfo(packageName,PackageManager.GET_SIGNING_CERTIFICATES)
                val signed = ApkVerifier.Builder(file).setMinCheckedPlatformVersion(29)
                    .setMaxCheckedPlatformVersion(Build.VERSION.SDK_INT).build().verify()
                require(signed.isVerified && signed.signerCertificates.single().encoded.contentEquals(
                    installed.signingInfo!!.apkContentsSigners.single().toByteArray()))
                check(!cancelled.get())
                install(file)
            }
            file.delete()
            main.post {
                Updates.active = null
                Updates.show(when {
                    cancelled.get() -> tr("Загрузка отменена","Download cancelled")
                    result.isSuccess -> tr("Подтвердите установку Android","Confirm installation in Android")
                    else -> tr("Не удалось загрузить или проверить APK","Could not download or verify APK")
                })
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun install(file: File) {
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
                check(!cancelled.get())
                val mutable = if (Build.VERSION.SDK_INT>=31) PendingIntent.FLAG_MUTABLE else 0
                val callback = PendingIntent.getBroadcast(this,id,Intent(this,InstallReceiver::class.java),
                    mutable or PendingIntent.FLAG_UPDATE_CURRENT)
                session.commit(callback.intentSender)
            }
        } catch (e: Exception) { pi.abandonSession(id); throw e }
    }
    override fun onDestroy() { cancel(); if (Updates.active === this) Updates.active = null; super.onDestroy() }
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
