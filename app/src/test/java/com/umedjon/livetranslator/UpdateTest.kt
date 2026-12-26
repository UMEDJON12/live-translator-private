package com.umedjon.livetranslator

import java.io.File
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpdateTest {
    private val pkg = "com.umedjon.livetranslator"
    private val hash = "ab".repeat(32)
    private fun spec() = JSONObject().put("packageName",pkg).put("versionName","1.2.3").put("versionCode",5)
        .put("apkUrl",REPO+"download/v1.2.3/Live-Translator-1.2.3.apk").put("sha256",hash)
        .put("changelog","fallback").put("changelogs",JSONObject().put("ru","новое").put("en","new"))
        .put("size",400L)
    private fun parse(obj: JSONObject) = Update.parse(obj.toString(),pkg,2,29)

    @Test fun currentAndUnsupportedVersionsAreIgnored() {
        assertNull(parse(spec().put("versionCode",2)))
        assertNull(parse(spec().put("versionCode",1)))
        assertNull(parse(spec().put("minSdk",30)))
    }
    @Test fun localizedDescriptionAndSize() {
        val item = parse(spec())!!
        assertEquals(400L,item.size)
        assertEquals("новое",item.ruNotes)
        assertEquals("new",item.enNotes)
        assertEquals("Live-Translator-1.2.3.apk",item.filename)
        assertEquals("fallback",parse(spec().put("changelogs",JSONObject()))!!.ruNotes)
    }
    @Test fun rejectMismatches() {
        for ((field,value) in listOf("apkUrl" to "https://github.com/other/releases/download/v1/test.apk",
            "apkUrl" to REPO+"download/v1/test.apk","versionName" to "../../malicious",
            "sha256" to "xyz", "packageName" to "other", "size" to MAX_APK+1))
            assertTrue(field,runCatching { parse(spec().put(field,value)) }.isFailure)
    }
    @Test fun oldManifestWithoutSizeUsesContentLength() {
        val o = spec().apply { remove("size") }
        assertEquals(0L,parse(o)!!.size)
        assertEquals(DownloadPlan(0,300),planDownload(200,0,0,300,null))
    }
    @Test fun rangeBoundsCheckedBeforeAppend() {
        assertEquals(DownloadPlan(100,500),planDownload(206,100,500,400,"bytes 100-499/500"))
        for (bad in listOf("bytes 0-399/500","bytes 100-500/501","bytes 100-400/500","",null))
            assertTrue(runCatching { planDownload(206,100,500,400,bad) }.isFailure)
        assertTrue(runCatching { planDownload(200,0,500,100,null) }.isFailure)
        assertTrue(runCatching { planDownload(200,0,0,MAX_APK+1,null) }.isFailure)
    }
    private fun partial(test: (File)->Unit) {
        val f = File.createTempFile("partial",".tmp")
        try { test(f) } finally { f.delete() }
    }
    @Test fun interruptedResponseResumesExactly() = partial { file ->
        val data = ByteArray(42000) { it.toByte() }
        val result = runCatching {
            writePartial(file,data.copyOf(14000).inputStream(),DownloadPlan(0,42000),{}) {}
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(14000,file.length())
        val plan = planDownload(206,file.length(),42000,28000,"bytes 14000-41999/42000")
        writePartial(file,data.inputStream(14000,28000),plan,{}) {}
        assertArrayEquals(data,file.readBytes())
    }
    @Test fun rangeIgnoredRestartsInsteadOfAppending() = partial { file ->
        file.writeText("old")
        writePartial(file,"new data".byteInputStream(),planDownload(200,3,8,8,null),{}) {}
        assertEquals("new data",file.readText())
    }
    @Test fun cancellationAndOverflow() = partial { file ->
        val bytes = ByteArray(80000)
        var active = true
        assertTrue(runCatching {
            writePartial(file,bytes.inputStream(),DownloadPlan(0,80000),{ check(active) }) { active = false }
        }.isFailure)
        assertEquals(32768L,file.length())
        assertTrue(runCatching { writePartial(file,bytes.inputStream(),DownloadPlan(0,20),{}) {} }.isFailure)
        assertEquals(0L,file.length())
    }
    @Test fun transferRateExcludesPriorBytes() {
        val t = TransferStats(6000,10000,4000,2000)
        assertEquals(60,t.percent)
        assertEquals(1000L,t.speed)
        assertEquals(4L,t.seconds)
        assertTrue(t.describe(true).contains("Скорость"))
        assertTrue(t.describe(false).contains("about 4 s"))
        assertFalse(t.copy(elapsed=0).describe(true).contains("Скорость"))
        assertEquals(100,t.copy(received=10000).percent)
    }
}
