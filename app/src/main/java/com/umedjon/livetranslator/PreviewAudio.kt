package com.umedjon.livetranslator

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64

internal object PreviewAudio {
    const val MAX_BYTES = 48000 * 20

    fun decode(response: JSONObject): ByteArray {
        val parts = response.getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        val output = ByteArrayOutputStream()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            val blob = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data") ?: continue
            val mime = blob.optString("mimeType",blob.optString("mime_type")).lowercase().replace(" ","")
            if (!mime.startsWith("audio/")) continue
            val data = Base64.getDecoder().decode(blob.getString("data"))
            val pcm = when (mime.substringBefore(';')) {
                "audio/wav","audio/x-wav","audio/wave" -> wav(data)
                "audio/pcm","audio/l16" -> {
                    // Gemini emits little-endian PCM16 even with the L16 label.
                    for (p in mime.split(';').drop(1)) when (p.substringBefore('=')) {
                        "rate" -> require(p == "rate=24000")
                        "channels" -> require(p == "channels=1")
                    }
                    data
                }
                else -> error("format")
            }
            require(pcm.size % 2 == 0 && output.size()+pcm.size <= MAX_BYTES)
            output.write(pcm)
        }
        require(output.size() > 0)
        return output.toByteArray()
    }

    // Walk RIFF chunks (including optional metadata and odd-byte padding).
    private fun wav(data: ByteArray): ByteArray {
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(at: Int) = String(data,at,4,Charsets.US_ASCII)
        require(data.size >= 12 && tag(0) == "RIFF" && tag(8) == "WAVE")
        var at = 12
        var valid = false
        while (at <= data.size-8) {
            val length = b.getInt(at+4)
            val start = at+8
            require(length in 0..data.size-start)
            when (tag(at)) {
                "fmt " -> {
                    require(length >= 16 && b.getShort(start).toInt() == 1 &&
                        b.getShort(start+2).toInt() == 1 && b.getInt(start+4) == 24000 &&
                        b.getShort(start+14).toInt() == 16)
                    valid = true
                }
                "data" -> {
                    require(valid)
                    return data.copyOfRange(start,start+length)
                }
            }
            at = start+length+(length and 1)
        }
        error("wav")
    }
}

internal class PreviewCache(private val dir: File, private val limit: Long = 12L*1024*1024) {
    private fun file(id: String, phrase: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest("$id\u0000$phrase".toByteArray())
        return File(dir,Base64.getUrlEncoder().withoutPadding().encodeToString(hash)+".pcm")
    }

    fun read(id: String, phrase: String): ByteArray? = runCatching {
        val f = file(id,phrase)
        val length = f.length()
        if (length !in 2L..PreviewAudio.MAX_BYTES.toLong() || length % 2 != 0L) return null
        f.readBytes().also { f.setLastModified(System.currentTimeMillis()) }
    }.getOrNull()

    fun save(id: String, phrase: String, pcm: ByteArray) = synchronized(PreviewCache::class.java) {
        dir.mkdirs()
        val f = file(id,phrase)
        val tmp = File(dir,"writing.tmp")
        try {
            tmp.writeBytes(pcm)
            check(tmp.renameTo(f))
        } finally { tmp.delete() }
        var total = f.length()
        for (old in dir.listFiles().orEmpty().filter { it != f }.sortedByDescending { it.lastModified() }) {
            total += old.length()
            if (total > limit) old.delete()
        }
    }
}
