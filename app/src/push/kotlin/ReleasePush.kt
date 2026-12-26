package com.umedjon.livetranslator

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

object ReleasePush {
    private const val TOPIC = "live-translator-releases"
    private var requested: Boolean? = null
    private var connected = false
    fun configure(c: Context) {
        val enabled = c.prefs.getBoolean("alerts",false)
        if (requested == enabled) return
        requested = enabled
        connected = false
        if (!enabled && !c.prefs.getBoolean("subscribed",false)) return
        runCatching {
            val fcm = FirebaseMessaging.getInstance()
            fcm.isAutoInitEnabled = enabled
            if (enabled) c.prefs.edit().putBoolean("subscribed",true).apply()
            val task = if (enabled) fcm.subscribeToTopic(TOPIC) else fcm.unsubscribeFromTopic(TOPIC)
            task.addOnCompleteListener { result ->
                if (requested != enabled) return@addOnCompleteListener
                connected = result.isSuccessful && enabled
                if (!result.isSuccessful) requested = null
                if (result.isSuccessful && !enabled) c.prefs.edit().remove("subscribed").apply()
                Updates.render?.invoke()
            }
        }.onFailure { requested = null }
    }
    fun status(c: Context) = if (connected) c.tr("Push-уведомления подключены","Push notifications connected")
        else c.tr("Ожидание подключения к Firebase. Проверки GitHub продолжаются.",
            "Waiting for Firebase. GitHub checks continue.")
}

class ReleaseMessageService : FirebaseMessagingService() {
    override fun onMessageReceived(message: RemoteMessage) {
        if (!prefs.getBoolean("alerts",false) || message.from != "/topics/live-translator-releases") return
        val data = message.data
        val code = data["versionCode"]?.toLongOrNull() ?: return
        if (data["packageName"] != packageName || code <= BuildConfig.VERSION_CODE || code <= prefs.getLong("notified",0L)) return
        // FCM is a hint only. Download links and changelogs always come from the fixed GitHub feed.
        val done = java.util.concurrent.CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { Updates.check(applicationContext,true) { done.countDown() } }
        done.await(8,java.util.concurrent.TimeUnit.SECONDS)
    }
}
