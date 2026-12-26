package com.umedjon.livetranslator

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import okhttp3.Call
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class UpdateDownloadService : Service() {
    private val cancelWait = Object()
    private val cancelled = AtomicBoolean()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var task: Call? = null
    private lateinit var info: Update
    private fun ensureActive() { if (cancelled.get()) throw IOException("Cancelled") }
    override fun onBind(intent: Intent?) = null
    fun cancel() { cancelled.set(true); task?.cancel(); synchronized(cancelWait) { cancelWait.notifyAll() } }

    private fun notice(text: String, percent: Int): Notification {
        val cancel = PendingIntent.getService(this,0,Intent(this,javaClass).setAction("cancel"),IMMUTABLE)
        val builder = Notification.Builder(this,"transfer").setContentTitle(titleLive+" "+info.name)
            .setSmallIcon(R.drawable.wave).setContentIntent(openIntent(UPDATES)).setOnlyAlertOnce(true)
            .setStyle(Notification.BigTextStyle().bigText(text)).setContentText(text)
            .setProgress(100,percent.coerceAtLeast(0),percent<0).setOngoing(true)
            .addAction(R.drawable.wave,tr("Отменить загрузку","Cancel download"),cancel)
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return builder.build()
    }
    private fun progress(phase: String, stats: TransferStats? = null) {
        val text = if (stats == null) phase else phase+"\n"+stats.describe(ru)
        main.post {
            if (Updates.active !== this || cancelled.get()) return@post
            Updates.phase = phase
            Updates.percent = stats?.percent ?: -1
            Updates.show(text)
            notifications.notify(38,notice(text,Updates.percent))
        }
    }

    private fun transfer(file: File) {
        for (attempt in 1..3) {
            ensureActive()
            try { transferOnce(file); return } catch (e: IOException) {
                if (cancelled.get()) throw e
                val delay = retryDelay(e,attempt) ?: throw e
                Diagnostics.log(Event.UPDATE_ERROR,"download attempt=$attempt retryMs=$delay",e)
                progress(tr("Связь прервана. Попытка ${attempt+1} из 3…","Connection lost. Attempt ${attempt+1} of 3…"))
                synchronized(cancelWait) { if (!cancelled.get()) cancelWait.wait(delay) }
            }
        }
    }
    private fun transferOnce(file: File) {
        if (info.size > 0 && file.length() == info.size) return
        var offset = file.length()
        if (offset > info.size || info.size == 0L) { file.delete(); offset = 0 }
        val onCall: (Call)->Unit = { task = it; ensureActive() }
        var response = Updates.fetch(info.url,offset,call=onCall)
        if (offset>0 && response.code==416) {
            response.close()
            offset = 0
            response = Updates.fetch(info.url,0,call=onCall)
        }
        response.use { r ->
            r.validate(true)
            val body = requireNotNull(r.body)
            val plan = planDownload(r.code,offset,info.size,body.contentLength(),r.header("Content-Range"))
            val label = if (plan.offset>0) tr("Докачка","Resuming download") else tr("Скачивание","Downloading")
            val start = SystemClock.elapsedRealtime()
            var last = -1000L
            var bucket = -1
            progress(label,TransferStats(plan.offset,plan.total,plan.offset,0))
            writePartial(file,body.byteStream(),plan,::ensureActive) { position ->
                val elapsed = SystemClock.elapsedRealtime()-start
                val stats = TransferStats(position,plan.total,plan.offset,elapsed)
                val next = stats.percent/25
                if (elapsed-last >= 600 || next != bucket || position == plan.total) {
                    progress(label,stats)
                    last = elapsed
                    bucket = next
                }
            }
        }
    }

    private fun runDownload() {
        val file = partial(info)
        var error = tr("Не удалось скачать обновление. Проверьте соединение.","Download failed. Check your connection.")
        val result = runCatching {
            val dir = requireNotNull(file.parentFile)
            check(dir.isDirectory || dir.mkdirs())
            dir.listFiles()?.filter { it != file && it.name.matches(Regex("[0-9a-f]{64}[.]part[.]apk")) }?.forEach { it.delete() }
            try { transfer(file) } catch (e: IllegalArgumentException) { file.delete(); throw e }
            ensureActive()
            progress(tr("Проверка файла и подписи…","Verifying file and signature…"))
            error = tr("APK не прошёл проверку. Установка заблокирована.","APK verification failed. Installation blocked.")
            try { UpdateFiles.verify(this,file,info) } catch (e: Exception) { file.delete(); throw e }
            ensureActive()
            progress(tr("Сохранение в загрузках…","Saving to Downloads…"))
            error = tr("Не удалось сохранить APK. Проверьте свободное место.","Could not save APK. Check available storage.")
            UpdateFiles.publish(this,file,info,::ensureActive)
        }
        result.onFailure {
            if (!cancelled.get()) {
                Diagnostics.log(Event.UPDATE_ERROR,"download",it)
                if (it is IOException) error = updateError(it)
            }
        }
        val stopped = cancelled.get() && result.isFailure
        if (result.isSuccess) file.delete()
        val detail = when {
            result.isSuccess -> tr("Обновление проверено и сохранено","Update verified and saved")+"\n"+UPDATE_FOLDER
            stopped && file.length() > 0 -> tr("Загрузка отменена. Неполный файл сохранён. Скачивание можно продолжить позже.",
                "Download cancelled. Partial file saved. You can resume later.")
            stopped -> tr("Загрузка отменена. Скачивание можно повторить позже.","Download cancelled. You can try again later.")
            file.length() > 0 && file.length() < info.size -> error+"\n"+tr("Неполный файл сохранён. При повторе загрузка продолжится.",
                "Partial file saved. Retry to resume.")
            else -> error
        }
        main.post {
            if (Updates.active !== this) return@post
            val notify = Updates.background || !Updates.foreground
            Updates.active = null
            Updates.busy = false
            Updates.percent = -1
            Updates.status = detail
            val hidden = Updates.background
            Updates.display(when {
                hidden -> UpdateWindow.NONE
                stopped -> UpdateWindow.MESSAGE
                result.isSuccess -> UpdateWindow.SAVED
                else -> UpdateWindow.RETRY
            })
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (notify && Updates.allowed(this,"updates")) {
                val title = when {
                    result.isSuccess -> tr("Обновление скачано. Нажмите для установки","Download complete. Tap to install")
                    stopped -> tr("Загрузка отменена","Download cancelled")
                    else -> tr("Ошибка загрузки. Повторить","Download failed. Retry")
                }
                notifications.notify(41,Notification.Builder(this,"updates").setSmallIcon(R.drawable.wave)
                    .setContentTitle(title).setContentText(detail).setStyle(Notification.BigTextStyle().bigText(detail))
                    .setContentIntent(openIntent(UPDATES)).setAutoCancel(true).build())
            }
            stopSelf()
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") {
            cancel()
            if (Updates.active == null) stopSelf()
            return START_NOT_STICKY
        }
        if (Updates.active != null) return START_NOT_STICKY
        info = Updates.available ?: run { stopSelf(); return START_NOT_STICKY }
        Updates.channels(this)
        try {
            startForeground(38,notice(Updates.phase,-1),ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: RuntimeException) {
            Diagnostics.log(Event.UPDATE_ERROR,"foreground",e)
            Updates.busy = false
            Updates.status = tr("Android не разрешил фоновую загрузку","Android blocked background download")
            Updates.display(UpdateWindow.RETRY)
            stopSelf()
            return START_NOT_STICKY
        }
        notifications.cancel(41)
        Updates.active = this
        Updates.busy = false
        Updates.render?.invoke()
        thread(name="UpdateDownload") { runDownload() }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int, fgsType: Int) { cancel(); stopSelf() }
    override fun onDestroy() {
        cancel()
        if (Updates.active === this) {
            Updates.active = null
            Updates.busy = false
            Updates.status = tr("Загрузка прервана","Download interrupted")
            Updates.display(UpdateWindow.RETRY)
        }
        super.onDestroy()
    }
}
