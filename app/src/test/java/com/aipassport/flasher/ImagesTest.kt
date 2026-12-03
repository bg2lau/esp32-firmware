package com.aipassport.flasher

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

object TestImages {
    /** 造一个结构合法的 ESP32-C3 app 镜像:头 + 段 + 补齐 + 校验字节 (+ SHA-256)。 */
    fun makeApp(segments: List<ByteArray>, digest: Boolean, chip: Int = 5): ByteArray {
        val o = ByteArrayOutputStream()
        val hdr = ByteArray(24)
        hdr[0] = 0xE9.toByte()
        hdr[1] = segments.size.toByte()
        hdr[12] = chip.toByte()
        hdr[23] = (if (digest) 1 else 0).toByte()
        o.write(hdr)
        var x = 0xEF
        for (d in segments) {
            val sh = ByteArray(8)
            for (i in 0 until 4) sh[4 + i] = ((d.size shr (8 * i)) and 0xFF).toByte()
            o.write(sh)
            o.write(d)
            for (b in d) x = x xor (b.toInt() and 0xFF)
        }
        val rel = o.size()
        val padded = ((rel + 1 + 15) / 16) * 16
        for (i in 0 until padded - rel - 1) o.write(0)
        o.write(x)
        if (digest) o.write(MessageDigest.getInstance("SHA-256").digest(o.toByteArray()))
        return o.toByteArray()
    }

    fun descSegment(project: String, version: String): ByteArray {
        val d = ByteArray(256)
        val magic = 0xABCD5432L
        for (i in 0 until 4) d[i] = ((magic shr (8 * i)) and 0xFF).toByte()
        version.toByteArray().copyInto(d, 16)
        project.toByteArray().copyInto(d, 48)
        "12:00:00".toByteArray().copyInto(d, 80)
        "Dec 03 2026".toByteArray().copyInto(d, 96)
        return d
    }

    fun table(vararg e: PartEntry) = PartitionTable.build(e.toList())
}

class ImagesTest {
    private fun appWithDesc(digest: Boolean = true) =
        TestImages.makeApp(listOf(TestImages.descSegment("Demo-App", "v1.2"), ByteArray(1000) { (it * 7).toByte() }, ByteArray(33) { 5 }), digest)

    @Test fun lengthAndVerifyWithDigest() {
        val app = appWithDesc(true)
        assertEquals(app.size, EspImage.length(app, 0))
        assertNull(EspImage.verify(app, 0))
    }

    @Test fun lengthAndVerifyWithoutDigest() {
        val app = appWithDesc(false)
        assertEquals(app.size, EspImage.length(app, 0))
        assertNull(EspImage.verify(app, 0))
    }

    @Test fun truncatedImageIsRejected() {
        val app = appWithDesc(true)
        assertNull(EspImage.length(app.copyOf(app.size - 1), 0))
    }

    @Test fun corruptedByteFailsVerify() {
        val app = appWithDesc(true)
        app[300] = (app[300].toInt() xor 0x01).toByte()
        assertNotNull(EspImage.verify(app, 0))
    }

    @Test fun appDescIsRead() {
        val d = EspImage.appDesc(appWithDesc(), 0)
        assertNotNull(d)
        assertEquals("Demo-App", d!!.project)
        assertEquals("v1.2", d.version)
    }

    @Test fun pureAppIsAnalyzedAndTrailingPaddingTrimmed() {
        val app = appWithDesc()
        val padded = app + ByteArray(500) { 0xFF.toByte() }
        val info = Firmware.analyze(padded)
        assertEquals(ImageKind.APP, info.kind)
        assertEquals(app.size, info.appLength)
        assertNull(info.verifyError)
        assertArrayEquals(app, Firmware.extractApp(padded, info))
    }

    @Test fun mergedImageExtractsFirstAppPartition() {
        val app = appWithDesc()
        val table = TestImages.table(
            PartEntry("nvs", 1, 2, 0x9000, 0x6000),
            PartEntry("factory", 0, 0, 0x10000, 0x100000),
            PartEntry("otadata", 1, 0, 0x110000, 0x2000),
        )
        val merged = ByteArray(0x10000 + app.size) { 0xFF.toByte() }
        val boot = TestImages.makeApp(listOf(ByteArray(64)), true)
        boot.copyInto(merged, 0)
        table.copyInto(merged, 0x8000)
        app.copyInto(merged, 0x10000)
        val info = Firmware.analyze(merged)
        assertEquals(ImageKind.MERGED, info.kind)
        assertEquals(0x10000, info.appOffset)
        assertEquals(app.size, info.appLength)
        assertArrayEquals(app, Firmware.extractApp(merged, info))
    }

    @Test fun mergedWithoutAppPartitionIsRejected() {
        val table = TestImages.table(PartEntry("nvs", 1, 2, 0x9000, 0x6000))
        val merged = ByteArray(0xA000) { 0xFF.toByte() }
        table.copyInto(merged, 0x8000)
        try {
            Firmware.analyze(merged)
            throw AssertionError("应抛异常")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("没有 app 分区"))
        }
    }

    @Test fun garbageIsRejected() {
        try {
            Firmware.analyze(ByteArray(100) { 7 })
            throw AssertionError("应抛异常")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("无法识别"))
        }
    }

    @Test fun partitionTableRoundTrip() {
        val entries = listOf(
            PartEntry("nvs", 1, 2, 0x9000, 0x6000),
            PartEntry("slot_a", 0, 0x10, 0x160000, 0x350000),
        )
        val parsed = PartitionTable.parse(PartitionTable.build(entries))
        assertEquals(2, parsed.size)
        assertEquals("slot_a", parsed[1].label)
        assertEquals(0x160000L, parsed[1].offset)
        assertEquals(0x350000L, parsed[1].size)
    }

    // ---- 布局哈希常量必须等于按布局重新生成的分区表的 MD5 ----------------------

    private fun md5(b: ByteArray) = Bytes.hex(MessageDigest.getInstance("MD5").digest(b))

    private val nvs = PartEntry("nvs", 1, 2, 0x9000, 0x6000)
    private val phy = PartEntry("phy_init", 1, 1, 0xf000, 0x1000)

    @Test fun dualV2TableHash() {
        val t = PartitionTable.build(
            listOf(
                nvs, phy,
                PartEntry("factory", 0, 0, 0x10000, 0x140000),
                PartEntry("otadata", 1, 0, 0x150000, 0x2000),
                PartEntry("slot_a", 0, 0x10, 0x160000, 0x350000),
                PartEntry("slot_b", 0, 0x11, 0x4b0000, 0x350000),
            ),
        )
        assertEquals(Layouts.DUAL_V2.tableMd5, md5(t))
        assertEquals(Layouts.DUAL_V2.id, Layouts.byMd5(md5(t))!!.id)
    }

    @Test fun dualV1TableHash() {
        val t = PartitionTable.build(
            listOf(
                nvs, phy,
                PartEntry("factory", 0, 0, 0x10000, 0xc0000),
                PartEntry("otadata", 1, 0, 0xd0000, 0x2000),
                PartEntry("slot_a", 0, 0x10, 0xe0000, 0x390000),
                PartEntry("slot_b", 0, 0x11, 0x470000, 0x390000),
            ),
        )
        assertEquals(Layouts.DUAL_V1.tableMd5, md5(t))
    }

    @Test fun tripleTableHash() {
        val t = PartitionTable.build(
            listOf(
                nvs, phy,
                PartEntry("factory", 0, 0, 0x10000, 0x100000),
                PartEntry("otadata", 1, 0, 0x110000, 0x2000),
                PartEntry("slot_a", 0, 0x10, 0x120000, 0x200000),
                PartEntry("slot_b", 0, 0x11, 0x320000, 0x200000),
                PartEntry("slot_c", 0, 0x12, 0x520000, 0x200000),
            ),
        )
        assertEquals(Layouts.TRIPLE.tableMd5, md5(t))
    }

    @Test fun slotsFitLayoutArithmetic() {
        for (l in Layouts.ALL) {
            for (s in l.slots) assertTrue(s.offset + s.size <= Layouts.FLASH_SIZE)
            assertEquals(0, l.slots[0].offset % 0x10000)
        }
        assertEquals(0x800000, Layouts.DUAL_V2.slots[1].offset + Layouts.DUAL_V2.slots[1].size)
    }
}
