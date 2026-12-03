package com.aipassport.flasher

import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber

/** usb-serial-for-android 的 SerialIo 适配。 */
class UsbSerialIo(private val port: UsbSerialPort) : SerialIo {
    override fun write(data: ByteArray) {
        port.write(data, 5000)
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int = port.read(buf, timeoutMs)

    override fun setDtr(v: Boolean) {
        port.setDTR(v)
    }

    override fun setRts(v: Boolean) {
        port.setRTS(v)
    }

    override fun purge() {
        try {
            port.purgeHwBuffers(true, true)
        } catch (e: Exception) {
            // 部分驱动不支持,忽略
        }
        val tmp = ByteArray(512)
        var guard = 0
        while (guard++ < 20 && port.read(tmp, 5) > 0) {
            // 读掉残留
        }
    }

    companion object {
        /** 默认探测表 + Espressif USB-Serial/JTAG(303A:1001)等,按 CDC-ACM 处理。 */
        fun prober(): UsbSerialProber {
            val table = UsbSerialProber.getDefaultProbeTable()
            table.addProduct(0x303A, 0x1001, CdcAcmSerialDriver::class.java)
            table.addProduct(0x303A, 0x0002, CdcAcmSerialDriver::class.java)
            table.addProduct(0x303A, 0x4001, CdcAcmSerialDriver::class.java)
            return UsbSerialProber(table)
        }
    }
}
