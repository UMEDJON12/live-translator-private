package com.umedjon.livetranslator

import android.content.Context

// No Firebase credentials or registration on builds without a linked project.
object ReleasePush {
    fun configure(c: Context) = Unit
    fun status(c: Context) = c.tr("Уведомление появится, когда проверка найдёт новую версию.",
        "You will be notified when a check finds a new version.")
}
