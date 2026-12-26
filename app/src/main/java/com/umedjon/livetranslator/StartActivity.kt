package com.umedjon.livetranslator

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.View
import android.view.WindowManager

const val OPEN_SETTINGS = "com.umedjon.livetranslator.SETTINGS"

fun Activity.handleCaptureConsent(result: Int, data: Intent?) {
    Diagnostics.log(Event.RESULT,"MediaProjection=${result == Activity.RESULT_OK && data != null}")
    if (Control.running) return
    if (result != Activity.RESULT_OK || data == null) {
        Control.update(this,State.DENIED)
        return
    }
    runCatching {
        startForegroundService(Intent(this,LiveService::class.java).setAction(START).putExtra("consent",data))
    }.onFailure { Diagnostics.log(Event.LAUNCH,"startForegroundService",it); Control.update(this,State.DENIED) }
}

// A task of its own. Keep it alive while Android owns the permission dialogs.
class StartActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        window.decorView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (Control.running) { finish(); return }
        if (state != null) return // Android will deliver the pending result to this instance.
        Diagnostics.log(Event.SILENT)
        if (Vault.read(this).isBlank()) {
            startActivity(Intent(this,MainActivity::class.java).setAction(OPEN_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            requestCapture()
        else runCatching { Diagnostics.log(Event.ACCESS,"RECORD_AUDIO"); requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),1) }
            .onFailure { Diagnostics.log(Event.LAUNCH,"RECORD_AUDIO",it); deny() }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        if (code != 1 || isFinishing) return
        Diagnostics.log(Event.RESULT,"RECORD_AUDIO=${results.firstOrNull() == PackageManager.PERMISSION_GRANTED}")
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) requestCapture() else deny()
    }

    private fun requestCapture() {
        if (Control.running) { finish(); return }
        runCatching {
            Diagnostics.log(Event.ACCESS,"MediaProjection")
            startActivityForResult(getSystemService(MediaProjectionManager::class.java)!!.createScreenCaptureIntent(),2)
        }.onFailure { Diagnostics.log(Event.LAUNCH,"MediaProjection",it); deny() }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code,result,data)
        if (code != 2 || isFinishing) return
        handleCaptureConsent(result,data)
        finish()
    }

    private fun deny() {
        if (!Control.running) Control.update(this,State.DENIED)
        finish()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0,0)
    }
}
