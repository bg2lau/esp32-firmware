package com.aipassport.flasher

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Deflater

/** 串口抽象:真机用 usb-serial-for-android,测试用内存实现。 */
interface SerialIo {
    fun write(data: ByteArray)

    /** 读取到 buf,返回读到的字节数;超时返回 0。 */
    fun read(buf: ByteArray, timeoutMs: Int): Int
    fun setDtr(v: Boolean)
    fun setRts(v: Boolean)
    fun purge()
}

class EspException(message: String) : Exception(message)

object Slip {
    const val END = 0xC0
    const val ESC = 0xDB
    const val ESC_END = 0xDC
    const val ESC_ESC = 0xDD

    fun encode(p: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(p.size + 16)
        o.write(END)
        for (x in p) {
            when (x.toInt() and 0xFF) {
                END -> { o.write(ESC); o.write(ESC_END) }
                ESC -> { o.write(ESC); o.write(ESC_ESC) }
                else -> o.write(x.toInt())
            }
        }
        o.write(END)
        return o.toByteArray()
    }
}

/** 从串口字节流里切出 SLIP 帧。 */
class SlipReader(private val io: SerialIo) {
    private val buf = ByteArray(4096)
    private var have = 0
    private var pos = 0

    private fun nextByte(deadline: Long): Int {
        while (true) {
            if (pos < have) return buf[pos++].toInt() and 0xFF
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0) return -1
            val n = io.read(buf, minOf(remain, 100L).toInt())
            if (n > 0) {
                have = n
                pos = 0
            }
        }
    }

    fun clear() {
        have = 0
        pos = 0
    }

    /** 读一个完整帧(已去转义);超时返回 null。 */
    fun readPacket(timeoutMs: Int): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var state = 0 // 0 等起始 C0, 1 帧内, 2 转义
        val out = ByteArrayOutputStream()
        while (true) {
            val b = nextByte(deadline)
            if (b < 0) return null
            when (state) {
                0 -> if (b == Slip.END) {
                    state = 1
                    out.reset()
                }
                1 -> when (b) {
                    Slip.END -> if (out.size() > 0) return out.toByteArray()
                    Slip.ESC -> state = 2
                    else -> out.write(b)
                }
                else -> {
                    when (b) {
                        Slip.ESC_END -> out.write(Slip.END)
                        Slip.ESC_ESC -> out.write(Slip.ESC)
                        else -> { state = 0; continue }
                    }
                    state = 1
                }
            }
        }
    }
}

/**
 * ESP32 ROM 串口引导协议(与 esptool 一致,只用 ROM 命令,不上传 stub):
 * 同步 → SPI 附着/参数 → 压缩写入(失败回退明文写入)→ MD5 校验。
 */
class EspLoader(private val io: SerialIo, private val log: (String) -> Unit) {
    companion object {
        const val ESP_FLASH_BEGIN = 0x02
        const val ESP_FLASH_DATA = 0x03
        const val ESP_SYNC = 0x08
        const val ESP_READ_REG = 0x0A
        const val ESP_SPI_SET_PARAMS = 0x0B
        const val ESP_SPI_ATTACH = 0x0D
        const val ESP_FLASH_DEFL_BEGIN = 0x10
        const val ESP_FLASH_DEFL_DATA = 0x11
        const val ESP_SPI_FLASH_MD5 = 0x13
        const val ESP_GET_SECURITY_INFO = 0x14

        const val FLASH_WRITE_SIZE = 0x400
        const val CHECKSUM_MAGIC = 0xEF
        const val DEFAULT_TIMEOUT = 3000
        const val SYNC_TIMEOUT = 100
        const val ERASE_REGION_TIMEOUT_PER_MB = 30
        const val MD5_TIMEOUT_PER_MB = 20
        const val CHIP_DETECT_MAGIC_REG = 0x40001000
        private val C3_MAGICS = longArrayOf(0x6921506FL, 0x1B31506FL, 0x4881606FL, 0x4361606FL)

        val SYNC_PAYLOAD: ByteArray = ByteArray(36).also {
            it[0] = 0x07; it[1] = 0x07; it[2] = 0x12; it[3] = 0x20
            for (i in 4 until 36) it[i] = 0x55
        }

        fun checksum(data: ByteArray): Int {
            var s = CHECKSUM_MAGIC
            for (b in data) s = s xor (b.toInt() and 0xFF)
            return s
        }

        fun buildCommand(op: Int, data: ByteArray, chk: Int): ByteArray {
            val bb = ByteBuffer.allocate(8 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(0.toByte()).put(op.toByte()).putShort(data.size.toShort()).putInt(chk).put(data)
            return bb.array()
        }

        fun timeoutPerMb(secondsPerMb: Int, sizeBytes: Int): Int {
            val t = secondsPerMb * 1000L * sizeBytes / 1_000_000L
            return maxOf(t.toInt(), DEFAULT_TIMEOUT)
        }

        /**
         * 解析 SPI_FLASH_MD5 的应答数据。老 ROM 返回 16 字节二进制 MD5,新 ROM(如 ESP32-C3)和 stub
         * 返回 32 个 ASCII 十六进制字符;后面跟 2 或 4 字节状态(第 1 字节非 0 即失败,第 2 字节为错误码)。
         * 注意:不能按"固定 16 字节载荷"取状态——32 字符 ASCII 的第 17 个字符会被误当成错误码
         * (例如 'd' = 0x64)。
         */
        fun parseMd5Response(data: ByteArray): String {
            if (data.size in 2..4 && data[0].toInt() != 0) {
                throw EspException("计算 MD5 失败:" + errorText(Bytes.u8(data, 1)))
            }
            val payload = when (data.size) {
                18, 20 -> 16
                34, 36 -> 32
                else -> throw EspException("计算 MD5 失败:应答长度异常(${data.size} 字节)")
            }
            if (data[payload].toInt() != 0) {
                throw EspException("计算 MD5 失败:" + errorText(Bytes.u8(data, payload + 1)))
            }
            return if (payload == 16) {
                Bytes.hex(data.copyOf(16))
            } else {
                String(data, 0, 32, Charsets.US_ASCII).lowercase()
            }
        }

        fun errorText(code: Int): String = when (code) {
            0x05 -> "命令格式无效"
            0x06 -> "命令执行失败"
            0x07 -> "数据校验错误"
            0x08 -> "flash 写入错误"
            0x09 -> "flash 读取错误"
            0x0A -> "flash 读取长度错误"
            0x0B -> "解压错误"
            else -> "错误码 0x" + Integer.toHexString(code)
        }
    }

    private class Resp(val value: Long, val data: ByteArray)

    private val reader = SlipReader(io)

    private fun le(vararg v: Int): ByteArray {
        val bb = ByteBuffer.allocate(4 * v.size).order(ByteOrder.LITTLE_ENDIAN)
        for (x in v) bb.putInt(x)
        return bb.array()
    }

    private fun sleep(ms: Long) = Thread.sleep(ms)

    // ---- 复位 -------------------------------------------------------------

    /** 与 esptool USBJTAGSerialReset 相同:DTR=GPIO0,RTS=EN。 */
    private fun resetUsbJtag() {
        io.setRts(false); io.setDtr(false); sleep(100)
        io.setDtr(true); io.setRts(false); sleep(100)
        io.setRts(true); io.setDtr(false); io.setRts(true); sleep(100)
        io.setDtr(false); io.setRts(false)
    }

    /** 与 esptool ClassicReset 相同(普通 USB 转串口的自动下载电路)。 */
    private fun resetClassic() {
        io.setDtr(false); io.setRts(true); sleep(100)
        io.setDtr(true); io.setRts(false); sleep(50)
        io.setDtr(false)
    }

    /** 复位进入应用程序(与 esptool HardReset 在 USB 下一致)。 */
    fun hardReset() {
        io.setRts(true); sleep(200)
        io.setRts(false); sleep(200)
    }

    // ---- 命令层 -----------------------------------------------------------

    private fun command(op: Int, data: ByteArray = ByteArray(0), chk: Int = 0, timeoutMs: Int = DEFAULT_TIMEOUT): Resp {
        io.write(Slip.encode(buildCommand(op, data, chk)))
        repeat(100) {
            val p = reader.readPacket(timeoutMs) ?: throw EspException("设备无响应(命令 0x${Integer.toHexString(op)} 超时)")
            if (p.size < 8) return@repeat
            if (Bytes.u8(p, 0) != 1) return@repeat
            if (Bytes.u8(p, 1) != op) return@repeat
            return Resp(Bytes.u32(p, 4), p.copyOfRange(8, p.size))
        }
        throw EspException("设备响应不匹配(命令 0x${Integer.toHexString(op)})")
    }

    /**
     * 执行命令并检查状态。payloadLen 是响应里状态字节之前的数据长度(多数命令为 0,
     * MD5 为 16),状态字节紧跟在它后面:第 1 字节非 0 即失败,第 2 字节是错误码。
     */
    private fun checkCommand(desc: String, op: Int, data: ByteArray, chk: Int = 0, payloadLen: Int = 0, timeoutMs: Int = DEFAULT_TIMEOUT): Resp {
        val r = command(op, data, chk, timeoutMs)
        if (r.data.size < payloadLen + 2) throw EspException("$desc 失败:响应过短(${r.data.size} 字节)")
        if (r.data[payloadLen].toInt() != 0) {
            throw EspException("$desc 失败:" + errorText(Bytes.u8(r.data, payloadLen + 1)))
        }
        return Resp(r.value, r.data.copyOf(payloadLen))
    }

    private fun drain(ms: Int) {
        val deadline = System.currentTimeMillis() + ms
        val tmp = ByteArray(512)
        while (System.currentTimeMillis() < deadline) io.read(tmp, 10)
        reader.clear()
    }

    private fun trySync(): Boolean {
        return try {
            command(ESP_SYNC, SYNC_PAYLOAD, 0, SYNC_TIMEOUT)
            // 同步成功后 ROM 会连续回多个应答,读掉
            repeat(7) { reader.readPacket(50) }
            true
        } catch (e: EspException) {
            false
        }
    }

    // ---- 连接与芯片 ---------------------------------------------------------

    fun connect(attempts: Int = 6) {
        log("复位设备并进入下载模式…")
        for (i in 0 until attempts) {
            if (i % 2 == 0) resetUsbJtag() else resetClassic()
            for (j in 0 until 5) {
                io.purge()
                reader.clear()
                if (trySync()) {
                    log("已进入下载模式")
                    return
                }
            }
        }
        throw EspException(
            "无法进入下载模式。请确认 OTG 线已连好;仍不行就先断开设备,按住 BOOT 键再接上 USB,然后重试。",
        )
    }

    /** 确认是 ESP32-C3:先看芯片魔数寄存器,再用安全信息里的 chip id。 */
    fun isEsp32c3(): Boolean {
        try {
            val magic = checkCommand("读取芯片标识", ESP_READ_REG, le(CHIP_DETECT_MAGIC_REG)).value
            log("芯片标识寄存器: 0x" + java.lang.Long.toHexString(magic))
            if (C3_MAGICS.contains(magic)) return true
        } catch (e: EspException) {
            log("读取芯片标识失败: ${e.message}")
        }
        try {
            val r = command(ESP_GET_SECURITY_INFO)
            val n = r.data.size
            // 载荷 12 或 20 字节,后面跟 2 或 4 字节状态
            if (n == 22 || n == 24) {
                val chip = Bytes.u32(r.data, 12).toInt()
                log("安全信息 chip id: $chip")
                return chip == EspImage.CHIP_ESP32C3
            }
        } catch (e: EspException) {
            log("读取安全信息失败: ${e.message}")
        }
        return false
    }

    fun attachFlash(flashSize: Int = Layouts.FLASH_SIZE) {
        val attach = ByteArray(8) // hspi_arg=0 + ROM 需要的 4 字节零填充
        checkCommand("附着 SPI flash", ESP_SPI_ATTACH, attach)
        checkCommand("设置 flash 参数", ESP_SPI_SET_PARAMS, le(0, flashSize, 0x10000, 0x1000, 0x100, 0xFFFF))
    }

    fun md5Region(offset: Int, size: Int): String {
        val r = command(
            ESP_SPI_FLASH_MD5, le(offset, size, 0, 0), 0,
            timeoutPerMb(MD5_TIMEOUT_PER_MB, size),
        )
        return parseMd5Response(r.data)
    }

    // ---- 写入 ---------------------------------------------------------------

    private fun deflate(data: ByteArray): ByteArray {
        val d = Deflater(Deflater.BEST_COMPRESSION, false)
        d.setInput(data)
        d.finish()
        val out = ByteArrayOutputStream(data.size / 2 + 64)
        val buf = ByteArray(8192)
        while (!d.finished()) {
            val n = d.deflate(buf)
            out.write(buf, 0, n)
        }
        d.end()
        return out.toByteArray()
    }

    private fun sendBlock(op: Int, desc: String, block: ByteArray, seq: Int) {
        val bb = ByteBuffer.allocate(16 + block.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(block.size).putInt(seq).putInt(0).putInt(0).put(block)
        var lastErr: EspException? = null
        for (attempt in 0 until 3) {
            try {
                checkCommand(desc, op, bb.array(), checksum(block), timeoutMs = 5000)
                return
            } catch (e: EspException) {
                lastErr = e
                log("块 $seq 写入重试(${attempt + 1}/3): ${e.message}")
            }
        }
        throw lastErr ?: EspException("$desc 失败")
    }

    /** 压缩写入;onProgress(已发送字节, 总字节) 按压缩流计。 */
    private fun flashDeflated(offset: Int, data: ByteArray, onProgress: (Int, Int) -> Unit) {
        val comp = deflate(data)
        val numBlocks = (comp.size + FLASH_WRITE_SIZE - 1) / FLASH_WRITE_SIZE
        val writeSize = ((data.size + FLASH_WRITE_SIZE - 1) / FLASH_WRITE_SIZE) * FLASH_WRITE_SIZE
        log("压缩 ${data.size} → ${comp.size} 字节,共 $numBlocks 块")
        checkCommand(
            "进入压缩写入模式", ESP_FLASH_DEFL_BEGIN,
            le(writeSize, numBlocks, FLASH_WRITE_SIZE, offset, 0),
            timeoutMs = timeoutPerMb(ERASE_REGION_TIMEOUT_PER_MB, writeSize),
        )
        for (i in 0 until numBlocks) {
            val from = i * FLASH_WRITE_SIZE
            val to = minOf(comp.size, from + FLASH_WRITE_SIZE)
            sendBlock(ESP_FLASH_DEFL_DATA, "写入压缩块", comp.copyOfRange(from, to), i)
            onProgress(to, comp.size)
        }
        // ROM 引导程序不要发 DEFL_END:它会让引导程序退出并运行用户代码
    }

    private fun flashPlain(offset: Int, data: ByteArray, onProgress: (Int, Int) -> Unit) {
        val numBlocks = (data.size + FLASH_WRITE_SIZE - 1) / FLASH_WRITE_SIZE
        checkCommand(
            "进入写入模式", ESP_FLASH_BEGIN,
            le(data.size, numBlocks, FLASH_WRITE_SIZE, offset, 0),
            timeoutMs = timeoutPerMb(ERASE_REGION_TIMEOUT_PER_MB, data.size),
        )
        for (i in 0 until numBlocks) {
            val from = i * FLASH_WRITE_SIZE
            val block = ByteArray(FLASH_WRITE_SIZE) { 0xFF.toByte() }
            System.arraycopy(data, from, block, 0, minOf(FLASH_WRITE_SIZE, data.size - from))
            sendBlock(ESP_FLASH_DATA, "写入数据块", block, i)
            onProgress(minOf(data.size, from + FLASH_WRITE_SIZE), data.size)
        }
    }

    fun flash(offset: Int, data: ByteArray, onProgress: (Int, Int) -> Unit) {
        try {
            flashDeflated(offset, data, onProgress)
        } catch (e: EspException) {
            // 只有"进入压缩模式"失败才回退;块写入失败说明链路有问题,不重来
            if (e.message?.startsWith("进入压缩写入模式") == true) {
                log("压缩写入不可用(${e.message}),改用普通写入")
                flashPlain(offset, data, onProgress)
            } else {
                throw e
            }
        }
    }

    fun verify(offset: Int, data: ByteArray) {
        log("写入完成,正在做 MD5 校验(${data.size / 1048576 * 10 + 10} 秒内),请不要拔线…")
        val remote = md5Region(offset, data.size)
        val local = Bytes.hex(MessageDigest.getInstance("MD5").digest(data))
        if (!remote.equals(local, ignoreCase = true)) {
            throw EspException("写后校验失败:设备 MD5=$remote,文件 MD5=$local")
        }
        log("写后校验通过(MD5 $local)")
    }
}
