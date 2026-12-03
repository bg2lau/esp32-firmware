package com.aipassport.flasher

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.Inflater

/**
 * 按 ROM 引导程序协议写的"假设备":解 SLIP、按命令处理、回应答。
 * 只验证本 App 的收发/解析/分块/校验逻辑自洽,不代替真机测试。
 */
class FakeRom(private val statusLen: Int = 2) : SerialIo {
    val flash = ByteArray(0x800000) { 0xFF.toByte() }
    var failDeflBegin = false
    var failAttach = false

    private val rx = ArrayDeque<Byte>()
    private val frame = ByteArrayOutputStream()
    private var inFrame = false
    private var esc = false

    private val defl = ByteArrayOutputStream()
    private var deflOffset = 0
    private var deflWrite = 0
    private var deflBlocks = 0
    private var deflSeen = 0
    private var plainOffset = 0

    override fun write(data: ByteArray) {
        for (x in data) feed(x.toInt() and 0xFF)
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        var n = 0
        while (n < buf.size && rx.isNotEmpty()) buf[n++] = rx.removeFirst()
        if (n == 0) Thread.sleep(minOf(timeoutMs, 3).toLong())
        return n
    }

    override fun setDtr(v: Boolean) {}
    override fun setRts(v: Boolean) {}
    override fun purge() { rx.clear() }

    private fun feed(b: Int) {
        if (b == 0xC0) {
            if (inFrame && frame.size() > 0) {
                handle(frame.toByteArray())
                frame.reset()
                inFrame = false
            } else {
                inFrame = true
                frame.reset()
            }
            return
        }
        if (!inFrame) return
        if (esc) {
            esc = false
            frame.write(if (b == 0xDC) 0xC0 else 0xDB)
        } else if (b == 0xDB) {
            esc = true
        } else {
            frame.write(b)
        }
    }

    private fun reply(op: Int, value: Long, payload: ByteArray = ByteArray(0), fail: Int = 0) {
        val status = ByteArray(statusLen)
        if (fail != 0) { status[0] = 1; status[1] = fail.toByte() }
        val data = payload + status
        val bb = ByteBuffer.allocate(8 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.put(1.toByte()).put(op.toByte()).putShort(data.size.toShort()).putInt(value.toInt()).put(data)
        for (x in Slip.encode(bb.array())) rx.addLast(x)
    }

    private fun u32(d: ByteArray, o: Int): Int = ByteBuffer.wrap(d, o, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun handle(pkt: ByteArray) {
        val op = pkt[1].toInt() and 0xFF
        val size = Bytes.u16(pkt, 2)
        val chk = Bytes.u32(pkt, 4)
        val data = pkt.copyOfRange(8, pkt.size)
        assertEquals("包长度字段", size, data.size)
        when (op) {
            EspLoader.ESP_SYNC -> reply(op, 0)
            EspLoader.ESP_READ_REG -> reply(op, if (u32(data, 0) == EspLoader.CHIP_DETECT_MAGIC_REG) 0x6921506FL else 0L)
            EspLoader.ESP_GET_SECURITY_INFO -> {
                val p = ByteArray(20)
                p[12] = 5
                reply(op, 0, p)
            }
            EspLoader.ESP_SPI_ATTACH -> {
                assertEquals(8, data.size)
                if (failAttach) reply(op, 0, fail = 0x05) else reply(op, 0)
            }
            EspLoader.ESP_SPI_SET_PARAMS -> {
                assertEquals(24, data.size)
                reply(op, 0)
            }
            EspLoader.ESP_SPI_FLASH_MD5 -> {
                val addr = u32(data, 0)
                val len = u32(data, 4)
                val md5 = MessageDigest.getInstance("MD5").digest(flash.copyOfRange(addr, addr + len))
                reply(op, 0, md5)
            }
            EspLoader.ESP_FLASH_DEFL_BEGIN -> {
                if (failDeflBegin) { reply(op, 0, fail = 0x05); return }
                assertEquals(20, data.size)
                deflWrite = u32(data, 0)
                deflBlocks = u32(data, 4)
                assertEquals(EspLoader.FLASH_WRITE_SIZE, u32(data, 8))
                deflOffset = u32(data, 12)
                java.util.Arrays.fill(flash, deflOffset, deflOffset + deflWrite, 0xFF.toByte())
                defl.reset()
                deflSeen = 0
                reply(op, 0)
            }
            EspLoader.ESP_FLASH_DEFL_DATA -> {
                val len = u32(data, 0)
                val seq = u32(data, 4)
                val block = data.copyOfRange(16, 16 + len)
                assertEquals("块序号", deflSeen, seq)
                assertEquals("块校验和", EspLoader.checksum(block).toLong(), chk)
                defl.write(block)
                deflSeen++
                if (deflSeen == deflBlocks) {
                    val inf = Inflater(false)
                    inf.setInput(defl.toByteArray())
                    val out = ByteArrayOutputStream()
                    val tmp = ByteArray(8192)
                    while (!inf.finished()) {
                        val n = inf.inflate(tmp)
                        if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                        out.write(tmp, 0, n)
                    }
                    out.toByteArray().copyInto(flash, deflOffset)
                }
                reply(op, 0)
            }
            EspLoader.ESP_FLASH_BEGIN -> {
                assertEquals(20, data.size)
                val total = u32(data, 0)
                plainOffset = u32(data, 12)
                java.util.Arrays.fill(flash, plainOffset, plainOffset + total, 0xFF.toByte())
                reply(op, 0)
            }
            EspLoader.ESP_FLASH_DATA -> {
                val len = u32(data, 0)
                val seq = u32(data, 4)
                val block = data.copyOfRange(16, 16 + len)
                assertEquals(EspLoader.FLASH_WRITE_SIZE, len)
                assertEquals(EspLoader.checksum(block).toLong(), chk)
                block.copyInto(flash, plainOffset + seq * EspLoader.FLASH_WRITE_SIZE)
                reply(op, 0)
            }
            else -> reply(op, 0, fail = 0x05)
        }
    }
}

class ProtocolTest {
    private fun sample(n: Int) = ByteArray(n) { ((it * 31) xor (it shr 3)).toByte() }

    @Test fun checksumAndCommandLayout() {
        assertEquals(0xEF, EspLoader.checksum(byteArrayOf(1, 2, 3)))
        val pkt = EspLoader.buildCommand(0x0B, byteArrayOf(9, 8), 0x12345678)
        assertArrayEquals(
            byteArrayOf(0, 0x0B, 2, 0, 0x78, 0x56, 0x34, 0x12, 9, 8),
            pkt,
        )
    }

    @Test fun slipEscapesRoundTrip() {
        val payload = byteArrayOf(0x01, 0xC0.toByte(), 0xDB.toByte(), 0xDC.toByte(), 0xDD.toByte(), 0x7F)
        val enc = Slip.encode(payload)
        assertEquals(0xC0, enc.first().toInt() and 0xFF)
        assertEquals(0xC0, enc.last().toInt() and 0xFF)
        val io = object : SerialIo {
            var off = 0
            override fun write(data: ByteArray) {}
            override fun read(buf: ByteArray, timeoutMs: Int): Int {
                val n = minOf(3, enc.size - off, buf.size) // 故意分小块送达
                if (n <= 0) return 0
                System.arraycopy(enc, off, buf, 0, n)
                off += n
                return n
            }
            override fun setDtr(v: Boolean) {}
            override fun setRts(v: Boolean) {}
            override fun purge() {}
        }
        assertArrayEquals(payload, SlipReader(io).readPacket(500))
    }

    @Test fun timeoutPerMbScales() {
        assertEquals(3000, EspLoader.timeoutPerMb(30, 10_000))
        assertEquals(78_000, EspLoader.timeoutPerMb(30, 2_600_000))
    }

    private fun checkFlashFlow(statusLen: Int) {
        val rom = FakeRom(statusLen)
        val loader = EspLoader(rom) {}
        loader.connect()
        assertTrue(loader.isEsp32c3())
        loader.attachFlash()
        val expectTable = Bytes.hex(MessageDigest.getInstance("MD5").digest(rom.flash.copyOfRange(0x8000, 0x8C00)))
        assertEquals(expectTable, loader.md5Region(0x8000, 0xC00))

        val data = sample(100_000)
        val offset = 0x160000
        var lastPct = -1
        loader.flash(offset, data) { done, total -> lastPct = (done.toLong() * 100 / total).toInt() }
        assertEquals(100, lastPct)
        assertArrayEquals(data, rom.flash.copyOfRange(offset, offset + data.size))
        loader.verify(offset, data)
        // 只改了目标区域:前后相邻字节保持 0xFF
        assertEquals(0xFF, rom.flash[offset - 1].toInt() and 0xFF)
        val endAligned = offset + ((data.size + 1023) / 1024) * 1024
        assertEquals(0xFF, rom.flash[endAligned].toInt() and 0xFF)
    }

    @Test fun flashFlowWithTwoByteStatus() = checkFlashFlow(2)

    @Test fun flashFlowWithFourByteStatus() = checkFlashFlow(4)

    @Test fun fallsBackToPlainWriteWhenCompressedUnsupported() {
        val rom = FakeRom().also { it.failDeflBegin = true }
        val loader = EspLoader(rom) {}
        loader.connect()
        loader.attachFlash()
        val data = sample(5000)
        loader.flash(0x4B0000, data) { _, _ -> }
        assertArrayEquals(data, rom.flash.copyOfRange(0x4B0000, 0x4B0000 + data.size))
        loader.verify(0x4B0000, data)
    }

    @Test fun verifyDetectsMismatch() {
        val rom = FakeRom()
        val loader = EspLoader(rom) {}
        loader.connect()
        val data = sample(3000)
        loader.flash(0x160000, data) { _, _ -> }
        rom.flash[0x160000 + 10] = (rom.flash[0x160000 + 10].toInt() xor 1).toByte()
        try {
            loader.verify(0x160000, data)
            throw AssertionError("应抛异常")
        } catch (e: EspException) {
            assertTrue(e.message!!.contains("写后校验失败"))
        }
    }

    @Test fun deviceErrorStatusIsReported() {
        val rom = FakeRom().also { it.failAttach = true }
        val loader = EspLoader(rom) {}
        loader.connect()
        try {
            loader.attachFlash()
            throw AssertionError("应抛异常")
        } catch (e: EspException) {
            assertTrue(e.message!!.contains("附着 SPI flash 失败"))
        }
    }
}
