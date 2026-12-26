package com.umedjon.livetranslator

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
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

    private val poll = Runnable {
        if (Updates.foreground && a.prefs.getBoolean(AUTO_CHECK,false)) {
            if (Updates.window == UpdateWindow.NONE && Updates.active == null && !Updates.busy)
                Updates.check(a,true)
            schedule(POLL_MS)
        }
    }
    private fun schedule(delay: Long) {
        handler.removeCallbacks(poll)
        if (Updates.foreground && a.prefs.getBoolean(AUTO_CHECK,false)) handler.postDelayed(poll,delay)
    }
    fun automaticChanged() {
        Updates.visit.leave(false)
        Updates.enter(a)
        schedule(POLL_MS)
    }
    fun resume() {
        if (wantsBackground && canHide()) hideTransfer()
        else if (wantsBackground) wantsBackground = false
        if (Updates.active == null && Updates.window != UpdateWindow.DOWNLOAD) Updates.background = false
        Updates.scheduleNext = ::schedule
        schedule(POLL_MS)
        if (Updates.active != null || Updates.window != UpdateWindow.NONE || Updates.busy && !Updates.checking)
            Updates.visit.enter()
        else Updates.enter(a)
    }
    fun pause() { handler.removeCallbacks(poll); Updates.scheduleNext = null }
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
    private fun ensureNotifications() {
        if (canHide()) {
            hideTransfer()
            return
        }
        wantsBackground = true
        if (Build.VERSION.SDK_INT>=33 && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) {
            Diagnostics.log(Event.ACCESS,"POST_NOTIFICATIONS")
            a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),5)
        } else {
            AlertDialog.Builder(a).setTitle(a.tr("Разрешите уведомления","Allow notifications"))
                .setMessage(a.tr("Включите уведомления о ходе и результате загрузки в настройках Android.",
                    "Enable download progress and result notifications in Android settings."))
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
    fun installSaved() {
        if (a.savedUpdate == null) {
            close()
            missingUpdate()
            return
        }
        beginInstall()
    }
    private fun missingUpdate() {
        AlertDialog.Builder(a).setTitle(a.tr("Обновления приложения","App updates"))
            .setMessage(a.tr("Скачанного обновления пока нет. Нажмите «Проверить обновления».",
                "No update downloaded yet. Select Check for updates."))
            .setPositiveButton(android.R.string.ok,null).show()
    }
    private fun beginInstall() {
        if (Updates.checking) Updates.cancelCheck()
        close()
        if (a.packageManager.canRequestPackageInstalls()) Updates.install(a)
        else AlertDialog.Builder(a).setTitle(a.tr("Разрешить установку обновления","Allow update installation"))
            .setMessage(a.tr("APK сохранён в $UPDATE_FOLDER. Разрешите приложению устанавливать обновления. После возвращения откроется системное окно установки.",
                "APK saved in $UPDATE_FOLDER. Allow this app to install updates. The system installer will open when you return."))
            .setPositiveButton(a.tr("Открыть настройки","Open settings")) { _,_ ->
                runCatching {
                    a.startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+a.packageName)),4)
                }.onFailure {
                    Diagnostics.log(Event.UPDATE_ERROR,"installPermission",it)
                    Toast.makeText(a,a.tr("Не удалось открыть настройки","Could not open settings"),Toast.LENGTH_LONG).show()
                }
            }.setNegativeButton(later,null).show()
    }
    private fun showDownload(builder: AlertDialog.Builder) = with(a) {
        val colors = Palette(darkMode)
        val root = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22),dp(12),dp(22),dp(8))
        }
        fun label() = TextView(a).apply {
            textSize = 17f
            setTextColor(colors.ink)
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
                skin(colors.accent,colors.tint,true)
                setOnClickListener { run() }
            },LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(6) })
        }
        action(tr("Продолжить загрузку в фоне","Continue in background")) { ensureNotifications() }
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
        if (Updates.window == UpdateWindow.SAVED && !Updates.background) {
            if (shown == UpdateWindow.SAVED) return@with
            clear()
            shown = UpdateWindow.SAVED
            installSaved()
            return@with
        }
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
                val info = Updates.offer ?: return@with
                val saved = savedUpdate?.let { it.hash == info.hash && it.code == info.code } == true
                val action = when {
                    saved -> tr("Установить скачанное","Install saved APK")
                    partial(info).length()>0 -> tr("Продолжить скачивание","Resume download")
                    else -> tr("Скачать обновление","Download update") + if (info.size>0) " (${sizeText(info.size,ru)})" else ""
                }
                builder.setTitle(tr("Доступна новая версия","New version available")+" · "+info.name)
                    .setMessage(if (ru) info.ruNotes else info.enNotes)
                    .setPositiveButton(action) { _,_ -> if (saved) installSaved() else Updates.download(a,info) }
                    .setNegativeButton(later) { _,_ -> close() }
            }
            UpdateWindow.DOWNLOAD -> showDownload(builder)
            UpdateWindow.SAVED -> return@with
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
