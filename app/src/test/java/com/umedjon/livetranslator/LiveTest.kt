package com.umedjon.livetranslator

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.Base64

class LiveTest {
    @Test fun autoHasNoFixedVoiceOrText() {
        val setup = JSONObject(GoogleLive.setup(MODEL,"ru",false,"")).getJSONObject("setup")
        assertEquals("models/gemini-4-live-translate",setup.getString("model"))
        assertFalse(setup.has("outputAudioTranscription"))
        assertFalse(setup.has("inputAudioTranscription"))
        val gen = setup.getJSONObject("generationConfig")
        assertFalse(gen.has("speechConfig"))
        assertEquals("""["AUDIO"]""",gen.getJSONArray("responseModalities").toString())
        assertFalse(gen.getJSONObject("translationConfig").getBoolean("echoTargetLanguage"))
    }
    @Test fun fixedVoiceAndEcho() {
        val gen = JSONObject(GoogleLive.setup("next","pt-BR",true,"Kore")).getJSONObject("setup").getJSONObject("generationConfig")
        assertEquals("Kore",gen.getJSONObject("speechConfig").getJSONObject("voiceConfig")
            .getJSONObject("prebuiltVoiceConfig").getString("voiceName"))
        assertTrue(gen.getJSONObject("translationConfig").getBoolean("echoTargetLanguage"))
        assertEquals("pt-BR",gen.getJSONObject("translationConfig").getString("targetLanguageCode"))
    }
    @Test fun frameRoundTrip() {
        val bytes = ByteArray(3200) { it.toByte() }
        val a = JSONObject(GoogleLive.frame(bytes)).getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000",a.getString("mimeType"))
        assertArrayEquals(bytes,Base64.getDecoder().decode(a.getString("data")))
    }
    @Test fun playerGetsOnlyPcm() {
        val packet = JSONObject("""{"serverContent":{"modelTurn":{"parts":[{"text":"x"},{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQI="}},{"inlineData":{"mimeType":"image/png","data":"AwQ="}}]}}}""")
        val list = mutableListOf<ByteArray>()
        GoogleLive.audio(packet) { list.add(it) }
        assertArrayEquals(byteArrayOf(1,2),list.single())
    }
    private val speech = ByteArray(3200) { if (it%2==0) 0 else 3 }
    private val silence = ByteArray(3200)
    private val soft = ByteArray(3200) { if (it%2==0) 7 else 0 }

    @Test fun preRollAndTailAreOrderedAndEndOnce() {
        val vad = VoiceGate()
        val sent = mutableListOf<ByteArray?>()
        fun feed(frame: ByteArray) { vad.accept(frame) { sent.add(it) } }
        repeat(50) { feed(silence) }
        feed(soft)
        assertTrue(sent.isEmpty())
        feed(speech)
        assertEquals(listOf(silence,soft,speech),sent)
        repeat(11) { feed(silence) }
        feed(speech)
        assertFalse(null in sent)
        repeat(20) { feed(silence) }
        assertEquals(28,sent.size)
        assertTrue(sent.takeLast(13).dropLast(1).all { it === silence })
        assertNull(sent.last())
    }

    @Test fun resetComesBeforeNewOnsetOnlyAfterFullGap() {
        val gate = VoiceGate()
        val events = mutableListOf<String>()
        fun feed(part: ByteArray) {
            gate.accept(part,{ events.add("reset") }) {
                events.add(when(it) { speech -> "speech"; soft -> "soft"; null -> "end"; else -> "zero" })
            }
        }
        repeat(30) { feed(silence) }
        feed(speech)
        repeat(23) { feed(silence) }
        feed(speech)
        repeat(25) { feed(soft) }
        feed(speech)
        repeat(24) { feed(silence) }
        feed(soft)
        assertFalse("reset" in events)
        feed(speech)
        feed(speech)
        assertEquals(listOf("reset","zero","soft","speech","speech"),events.takeLast(5))
        assertEquals(1,events.count { it=="reset" })
    }

    @Test fun modelCrud() {
        val add = Models(listOf(MODEL),MODEL).change(null,"models/future-4.1")
        assertEquals("future-4.1",add.selected)
        val edit = add.change(add.selected,"future-4.2")
        assertEquals(edit,Models(edit.items.joinToString("\n").split("\n"),edit.selected))
        assertEquals(MODEL,edit.change(edit.selected,null).selected)
        assertTrue(runCatching { add.change(null,MODEL) }.isFailure)
    }
    @Test fun languagesComplete() {
        assertEquals(79,languages.distinct().size)
        assertTrue(languages.containsAll(listOf("ru","zh-Hans","zh-Hant","nb","pt-PT","uz")))
    }
    @Test fun keyOnlyInGoogleHeader() {
        val r = GoogleLive.request("dummy")
        assertFalse(r.url.toString().contains("dummy"))
        assertEquals("dummy",r.header("x-goog-api-key"))
        assertTrue(runCatching { GoogleLive.request("dummy","https://example.org") }.isFailure)
    }
    @Test fun idleIsDifferentFromRejection() {
        assertEquals(State.WAITING,failureKind(1008,"Session closed due to client inactivity."))
        assertEquals(State.WAITING,failureKind(409,""))
        assertEquals(State.KEY,failureKind(1008,"API key invalid"))
        assertEquals(State.OPTIONS,failureKind(1008,"model unsupported"))
        assertEquals(State.RETRY,failureKind(503,""))
    }
    @Test fun quotaBackoff() {
        assertEquals(State.QUOTA,failureKind(429,""))
        assertEquals(State.QUOTA,failureKind(1008,"resource_exhausted"))
        assertEquals(cooldown(1,true)*2,cooldown(2,true))
        assertEquals(300000L,cooldown(50,true))
    }
    @Test fun updateHosts() {
        assertTrue(trusted((REPO+"download/v1/test.apk").toHttpUrl()))
        assertFalse(trusted("https://github.com.attacker.org/x".toHttpUrl(),true))
        assertFalse(trusted("https://github.com/other/project/releases/download/v1/x.apk".toHttpUrl()))
        assertFalse(trusted("http://release-assets.githubusercontent.com/a".toHttpUrl(),true))
        assertTrue(trusted("https://release-assets.githubusercontent.com/a".toHttpUrl(),true))
    }
}
