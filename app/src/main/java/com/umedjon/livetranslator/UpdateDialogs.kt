package com.umedjon.livetranslator

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.View
import android.widget.*

class UpdateDialogs(private val a: MainActivity) {
    private val handler = Handler(Looper.getMainLooper())
    private var shown = UpdateWindow.NONE
    private var dialog: AlertDialog? = null
    private var bar: ProgressBar? = null
    private var stats: TextView? = null
    private var stage: TextView? = null
    private var wantsBackground = false
    private var lastPhase = ""
    private var lastQuarter = 0
    private val later get() = a.tr("Позже","Later")
    private val cancel get() = a.tr("Отмена","Cancel")
    private val install get() = a.tr("Установить","Install")

    fun description(info: Update): String = with(a) {
        val version = tr("Новая версия","New version")+" "+info.name
        val size = if (info.size>0) " · "+sizeText(info.size,ru) else ""
        val notes = if (ru) info.ruNotes else info.enNotes
        "$version$size\n\n"+tr("Что нового","What's new")+"\n"+notes
    }
    private val poll = object : Runnable {
        override fun run() {
            if (Updates.foreground && a.prefs.getBoolean("frequent",false)) {
                if (Updates.window == UpdateWindow.NONE && Updates.active == null && !Updates.busy)
                    Updates.check(a,true)
                handler.postDelayed(this,60000)
            }
        }
    }
    fun polling() { handler.removeCallbacks(poll); poll.run() }
    fun resume() {
        if (wantsBackground && canHide()) hideTransfer()
        else if (wantsBackground) wantsBackground = false
        if (Updates.active == null && Updates.window != UpdateWindow.DOWNLOAD) Updates.background = false
        ReleasePush.configure(a.applicationContext)
        Updates.offer(a)
        polling()
    }
    fun pause() { handler.removeCallbacks(poll) }
    fun destroy() { handler.removeCallbacksAndMessages(null); clear() }
    private fun clear() {
        dialog?.dismiss()
        dialog = null
        bar = null
        stats = null
        stage = null
        lastPhase = ""
        lastQuarter = 0
        shown = UpdateWindow.NONE
    }
    private fun close() { Updates.display(UpdateWindow.NONE) }
    private fun canHide() = Updates.allowed(a,"transfer") && Updates.allowed(a,"updates")
    private fun hideTransfer() {
        wantsBackground = false
        if (Updates.active == null) return
        Updates.background = true
        close()
        Toast.makeText(a,a.tr("Загрузка продолжается в фоне","Downloading in background"),Toast.LENGTH_SHORT).show()
    }
    fun notificationSettings() {
        a.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE,a.packageName))
    }
    fun ensureNotifications(background: Boolean) {
        if (if (background) canHide() else Updates.allowed(a,"releases")) {
            if (background) hideTransfer()
            return
        }
        wantsBackground = background
        if (Build.VERSION.SDK_INT>=33 && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),5)
        } else {
            AlertDialog.Builder(a).setTitle(a.tr("Разрешите уведомления","Allow notifications"))
                .setMessage(a.tr("Включите уведомления о загрузке и обновлениях в настройках Android.",
                    "Enable download and update notifications in Android settings."))
                .setPositiveButton(a.tr("Настройки","Settings")) { _,_ -> notificationSettings() }
                .setNegativeButton(cancel) { _,_ -> wantsBackground = false }.show()
        }
    }
    fun permissionsResult() {
        if (wantsBackground && canHide()) hideTransfer()
        else if (wantsBackground) Toast.makeText(a,a.tr("Загрузка продолжается в окне приложения",
            "Download continues in the app"),Toast.LENGTH_LONG).show()
        wantsBackground = false
        Updates.render?.invoke()
    }
    fun alertsChanged() { ReleasePush.configure(a.applicationContext); Updates.render?.invoke() }
    fun alertsStatus(): String = with(a) {
        when {
            !prefs.getBoolean("alerts",false) -> tr("Уведомления о новых версиях выключены","New version notifications off")
            !Updates.allowed(a,"releases") -> tr("Уведомления отключены в Android","Notifications disabled in Android")
            else -> ReleasePush.status(a)
        }
    }
    private fun beginInstall() {
        close()
        if (a.packageManager.canRequestPackageInstalls()) Updates.install(a)
        else a.startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+a.packageName)),4)
    }
    private fun showDownload(builder: AlertDialog.Builder) = with(a) {
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22),dp(12),dp(22),dp(8))
        }
        fun label() = TextView(a).apply {
            textSize = 17f
            setTextColor(Color.DKGRAY)
            setPadding(0,dp(6),0,dp(6))
            root.addView(this)
        }
        stage = label().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        bar = ProgressBar(a,null,android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            root.addView(this,LinearLayout.LayoutParams(-1,dp(24)))
        }
        stats = label()
        fun action(name: String, run: ()->Unit) {
            root.addView(Button(a).apply {
                text = name
                isAllCaps = false
                minHeight = dp(52)
                setOnClickListener { run() }
            },LinearLayout.LayoutParams(-1,-2))
        }
        action(tr("Продолжить загрузку в фоне","Continue in background")) { ensureNotifications(true) }
        action(tr("Отменить загрузку","Cancel download")) { Updates.active?.cancel() }
        builder.setTitle(tr("Скачивание версии","Downloading version")+" "+Updates.available?.name.orEmpty())
            .setView(ScrollView(a).apply { addView(root) })
            .setOnCancelListener { Updates.active?.cancel() }
    }
    private fun updateProgress() {
        val percent = Updates.percent
        bar?.apply {
            isIndeterminate = percent < 0
            if (percent>=0 && progress != percent) progress = percent
        }
        val detail = Updates.status.substringAfter('\n',"")
        stats?.let { if (it.text.toString() != detail) it.text = detail }
        val quarter = percent.coerceAtLeast(0)/25
        if (lastPhase != Updates.phase || quarter != lastQuarter) {
            lastPhase = Updates.phase
            lastQuarter = quarter
            stage?.text = lastPhase + if (quarter>0) " · ${quarter*25}%" else ""
        }
    }
    fun refresh() = with(a) {
        if (isFinishing || isDestroyed || !Updates.foreground) return@with
        val next = if (Updates.background) UpdateWindow.NONE else Updates.window
        if (shown == next && dialog?.isShowing == true) {
            if (next == UpdateWindow.DOWNLOAD) updateProgress()
            return@with
        }
        clear()
        if (next == UpdateWindow.NONE) return@with
        val builder = AlertDialog.Builder(a).setTitle(tr("Обновления приложения","App updates"))
            .setOnCancelListener { close() }
        when (next) {
            UpdateWindow.CHECK -> builder.setMessage(tr("Проверяем наличие новой версии…","Checking for updates…"))
                .setNegativeButton(cancel) { _,_ -> Updates.cancelCheck() }.setOnCancelListener { Updates.cancelCheck() }
            UpdateWindow.OFFER -> {
                val info = Updates.available ?: return@with
                val saved = savedUpdate?.hash == info.hash
                val action = when {
                    saved -> tr("Установить скачанное","Install saved APK")
                    partial(info).length()>0 -> tr("Продолжить скачивание","Resume download")
                    else -> tr("Скачать обновление","Download update")
                }
                builder.setTitle(tr("Доступно обновление","Update available")).setMessage(description(info))
                    .setPositiveButton(action) { _,_ -> if (saved) beginInstall() else Updates.download(a) }
                    .setNegativeButton(later) { _,_ -> close() }
            }
            UpdateWindow.DOWNLOAD -> showDownload(builder)
            UpdateWindow.SAVED -> {
                val info = savedUpdate ?: return@with
                builder.setTitle(tr("Обновление скачано","Update downloaded"))
                    .setMessage(description(info)+"\n\n"+tr("Файл проверен","Verified file")+"\n"+UPDATE_FOLDER)
                    .setPositiveButton(install) { _,_ -> beginInstall() }
                    .setNegativeButton(later) { _,_ -> close() }
            }
            UpdateWindow.RETRY -> builder.setTitle(tr("Не удалось завершить обновление","Update failed"))
                .setMessage(Updates.status).setPositiveButton(tr("Повторить","Retry")) { _,_ -> Updates.download(a) }
                .setNegativeButton(cancel) { _,_ -> close() }
            UpdateWindow.MESSAGE -> builder.setMessage(Updates.status).setPositiveButton(android.R.string.ok) { _,_ -> close() }
            UpdateWindow.NONE -> return@with
        }
        shown = next
        dialog = builder.show().apply { setCanceledOnTouchOutside(false) }
        if (next == UpdateWindow.DOWNLOAD) updateProgress()
    }
}
