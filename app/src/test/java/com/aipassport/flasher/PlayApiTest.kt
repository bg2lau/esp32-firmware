package com.aipassport.flasher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PlayApiTest {
    @Test fun playIdFromLink() {
        assertEquals(2378, PlayApi.playId("https://ai-passport.folotoy.cn/plays/2378/?v=6123-2"))
        assertEquals(5, PlayApi.playId("/plays/5"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun badLinkRejected() {
        PlayApi.playId("https://example.com/foo")
    }

    @Test fun sanitizeNames() {
        assertEquals("你好_世界", PlayApi.sanitize("你好 世界"))
        assertEquals("a_b", PlayApi.sanitize("a/b"))
        assertEquals("play", PlayApi.sanitize("///"))
    }

    private val json = """
        {"plays":[
          {"id":1,"title":{"zh":"第一个","en":"First"},"firmware":{"available":false}},
          {"id":0,"projectId":2378,"title":{"zh":"测试玩法","en":"Test"},"slug":"test",
           "firmware":{"available":true,"url":"/files/test.bin","sha256":"ABCDEF"}}
        ]}
    """.trimIndent()

    @Test fun findsPlayByIdOrProjectId() {
        val plays = PlayApi.parsePlays(json)
        val p = PlayApi.findPlay(plays, 2378)
        val fw = PlayApi.firmwareOf(p, 2378, "https://host")
        assertEquals("测试玩法", fw.title)
        assertEquals("https://host/files/test.bin", fw.url)
        assertEquals("abcdef", fw.sha256)
    }

    @Test fun absoluteUrlKeptAndMissingShaIsNull() {
        val p = PlayApi.parsePlays("""[{"id":9,"firmware":{"available":true,"url":"https://cdn/x.bin"}}]""")
        val fw = PlayApi.firmwareOf(PlayApi.findPlay(p, 9), 9, "https://host")
        assertEquals("https://cdn/x.bin", fw.url)
        assertNull(fw.sha256)
        assertEquals("play-9", fw.title)
    }

    @Test fun unavailableFirmwareReportsKeys() {
        val plays = PlayApi.parsePlays(json)
        try {
            PlayApi.firmwareOf(PlayApi.findPlay(plays, 1), 1, "https://host")
            throw AssertionError("应抛异常")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("没有可下载的固件"))
        }
    }

    @Test(expected = IOException::class)
    fun unknownIdFails() {
        PlayApi.findPlay(PlayApi.parsePlays(json), 777)
    }
}
