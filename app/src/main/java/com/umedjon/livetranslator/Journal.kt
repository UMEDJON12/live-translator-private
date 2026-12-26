package com.umedjon.livetranslator

import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// Persist stable event IDs so the preview and exported text follow the current UI language.
internal enum class Event(val tag: String, val ru: String, val en: String, val error: Boolean = false) {
    START("MainActivity","Запуск с главного экрана","Start from home"),
    SILENT("StartActivity","Тихий запуск из уведомления","Silent notification start"),
    ACCESS("StartActivity","Запрос разрешения","Permission request"),
    RESULT("StartActivity","Результат запроса","Permission result"),
    FOREGROUND("LiveService","Запуск службы","Starting service"),
    PROJECTION("LiveService","Захват разрешён","Projection granted"),
    REVOKED("LiveService","Захват остановлен системой","System stopped capture"),
    STATE("LiveService","Состояние","State"),
    PAUSE("LiveService","Пауза, доигрывание","Paused, draining playback"),
    TAIL("LiveService","Конец доигрывания","Playback tail ended"),
    BEGIN("LiveService","Начало перевода","Translation started"),
    RESET("LiveService","Ручной сброс","Manual reset"),
    SETTING("Settings","Изменение настройки","Setting changed"),
    CONNECT("Session","Подключение","Connecting"),
    OPEN("Session","Соединение открыто","Socket opened"),
    READY("Session","Инициализация завершена","Setup complete"),
    FIRST("Session","До первого аудио","Time to first audio"),
    GAP("Session","Пауза между пакетами","Packet gap"),
    BACKLOG("Session","Очередь отправки","Send queue"),
    END("Session","Отправка конца аудио","Sending end of audio"),
    TURN("Session","Ответ завершён","Turn complete"),
    AWAY("Session","Смена соединения","Switching socket"),
    DRAIN("Session","Завершение старого соединения","Retired socket drained"),
    CLOSING("Session","Закрытие соединения","Socket closing"),
    COOLDOWN("Session","Задержка до повтора","Retry delay"),
    NETWORK("Session","Ошибка соединения","Connection failure",true),
    API("Protocol","Ошибка протокола","Protocol error",true),
    GATE("VoiceGate","Начало речи","Speech onset"),
    QUIET("VoiceGate","Конец речи","Speech ended"),
    AUTO("VoiceGate","Автосброс после цифровой тишины","Auto reset after digital silence"),
    BLOCK("Audio","Возможная блокировка захвата","Possible capture restriction"),
    INPUT("Audio","Захват медиазвука","Media capture"),
    OUTPUT("Speaker","Воспроизведение","Playback"),
    STARVED("Speaker","Опустошение буфера","Buffer underrun",true),
    REFILL("Speaker","Возобновление звука","Buffer refilled"),
    JITTER("Playout","Ожидание стартового буфера","Initial buffer wait"),
    DROPPED("Playout","Переполнение очереди","Queue overflow",true),
    TRIM("Playout","Сжатие тишины","Silence trimmed"),
    PEAK("Playout","Максимальная очередь","Peak backlog"),
    RATE("Speaker","Изменение скорости","Speed change"),
    REJECTED("Speaker","Ошибка изменения скорости","Speed change rejected",true),
    OUTPUT_GATE("OutputVoiceGate","Речь переводчика","Translator speech"),
    PREVIEW("VoicePreview","Пример голоса","Voice preview"),
    PREVIEW_ERROR("VoicePreview","Ошибка предпрослушивания","Preview error",true),
    FOCUS("Speaker","Приглушение оригинала","Audio focus"),
    AUDIO("Audio","Ошибка звука","Audio error",true),
    SERVICE("LiveService","Ошибка службы","Service error",true),
    LAUNCH("StartActivity","Ошибка запуска","Start error",true),
    UPDATE("Updates","Обновления","Updates"),
    UPDATE_ERROR("Updates","Ошибка обновления","Update error",true),
    LOST("Diagnostics","Пропущено событий","Events dropped",true),
    IO("Diagnostics","Ошибка отчёта","Report error",true),
    CRASH("Application","Необработанное исключение","Uncaught exception",true)
}

internal object SafeLog {
    private val unsafe = Regex("(?i)AIza|authorization|bearer|api[-_ ]?key|token|cookie|base64|://|@|[a-z0-9_+/=-]{32,}")
    private val identifier = Regex("[a-zA-Z0-9._ -]{1,80}")
    fun id(value: String) = if (identifier.matches(value) && !unsafe.containsMatchIn(value)) value else "[…]"
    fun fields(value: String) = if (unsafe.containsMatchIn(value) || value.any { it.code < 32 }) "[…]" else value.take(512)

    // Server/OS messages can contain JSON, request headers, local paths and arbitrary text.
    // Return only known diagnostic phrases. Never print a Throwable or a raw close reason.
    private val phrases = listOf("timeout","timed out","connection reset","connection refused","socket closed",
        "broken pipe","network is unreachable","unable to resolve host","unexpected end of stream",
        "inactivity","idle","resource_exhausted","quota","rate limit","permission_denied","invalid_argument",
        "normal closure","going away","service unavailable","internal error","cancelled","canceled",
        "invalid speed","check failed","failed requirement","consent missing","projection unavailable",
        "incomplete response","redirect limit","no space left","permission denied","closed")
    fun reason(value: String?): String {
        if (value.isNullOrBlank()) return "-"
        val short = value.take(512).lowercase(Locale.ROOT)
        return phrases.firstOrNull { it in short } ?: "[…]"
    }
    private val symbol = Regex("[a-zA-Z0-9_.$<>-]{1,220}")
    private fun symbolName(value: String) = if (symbol.matches(value) && !value.contains("AIza")) value else "?"
    fun trace(t: Throwable, crash: Boolean) = buildString {
        var cause: Throwable? = t
        repeat(if (crash) 8 else 3) {
            val error = cause ?: return@buildString
            append(" | ").append(symbolName(error.javaClass.name)).append(" ").append(reason(error.message))
            for (frame in error.stackTrace.take(if (crash) 80 else 6)) {
                append(" | at ").append(symbolName(frame.className)).append('.')
                    .append(symbolName(frame.methodName)).append(':').append(frame.lineNumber)
            }
            cause = error.cause
        }
    }.take(if (crash) 48000 else 3000)
}

internal data class Entry(val time: String, val event: Event, val detail: String) {
    fun render(ru: Boolean, preview: Boolean = false): String {
        val stamp = if (preview) time.substringAfter(' ').take(12) else time
        val label = if (ru) event.ru else event.en
        val info = if (preview) detail.substringBefore(" | at ").take(125) else detail.replace(" | ","\n    ")
        return "$stamp [${event.tag}] $label $info".trimEnd()
    }
    companion object {
        private val events = Event.entries.associateBy { it.name }
        fun parse(line: String): Entry? {
            val fields = line.split('\t',limit=3)
            if (fields.size != 3) return null
            return Entry(fields[0],events[fields[1]] ?: return null,fields[2])
        }
    }
}

internal data class LogStats(val bytes: Long, val count: Int, val errors: Int, val recent: List<Entry>)

// Only the writer and the final crash handler access these files. No audio lock is taken.
internal class Journal(dir: File, private val limit: Int = 1024*1024) {
    private val current = File(dir,"events.log")
    private val older = File(dir,"previous.log")
    private val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSXXX",Locale.US)
    private class Counts(var events: Int = 0, var errors: Int = 0) {
        fun add(e: Entry) { events++; if (e.event.error) errors++ }
    }
    private var previous = Counts()
    private var active = Counts()
    private val recent = ArrayDeque<Entry>()
    private fun remember(entry: Entry) {
        if (recent.size == 40) recent.removeFirst()
        recent.addLast(entry)
    }
    init {
        for (file in listOf(older,current)) if (file.exists()) file.forEachLine { line ->
            Entry.parse(line)?.let {
                (if (file == older) previous else active).add(it)
                remember(it)
            }
        }
    }
    @Synchronized fun append(ms: Long, event: Event, fields: String = "", error: Throwable? = null) {
        val crash = event == Event.CRASH
        val entry = Entry(format.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())),event,
            SafeLog.fields(fields) + if (error == null) "" else SafeLog.trace(error,crash))
        val bytes = "${entry.time}\t${event.name}\t${entry.detail}\n".toByteArray()
        require(bytes.size <= limit)
        if (current.length()+bytes.size > limit) {
            check(current.renameTo(older))
            previous = active
            active = Counts()
            while (recent.size > previous.events) recent.removeFirst()
        }
        FileOutputStream(current,true).use { it.write(bytes); if (crash) it.fd.sync() }
        active.add(entry)
        remember(entry)
    }
    @Synchronized fun stats() = LogStats(older.length()+current.length(),previous.events+active.events,
        previous.errors+active.errors,recent.toList().asReversed())
    @Synchronized fun snapshot() = listOf(older,current).filter { it.exists() }.map { it.readBytes() }
    @Synchronized fun clear() {
        for (file in listOf(older,current)) check(!file.exists() || file.delete())
        previous = Counts()
        active = Counts()
        recent.clear()
    }
}
