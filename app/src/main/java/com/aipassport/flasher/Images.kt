package com.aipassport.flasher

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

object Bytes {
    fun u8(b: ByteArray, o: Int): Int = b[o].toInt() and 0xFF
    fun u16(b: ByteArray, o: Int): Int = u8(b, o) or (u8(b, o + 1) shl 8)
    fun u32(b: ByteArray, o: Int): Long =
        u8(b, o).toLong() or (u8(b, o + 1).toLong() shl 8) or
            (u8(b, o + 2).toLong() shl 16) or (u8(b, o + 3).toLong() shl 24)

    fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            sb.append(HEX[(x.toInt() shr 4) and 0xF]).append(HEX[x.toInt() and 0xF])
        }
        return sb.toString()
    }

    fun cstr(b: ByteArray, o: Int, max: Int): String {
        var n = 0
        while (n < max && o + n < b.size && b[o + n].toInt() != 0) n++
        return String(b, o, n, Charsets.UTF_8)
    }

    private const val HEX = "0123456789abcdef"
}

class AppDesc(val project: String, val version: String, val time: String, val date: String)

class PartEntry(val label: String, val type: Int, val subtype: Int, val offset: Long, val size: Long)

/** ESP 应用镜像(0xE9 开头)的解析与校验。 */
object EspImage {
    const val MAGIC = 0xE9
    const val CHIP_ESP32C3 = 5
    private const val APP_DESC_MAGIC = 0xABCD5432L

    fun hasHeader(b: ByteArray, off: Int): Boolean {
        if (off < 0 || off + 24 > b.size) return false
        val segs = Bytes.u8(b, off + 1)
        return Bytes.u8(b, off) == MAGIC && segs in 1..16
    }

    fun chipId(b: ByteArray, off: Int): Int = Bytes.u16(b, off + 12)

    /**
     * 镜像真实长度:头 24 字节 + 各段(8 字节段头 + 数据),补齐到 16 字节且最后一个字节
     * 是校验和;头里 append_digest=1 时再加 32 字节 SHA-256。无效或被截断返回 null。
     */
    fun length(b: ByteArray, off: Int = 0): Int? {
        if (!hasHeader(b, off)) return null
        var p = off + 24
        repeat(Bytes.u8(b, off + 1)) {
            if (p + 8 > b.size) return null
            val len = Bytes.u32(b, p + 4)
            if (len > b.size) return null
            p += 8 + len.toInt()
        }
        val rel = p - off
        var total = ((rel + 1 + 15) / 16) * 16
        if (Bytes.u8(b, off + 23) == 1) total += 32
        return if (off + total <= b.size) total else null
    }

    /** 校验镜像完整性(XOR 校验和 + 末尾 SHA-256)。通过返回 null,否则返回原因。 */
    fun verify(b: ByteArray, off: Int = 0): String? {
        val n = length(b, off) ?: return "镜像不完整或头部无效"
        val hasDigest = Bytes.u8(b, off + 23) == 1
        val bodyEnd = off + n - (if (hasDigest) 32 else 0)
        var x = 0xEF
        var p = off + 24
        repeat(Bytes.u8(b, off + 1)) {
            val len = Bytes.u32(b, p + 4).toInt()
            for (i in 0 until len) x = x xor Bytes.u8(b, p + 8 + i)
            p += 8 + len
        }
        if (Bytes.u8(b, bodyEnd - 1) != x) return "校验和不一致(文件可能损坏)"
        if (hasDigest) {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(b, off, bodyEnd - off)
            if (!md.digest().contentEquals(b.copyOfRange(bodyEnd, bodyEnd + 32))) {
                return "SHA-256 摘要不一致(文件可能损坏)"
            }
        }
        return null
    }

    /** 读取 esp_app_desc_t(位于第一个段数据开头,即镜像偏移 32)。 */
    fun appDesc(b: ByteArray, off: Int = 0): AppDesc? {
        val o = off + 32
        if (o + 144 > b.size || Bytes.u32(b, o) != APP_DESC_MAGIC) return null
        return AppDesc(
            project = Bytes.cstr(b, o + 48, 32),
            version = Bytes.cstr(b, o + 16, 32),
            time = Bytes.cstr(b, o + 80, 16),
            date = Bytes.cstr(b, o + 96, 16),
        )
    }
}

object PartitionTable {
    private const val ENTRY_MAGIC = 0x50AA

    /** 从 raw[start] 起解析分区表条目(遇到非 0x50AA 魔数,如 MD5 条目或空白,就停止)。 */
    fun parse(raw: ByteArray, start: Int = 0): List<PartEntry> {
        val out = ArrayList<PartEntry>()
        val end = minOf(raw.size, start + Layouts.TABLE_BYTES)
        var i = start
        while (i + 32 <= end) {
            if (Bytes.u16(raw, i) != ENTRY_MAGIC) break
            out.add(
                PartEntry(
                    label = Bytes.cstr(raw, i + 12, 16),
                    type = Bytes.u8(raw, i + 2),
                    subtype = Bytes.u8(raw, i + 3),
                    offset = Bytes.u32(raw, i + 4),
                    size = Bytes.u32(raw, i + 8),
                ),
            )
            i += 32
        }
        return out
    }

    /** 生成与 IDF gen_esp32part 一致的二进制分区表(含 MD5 条目,0xFF 补齐到 0xC00)。 */
    fun build(entries: List<PartEntry>): ByteArray {
        val body = ByteArrayOutputStream()
        for (e in entries) {
            body.write(0xAA); body.write(0x50)
            body.write(e.type); body.write(e.subtype)
            for (v in longArrayOf(e.offset, e.size)) {
                for (s in 0 until 4) body.write(((v shr (8 * s)) and 0xFF).toInt())
            }
            val label = e.label.toByteArray(Charsets.US_ASCII)
            body.write(label, 0, minOf(label.size, 16))
            for (k in label.size until 16) body.write(0)
            for (k in 0 until 4) body.write(0) // flags
        }
        val entriesBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(entriesBytes)
        out.write(0xEB); out.write(0xEB)
        for (k in 0 until 14) out.write(0xFF)
        out.write(MessageDigest.getInstance("MD5").digest(entriesBytes))
        val bytes = out.toByteArray()
        val padded = ByteArray(Layouts.TABLE_BYTES) { 0xFF.toByte() }
        System.arraycopy(bytes, 0, padded, 0, bytes.size)
        return padded
    }
}

enum class ImageKind { APP, MERGED }

class FirmwareInfo(
    val kind: ImageKind,
    val appOffset: Int,
    val appLength: Int,
    val chipId: Int,
    val desc: AppDesc?,
    val verifyError: String?,
    val notes: List<String>,
)

object Firmware {
    private const val TABLE_AT = 0x8000

    fun isMerged(d: ByteArray): Boolean =
        d.size >= 0x9000 && Bytes.u8(d, TABLE_AT) == 0xAA && Bytes.u8(d, TABLE_AT + 1) == 0x50

    /** 识别纯 app 镜像或合并镜像;不合法时抛 IllegalArgumentException(消息可直接显示)。 */
    fun analyze(d: ByteArray): FirmwareInfo {
        require(d.isNotEmpty()) { "文件为空" }
        val notes = ArrayList<String>()
        val kind: ImageKind
        val off: Int
        if (isMerged(d)) {
            kind = ImageKind.MERGED
            val apps = PartitionTable.parse(d, TABLE_AT).filter { it.type == 0 }
            require(apps.isNotEmpty()) { "合并镜像里没有 app 分区" }
            val first = apps[0]
            off = first.offset.toInt()
            require(off in 0 until d.size && EspImage.hasHeader(d, off)) {
                "合并镜像里 ${first.label} 分区(0x${Integer.toHexString(off).uppercase()})没有有效的 app 镜像"
            }
            notes.add("app 分区: ${first.label} @ 0x${Integer.toHexString(off).uppercase()}")
            if (apps.size > 1) notes.add("合并包含 ${apps.size} 个 app 分区,只提取第一个")
        } else {
            kind = ImageKind.APP
            off = 0
            require(EspImage.hasHeader(d, 0)) { "无法识别的固件文件(既不是 app 镜像也不是合并镜像)" }
        }
        val len = EspImage.length(d, off)
            ?: throw IllegalArgumentException("app 镜像不完整(文件可能下载或截取不全)")
        if (kind == ImageKind.APP && d.size > len) {
            notes.add("文件末尾有 ${d.size - len} 字节多余数据,刷入时会裁掉")
        }
        return FirmwareInfo(
            kind = kind,
            appOffset = off,
            appLength = len,
            chipId = EspImage.chipId(d, off),
            desc = EspImage.appDesc(d, off),
            verifyError = EspImage.verify(d, off),
            notes = notes,
        )
    }

    /** 取出纯 app 镜像(裁到真实长度)。 */
    fun extractApp(d: ByteArray, info: FirmwareInfo): ByteArray =
        d.copyOfRange(info.appOffset, info.appOffset + info.appLength)
}
