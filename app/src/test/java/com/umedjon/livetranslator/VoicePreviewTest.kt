package com.umedjon.livetranslator

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoicePreviewTest {
    @Test fun catalogKeepsOnlyMetadataAndFiltersGenderExactly() {
        val items = Voice.parse(JSONArray("""[
            {"id":"x","type":"prebuilt","display_name":"Ana","gender":"female","pitch":"medium",
             "accent":"British","description":"A warm narrator","sample_audio":"ignored"},
            {"id":"y","displayName":"Sunny","gender":"Male","description":null},
            {"name":"voices/Kore","accent":null},{"type":"prompted","id":"z"},{"id":null}
        ]"""))
        assertEquals(3,items.size)
        val cache = Voice.encode(items)
        assertFalse(cache.contains("ignored"))
        assertEquals(items,Voice.parse(JSONArray(cache)))
        assertEquals("x",items.single { it.matches("женский") }.id)
        assertEquals("y",items.single { it.matches("male") }.id)
        assertTrue(items.first().details(true).contains("Средний тон"))
        assertTrue(items.first().details(false).contains("Female"))
        for (q in listOf("ANa","British","narrator","FEMALE")) assertTrue(items.first().matches(q))
        assertEquals("Sunny",items[1].name)
        assertEquals(Voice("Kore"),items.last())
        assertTrue(items.last().details(false).isEmpty())
        assertEquals("Нейтральный",Voice("a",gender="neutral").details(true))
    }

    @Test fun synthesisUsesIdAndAudioOnlyAndNeverRetriesQuotaOrKey() {
        val phrase = PreviewTts.phrase("ru",false)
        for (model in listOf(PreviewTts.PRIMARY,PreviewTts.BACKUP)) {
            val json = JSONObject(PreviewTts.body(model,"Kore",phrase))
            val gen = json.getJSONObject("generationConfig")
            assertEquals("""["AUDIO"]""",gen.getJSONArray("responseModalities").toString())
            val voice = gen.getJSONObject("speechConfig").getJSONObject("voiceConfig")
            assertEquals(1,voice.length())
            assertEquals("Kore",if (model == PreviewTts.PRIMARY) voice.getString("voice")
                else voice.getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
            assertEquals(phrase,json.getJSONArray("contents").getJSONObject(0)
                .getJSONArray("parts").getJSONObject(0).getString("text"))
        }
        for (code in listOf(429,401,403,404,503)) {
            val calls = mutableListOf<String>()
            val result = runCatching {
                PreviewTts.load { model ->
                    calls.add(model)
                    if (model == PreviewTts.PRIMARY) throw GoogleLive.HttpError(code)
                    byteArrayOf(1,2)
                }
            }
            if (code == 404 || code == 503) {
                assertEquals(listOf(PreviewTts.PRIMARY,PreviewTts.BACKUP),calls)
                assertArrayEquals(byteArrayOf(1,2),result.getOrThrow())
            } else {
                assertEquals(listOf(PreviewTts.PRIMARY),calls)
                assertEquals(code,(result.exceptionOrNull() as GoogleLive.HttpError).code)
            }
        }
    }

    private fun decode(mime: String, bytes: ByteArray): ByteArray {
        val data = Base64.getEncoder().encodeToString(bytes)
        return PreviewAudio.decode(JSONObject("""{"candidates":[{"content":{"parts":[{"text":"ignored"},
            {"inlineData":{"mimeType":"$mime","data":"$data"}}]}}]}"""))
    }

    @Test fun pcmWavAndL16AreValidatedAndHeadersRemoved() {
        val pcm = byteArrayOf(1,2,3,4)
        val wav = ByteBuffer.allocate(58).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(50).put("WAVEJUNK".toByteArray())
            putInt(1).put(17.toByte()).put(0.toByte())
            put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            putInt(24000).putInt(48000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(4).put(pcm)
        }.array()
        assertArrayEquals(pcm,decode("audio/wav",wav))
        assertArrayEquals(pcm,decode("audio/L16;codec=pcm;rate=24000",pcm))
        assertArrayEquals(pcm,decode("audio/pcm",pcm))
        assertTrue(runCatching { decode("audio/pcm;rate=240000",pcm) }.isFailure)
        assertTrue(runCatching { decode("audio/pcm",pcm.copyOf(3)) }.isFailure)
        assertTrue(runCatching { decode("audio/wav",wav.copyOf(57)) }.isFailure)
        wav[32] = 2
        assertTrue(runCatching { decode("audio/wav",wav) }.isFailure)
    }

    @Test fun cacheSeparatesLanguagesAndEvictsOlderAudio() {
        val dir = Files.createTempDirectory("preview").toFile()
        try {
            val cache = PreviewCache(dir,6)
            val pcm = byteArrayOf(1,2,3,4)
            cache.save("x","hello",pcm)
            assertArrayEquals(pcm,cache.read("x","hello"))
            assertNull(cache.read("x","привет"))
            cache.save("x","привет",pcm)
            assertNull(cache.read("x","hello"))
            assertNull(cache.read("y","привет"))
            assertArrayEquals(pcm,cache.read("x","привет"))
            assertEquals(4L,dir.listFiles()!!.sumOf { it.length() })
        } finally { dir.deleteRecursively() }
    }
}
