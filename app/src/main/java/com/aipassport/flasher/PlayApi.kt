package com.aipassport.flasher

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** 与电脑版 XiaZai_play.exe 相同的流程:玩法链接 → /api/plays → 固件地址 → 下载 → SHA-256。 */
object PlayApi {
    const val DEFAULT_BASE = "https://ai-passport.folotoy.cn"
    private val ID_RE = Regex("/plays/(\\d+)")

    class PlayFirmware(val id: Int, val title: String, val url: String, val sha256: String?)

    fun playId(link: String): Int {
        val m = ID_RE.find(link)
            ?: throw IllegalArgumentException("无法从链接中识别玩法 ID(应为 /plays/<数字>/)")
        return m.groupValues[1].toInt()
    }

    fun sanitize(name: String): String {
        val s = name.replace(Regex("[\\\\/:*?\"<>|\\s\u00b7]+"), "_").trim('_')
        return s.ifEmpty { "play" }
    }

    private fun open(url: String, readTimeoutMs: Int): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "GET"
        c.connectTimeout = 20000
        c.readTimeout = readTimeoutMs
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "extract-play/1.0")
        return c
    }

    fun parsePlays(text: String): JSONArray {
        val t = text.trim()
        return if (t.startsWith("[")) {
            JSONArray(t)
        } else {
            JSONObject(t).optJSONArray("plays")
                ?: throw IOException("平台返回的数据里没有 plays 列表")
        }
    }

    fun fetchPlays(base: String): JSONArray {
        val c = open("$base/api/plays", 120000)
        try {
            if (c.responseCode != 200) throw IOException("读取玩法列表失败: HTTP ${c.responseCode}")
            return parsePlays(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    fun findPlay(plays: JSONArray, id: Int): JSONObject {
        for (i in 0 until plays.length()) {
            val p = plays.optJSONObject(i) ?: continue
            if (p.optInt("id", -1) == id || p.optInt("projectId", -1) == id) return p
        }
        throw IOException("在玩法列表里没找到 ID=$id 的玩法")
    }

    private fun titleOf(p: JSONObject, id: Int): String {
        val t = p.opt("title")
        val s = when (t) {
            is JSONObject -> t.optString("zh").ifEmpty { t.optString("en") }
            is String -> t
            else -> ""
        }
        return s.ifEmpty { p.optString("slug") }.ifEmpty { "play-$id" }
    }

    fun firmwareOf(p: JSONObject, id: Int, base: String): PlayFirmware {
        val fw = p.optJSONObject("firmware")
        if (fw == null || !fw.optBoolean("available", false) || fw.optString("url").isEmpty()) {
            val keys = p.keys().asSequence().joinToString(", ")
            throw IOException("该玩法没有可下载的固件。(玩法字段: $keys)")
        }
        var url = fw.optString("url")
        if (url.startsWith("/")) url = base + url
        val sha = fw.optString("sha256").trim().lowercase().ifEmpty { null }
        return PlayFirmware(id, titleOf(p, id), url, sha)
    }

    fun resolve(base: String, link: String, log: (String) -> Unit): PlayFirmware {
        val id = playId(link)
        log("正在读取玩法列表($base/api/plays)…")
        val p = findPlay(fetchPlays(base), id)
        return firmwareOf(p, id, base)
    }

    fun download(url: String, onProgress: (done: Long, total: Long) -> Unit): ByteArray {
        val c = open(url, 300000)
        try {
            if (c.responseCode != 200) throw IOException("下载失败: HTTP ${c.responseCode}")
            val total = c.contentLengthLong
            val out = ByteArrayOutputStream(if (total in 1..(64L * 1024 * 1024)) total.toInt() else 4 * 1024 * 1024)
            c.inputStream.use { ins ->
                val buf = ByteArray(16384)
                var done = 0L
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    onProgress(done, total)
                }
            }
            return out.toByteArray()
        } finally {
            c.disconnect()
        }
    }

    fun sha256Hex(data: ByteArray): String = Bytes.hex(MessageDigest.getInstance("SHA-256").digest(data))
}
