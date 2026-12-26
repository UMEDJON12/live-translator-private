package com.umedjon.livetranslator

import org.junit.Assert.*
import org.junit.Test
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

class UpdatePolicyTest {
    @Test fun cachedAndNetworkOfferOncePerVisitEvenAcrossRotation() {
        val visit = UpdateVisit()
        assertTrue(visit.enter())
        assertTrue(visit.offer(9,false))
        assertFalse(visit.offer(9,false))
        visit.leave(true)
        assertFalse(visit.enter())
        assertFalse(visit.offer(9,false))
        assertTrue(visit.offer(10,false))
        assertTrue(visit.offer(10,true))
        visit.leave(false)
        assertTrue(visit.enter())
        assertTrue(visit.offer(10,false))
    }
    @Test fun staleCacheClockSkewAndRetryDelays() {
        val visit = UpdateVisit()
        assertTrue(visit.fresh(86400001,1))
        assertFalse(visit.fresh(86400002,1))
        assertFalse(visit.fresh(5,10))
        assertEquals(5000L,visit.interval(false))
        assertEquals(5000L,visit.interval(false))
        assertEquals(60000L,visit.interval(false))
        assertEquals(60000L,visit.interval(true))
        assertEquals(5000L,visit.interval(false))
        assertEquals(10000L,retryDelay(HttpStatus(429,99,false),1))
        assertNull(retryDelay(HttpStatus(404,0,false),1))
        assertEquals(3000L,retryDelay(HttpStatus(404,0,true),2))
        assertNull(retryDelay(HttpStatus(500,0,true),3))
    }
    @Test fun stableChannelIsBoundToThePublishedApp() {
        assertTrue(trusted("$STABLE?check=1234".toHttpUrl()))
        assertFalse(trusted("$STABLE?check=1&url=bad".toHttpUrl()))
        assertFalse(trusted(STABLE.replace("stable","other").toHttpUrl()))
        val manifest = JSONObject().put("versionName","3.0").put("versionCode",15)
            .put("packageName",BuildConfig.APPLICATION_ID).put("changelog","note")
            .put("apkUrl",REPO+"download/v3.0/Live-Translator-3.0.apk")
            .put("sha256","ab".repeat(32)).put("size",1234)
            .put("certificateSha256","9f84112cff295a42100489801ec07dcb1b7c8e1f754107d846acbcba5f5aec83")
            .put("publishedAt","2026-12-26").put("tagName","v3.0").put("ready",true)
        validateStable(manifest.toString())
        for (key in listOf("ready","publishedAt","certificateSha256","tagName","packageName","apkUrl")) {
            assertTrue(key,runCatching { validateStable(JSONObject(manifest.toString()).put(key,"").toString()) }.isFailure)
        }
    }
}
