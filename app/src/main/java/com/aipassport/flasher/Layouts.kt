package com.aipassport.flasher

/** 一个固件槽位:key 为 A/B/C,offset/size 为 flash 上的绝对位置。 */
class Slot(val key: String, val label: String, val offset: Int, val size: Int)

/**
 * 设备分区布局。tableMd5 是 0x8000 起 0xC00 字节分区表区域的 MD5,
 * 用 ROM 引导程序的 SPI_FLASH_MD5 命令即可比对,不需要上传 stub 读 flash。
 */
class SlotLayout(
    val id: String,
    val title: String,
    val slots: List<Slot>,
    val tableMd5: String,
    val verified: Boolean,
)

object Layouts {
    const val FLASH_SIZE = 0x800000
    const val TABLE_OFFSET = 0x8000
    const val TABLE_BYTES = 0xC00

    /** 新布局:factory 1.25MB(内置升级器),A/B 各 0x350000。 */
    val DUAL_V2 = SlotLayout(
        id = "dual-v2",
        title = "双槽版 · 内置升级器",
        slots = listOf(
            Slot("A", "槽位 A", 0x160000, 0x350000),
            Slot("B", "槽位 B", 0x4B0000, 0x350000),
        ),
        tableMd5 = "3ddba95816546523e9314c5d9ffb9546",
        verified = true,
    )

    /** 旧双槽布局:来自实际的 双槽固件切换器-merged.bin 分区表。 */
    val DUAL_V1 = SlotLayout(
        id = "dual-v1",
        title = "双槽版 · 旧布局",
        slots = listOf(
            Slot("A", "槽位 A", 0xE0000, 0x390000),
            Slot("B", "槽位 B", 0x470000, 0x390000),
        ),
        tableMd5 = "6c56ac580ef564a6118eece44870be3a",
        verified = true,
    )

    /** 三槽版(每槽 2MB):按电脑版刷写器里的常量重建,哈希未用真机固件验证。 */
    val TRIPLE = SlotLayout(
        id = "triple",
        title = "三槽版 · 每槽 2MB",
        slots = listOf(
            Slot("A", "槽位 A", 0x120000, 0x200000),
            Slot("B", "槽位 B", 0x320000, 0x200000),
            Slot("C", "槽位 C", 0x520000, 0x200000),
        ),
        tableMd5 = "a291ccc827ccaad61275d2eb925fbb71",
        verified = false,
    )

    val ALL: List<SlotLayout> = listOf(DUAL_V2, DUAL_V1, TRIPLE)

    fun byMd5(md5: String): SlotLayout? = ALL.firstOrNull { it.tableMd5.equals(md5, ignoreCase = true) }
}
