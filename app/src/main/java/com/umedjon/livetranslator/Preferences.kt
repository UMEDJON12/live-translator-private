package com.umedjon.livetranslator

import android.content.Context
import android.content.res.Resources
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

const val MODEL = "gemini-4-live-translate"
val languages = ("af ak sq am ar hy az eu be bn bg my ca zh-Hans zh-Hant hr cs da nl en et fil fi fr gl ka de el gu ha he hi hu is id it ja jv kn " +
    "kk km rw ko lo lv lt mk ms ml mr mn ne no nb fa pl pt-BR pt-PT pa ro ru sr sd si sk sl es su sw sv ta te th tr uk ur uz vi zu").split(" ")

val Context.prefs get() = getSharedPreferences("live", Context.MODE_PRIVATE)
fun Context.value(key: String, fallback: String = "") = prefs.getString(key, fallback) ?: fallback
fun Context.save(key: String, text: String) = prefs.edit().putString(key, text).apply()
val Context.ru get() = value("ui", Resources.getSystem().configuration.locales[0].language) == "ru"
fun Context.tr(russian: String, english: String) = if (ru) russian else english
val Context.titleLive get() = tr("Live Переводчик","Live Translator")
fun Context.languageName(code: String): String {
    val locale = if (ru) Locale.forLanguageTag("ru") else Locale.ENGLISH
    return Locale.forLanguageTag(code).getDisplayName(locale).replaceFirstChar { it.titlecase(locale) }
}
val Context.target get() = value("target", if (ru) "ru" else "en")
val Context.modelId get() = value("model",MODEL)
val Context.voiceId get() = value("voice")
val Context.autoVoice get() = tr("Автоопределение голоса","Automatic voice matching")
val Context.volume get() = prefs.getInt("volume",100)
internal val speechSpeeds = listOf(1f,1.25f,1.5f,1.75f,2f)
internal val Context.speechSpeed get() = prefs.getFloat("speechSpeed",1f).takeIf { it in speechSpeeds } ?: 1f
internal val Context.autoSpeed get() = prefs.getBoolean("autoSpeed",true)
val Context.controls get() = value("controls","panel")

data class Models(val items: List<String>, val selected: String) {
    fun change(old: String?, new: String?): Models {
        val id = new?.trim()?.removePrefix("models/")
        require(id == null || (id.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,199}")) &&
            (id == old || id !in items)))
        val next = items.toMutableList()
        if (old != null) next.remove(old)
        if (id != null) next.add(id)
        require(next.isNotEmpty())
        return Models(next, id ?: selected.takeIf { it in next } ?: next.first())
    }
}
val Context.models get() = Models(value("models", MODEL).split("\n"), modelId)
fun Context.store(m: Models) = prefs.edit().putString("models", m.items.joinToString("\n"))
    .putString("model", m.selected).apply()

object Vault {
    private const val alias = "live.personal.v1"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build()
        return KeyGenerator.getInstance("AES","AndroidKeyStore").run { init(spec); generateKey() }
    }
    @Synchronized fun write(c: Context, secret: String) {
        if (secret.isEmpty()) { c.prefs.edit().remove("secret").apply(); return }
        require(secret.all { it.code in 33..126 })
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key())
        c.save("secret", Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(secret.toByteArray())))
    }
    @Synchronized fun read(c: Context): String = runCatching {
        val data = Base64.getDecoder().decode(c.value("secret"))
        require(data.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,data,0,12))
        String(cipher.doFinal(data,12,data.size-12), Charsets.UTF_8)
    }.getOrDefault("")
}
