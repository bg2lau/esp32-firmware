package com.aipassport.flasher

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.hoho.android.usbserial.driver.UsbSerialPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private class Session(val connection: UsbDeviceConnection, val port: UsbSerialPort)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var usb: UsbManager

    private lateinit var baseInput: EditText
    private lateinit var linkInput: EditText
    private lateinit var fwInfo: TextView
    private lateinit var deviceInfo: TextView
    private lateinit var layoutSpinner: Spinner
    private lateinit var slotGroup: RadioGroup
    private lateinit var forceCheck: CheckBox
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var progress: ProgressBar
    private lateinit var btnDownload: Button
    private lateinit var btnPick: Button
    private lateinit var btnExport: Button
    private lateinit var btnConnect: Button
    private lateinit var btnFlash: Button

    private var app: ByteArray? = null
    private var appInfo: FirmwareInfo? = null
    private var appName = "app"
    private var layout: SlotLayout = Layouts.DUAL_V2
    private var layoutSource = "默认(未连接设备)"
    private var busy = false
    private var session: Session? = null
    private val slotIds = HashMap<Int, Slot>()
    private var permissionWait: CompletableDeferred<Boolean>? = null

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERMISSION) {
                permissionWait?.complete(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
    }

    // ---- 生命周期 -----------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        buildUi()
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(permissionReceiver, filter)
        }
        rebuildSlots()
        refreshButtons()
        log("就绪。流程:① 获取固件(链接下载或选本地文件) → ② 连接设备并识别布局 → ③ 选槽位刷入。")
    }

    override fun onDestroy() {
        unregisterReceiver(permissionReceiver)
        closeSession()
        scope.cancel()
        super.onDestroy()
    }

    // ---- 界面 ---------------------------------------------------------------

    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).toInt()

    private fun header(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(18), 0, dp(6))
    }

    private fun button(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "AI Passport 刷写助手"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "下载玩法固件、提取 app.bin,经 OTG 线写入设备的 A/B 槽位。只写所选槽位,不碰其它区域。"
            textSize = 13f
        })

        // ① 获取固件
        root.addView(header("① 获取固件"))
        baseInput = EditText(this).apply {
            setText(PlayApi.DEFAULT_BASE)
            hint = "平台地址"
            setSingleLine()
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        root.addView(baseInput)
        linkInput = EditText(this).apply {
            hint = "粘贴玩法链接,如 …/plays/2378/?v=6123-2"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        root.addView(linkInput)
        btnDownload = button("下载并提取 app.bin") { onDownload() }
        root.addView(btnDownload)
        btnPick = button("选择本地 .bin(合并包或 app 镜像)") { onPick() }
        root.addView(btnPick)
        btnExport = button("导出 app.bin 到手机…") { onExport() }
        root.addView(btnExport)
        fwInfo = TextView(this).apply {
            text = "尚未载入固件"
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(0, dp(6), 0, 0)
        }
        root.addView(fwInfo)

        // ② 设备与槽位
        root.addView(header("② 设备与槽位"))
        btnConnect = button("连接设备并识别布局") { onConnect() }
        root.addView(btnConnect)
        deviceInfo = TextView(this).apply {
            text = "未连接"
            textSize = 13f
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(deviceInfo)
        layoutSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                Layouts.ALL.map { it.title },
            )
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val chosen = Layouts.ALL[position]
                    if (chosen.id != layout.id) {
                        layout = chosen
                        layoutSource = "手动选择"
                        rebuildSlots()
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        root.addView(layoutSpinner)
        slotGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        root.addView(slotGroup)

        // ③ 刷入
        root.addView(header("③ 刷入"))
        forceCheck = CheckBox(this).apply {
            text = "高级:设备布局无法识别时仍按所选布局写入"
            textSize = 13f
        }
        root.addView(forceCheck)
        btnFlash = button("刷入所选槽位") { onFlash() }
        root.addView(btnFlash)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, 0)
        }
        logScroll = ScrollView(this).apply {
            addView(logView)
        }
        root.addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(260)))

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun fmtSize(bytes: Int): String = String.format(Locale.US, "%.2f MB", bytes / 1048576.0)

    private fun hex(v: Int): String = "0x" + Integer.toHexString(v).uppercase()

    private fun rebuildSlots() {
        slotGroup.removeAllViews()
        slotIds.clear()
        val size = app?.size
        var firstEnabled: RadioButton? = null
        for (slot in layout.slots) {
            val fits = size == null || size <= slot.size
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = "${slot.label}  @${hex(slot.offset)}  容量 ${fmtSize(slot.size)}" +
                    (if (fits) "" else "  (固件 ${fmtSize(size!!)},放不下)")
                isEnabled = fits
                textSize = 14f
            }
            slotIds[rb.id] = slot
            slotGroup.addView(rb)
            if (fits && firstEnabled == null) firstEnabled = rb
        }
        firstEnabled?.isChecked = true
        val idx = Layouts.ALL.indexOfFirst { it.id == layout.id }
        if (idx >= 0 && layoutSpinner.selectedItemPosition != idx) layoutSpinner.setSelection(idx)
    }

    private fun refreshButtons() {
        val free = !busy
        btnDownload.isEnabled = free
        btnPick.isEnabled = free
        btnExport.isEnabled = free && app != null
        btnConnect.isEnabled = free
        btnFlash.isEnabled = free && app != null
        layoutSpinner.isEnabled = free
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun setBusy(v: Boolean) {
        busy = v
        refreshButtons()
    }

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private fun log(msg: String) {
        runOnUiThread {
            logView.append(timeFmt.format(Date()) + "  " + msg + "\n")
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun updateFlashProgress(pct: Int) {
        runOnUiThread { progress.progress = pct.coerceIn(0, 100) }
    }

    // ---- 固件获取 -----------------------------------------------------------

    private fun showFirmware(name: String, data: ByteArray, info: FirmwareInfo, origin: String) {
        app = data
        appInfo = info
        appName = name
        val d = info.desc
        val sb = StringBuilder()
        sb.append("来源: ").append(origin).append('\n')
        sb.append("app 镜像: ").append(data.size).append(" 字节 (").append(fmtSize(data.size)).append(")\n")
        if (d != null) {
            sb.append("项目: ").append(d.project).append('\n')
            sb.append("版本: ").append(d.version).append("   编译: ").append(d.date).append(' ').append(d.time).append('\n')
        }
        sb.append("芯片: ").append(if (info.chipId == EspImage.CHIP_ESP32C3) "ESP32-C3" else "chip id ${info.chipId}(不是 ESP32-C3!)").append('\n')
        sb.append("完整性: ").append(info.verifyError ?: "校验通过").append('\n')
        for (n in info.notes) sb.append("· ").append(n).append('\n')
        fwInfo.text = sb.toString().trimEnd()
        rebuildSlots()
        refreshButtons()
    }

    private fun load(name: String, raw: ByteArray, origin: String) {
        val info = Firmware.analyze(raw)
        val extracted = Firmware.extractApp(raw, info)
        showFirmware(name, extracted, info, origin)
        log("已载入 $name: ${info.kind}, app ${extracted.size} 字节")
    }

    private fun onDownload() {
        val link = linkInput.text.toString().trim()
        if (link.isEmpty()) {
            log("请先粘贴玩法链接")
            return
        }
        val base = baseInput.text.toString().trim().ifEmpty { PlayApi.DEFAULT_BASE }.trimEnd('/')
        scope.launch {
            setBusy(true)
            updateFlashProgress(0)
            try {
                val saved = withContext(Dispatchers.IO) {
                    val fw = PlayApi.resolve(base, link) { m -> log(m) }
                    val name = PlayApi.sanitize(fw.title)
                    log("玩法: ${fw.title}")
                    log("下载: ${fw.url}")
                    var last = -1
                    val merged = PlayApi.download(fw.url) { done, total ->
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != last) {
                                last = pct
                                updateFlashProgress(pct)
                            }
                        }
                    }
                    val got = PlayApi.sha256Hex(merged)
                    log("SHA-256: $got")
                    if (fw.sha256 != null) {
                        if (got != fw.sha256) throw IllegalStateException("SHA-256 校验失败!下载的文件可能损坏,请重试。")
                        log("SHA-256 校验通过。")
                    } else {
                        log("平台未提供 SHA-256,跳过校验。")
                    }
                    val info = Firmware.analyze(merged)
                    val extracted = Firmware.extractApp(merged, info)
                    val dir = getExternalFilesDir(null) ?: filesDir
                    File(dir, "$name-merged.bin").writeBytes(merged)
                    File(dir, "$name-app.bin").writeBytes(extracted)
                    log("已保存到: ${dir.absolutePath}")
                    Triple(name, extracted, info)
                }
                showFirmware(saved.first, saved.second, saved.third, "玩法链接")
            } catch (e: Throwable) {
                log("✘ ${e.message ?: e.toString()}")
            } finally {
                updateFlashProgress(0)
                setBusy(false)
            }
        }
    }

    private fun onPick() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_PICK)
    }

    private fun onExport() {
        val data = app ?: return
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, "$appName-app.bin")
        }
        pendingExport = data
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_EXPORT)
    }

    private var pendingExport: ByteArray? = null

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri: Uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_PICK -> scope.launch {
                setBusy(true)
                try {
                    val (name, raw) = withContext(Dispatchers.IO) {
                        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: throw IllegalStateException("无法读取所选文件")
                        val display = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "local"
                        Pair(PlayApi.sanitize(display), bytes)
                    }
                    load(name, raw, "本地文件")
                } catch (e: Throwable) {
                    log("✘ ${e.message ?: e.toString()}")
                } finally {
                    setBusy(false)
                }
            }
            REQ_EXPORT -> scope.launch {
                val bytes = pendingExport ?: return@launch
                try {
                    withContext(Dispatchers.IO) {
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                            ?: throw IllegalStateException("无法写入所选位置")
                    }
                    log("已导出 app.bin (${bytes.size} 字节)")
                } catch (e: Throwable) {
                    log("✘ ${e.message ?: e.toString()}")
                }
            }
        }
    }

    // ---- 设备 ---------------------------------------------------------------

    private fun closeSession() {
        val s = session ?: return
        session = null
        try { s.port.close() } catch (e: Exception) { /* ignore */ }
        try { s.connection.close() } catch (e: Exception) { /* ignore */ }
    }

    private suspend fun awaitPermission(device: UsbDevice): Boolean {
        if (usb.hasPermission(device)) return true
        val wait = CompletableDeferred<Boolean>()
        permissionWait = wait
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags)
        usb.requestPermission(device, pi)
        return wait.await()
    }

    /** 找到并打开设备的串口(必要时请求 USB 权限)。 */
    private suspend fun ensureSession(): Session {
        session?.let { return it }
        val prober = UsbSerialIo.prober()
        val device = usb.deviceList.values.firstOrNull { prober.probeDevice(it) != null }
            ?: throw IllegalStateException("没有发现设备。请用 OTG 线把手机和 AI Passport 连好;若仍无反应,先断开,按住 BOOT 键再接上 USB。")
        log("发现 USB 设备 ${hex(device.vendorId)}:${hex(device.productId)}")
        if (!awaitPermission(device)) throw IllegalStateException("未授予 USB 权限")
        val driver = prober.probeDevice(device)
            ?: throw IllegalStateException("该 USB 设备不是串口设备")
        val conn = usb.openDevice(driver.device) ?: throw IllegalStateException("无法打开 USB 设备")
        val port = driver.ports[0]
        try {
            port.open(conn)
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        } catch (e: Exception) {
            conn.close()
            throw e
        }
        return Session(conn, port).also { session = it }
    }

    private fun onConnect() {
        scope.launch {
            setBusy(true)
            try {
                val md5 = withContext(Dispatchers.IO) {
                    val s = ensureSession()
                    val loader = EspLoader(UsbSerialIo(s.port)) { m -> log(m) }
                    loader.connect()
                    if (!loader.isEsp32c3()) log("⚠ 未能确认芯片型号为 ESP32-C3")
                    loader.attachFlash()
                    loader.md5Region(Layouts.TABLE_OFFSET, Layouts.TABLE_BYTES)
                }
                val found = Layouts.byMd5(md5)
                if (found != null) {
                    layout = found
                    layoutSource = "设备分区表自动识别"
                    deviceInfo.text = "已连接 · 布局: ${found.title}" + (if (found.verified) "" else "(哈希按电脑版常量重建,未经真机验证)")
                    log("识别到布局: ${found.title}")
                    rebuildSlots()
                } else {
                    deviceInfo.text = "已连接 · 无法识别分区布局(分区表 MD5 $md5)。请手动选择布局;如与已知布局都不同,请把这个 MD5 发给开发者。"
                    layoutSource = "手动选择(设备布局未识别)"
                    log("⚠ 分区表 MD5=$md5 不在已知布局里")
                }
            } catch (e: Throwable) {
                deviceInfo.text = "连接失败"
                log("✘ ${e.message ?: e.toString()}")
                closeSession()
            } finally {
                setBusy(false)
            }
        }
    }

    // ---- 刷入 ---------------------------------------------------------------

    private fun selectedSlot(): Slot? = slotIds[slotGroup.checkedRadioButtonId]

    private fun onFlash() {
        val data = app ?: return
        val info = appInfo ?: return
        val slot = selectedSlot()
        if (slot == null) {
            log("请先选择一个槽位")
            return
        }
        if (info.chipId != EspImage.CHIP_ESP32C3) {
            log("✘ 这个镜像不是 ESP32-C3 的,已拒绝刷入")
            return
        }
        if (info.verifyError != null) {
            log("✘ 镜像完整性校验未通过(${info.verifyError}),已拒绝刷入")
            return
        }
        if (data.size > slot.size) {
            log("✘ 固件 ${fmtSize(data.size)} 超过槽位容量 ${fmtSize(slot.size)}")
            return
        }
        val msg = "把「$appName」(${fmtSize(data.size)})写入 ${slot.label}\n" +
            "地址 ${hex(slot.offset)} ~ ${hex(slot.offset + data.size)}\n" +
            "布局: ${layout.title}(${layoutSource})\n\n" +
            "只改写这一个槽位,不碰切换器和另一个槽位。刷写期间不要拔线。"
        AlertDialog.Builder(this)
            .setTitle("确认刷入")
            .setMessage(msg)
            .setPositiveButton("刷入") { _, _ -> runFlash(data, slot, layout) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun runFlash(data: ByteArray, slot: Slot, chosen: SlotLayout) {
        val force = forceCheck.isChecked
        scope.launch {
            setBusy(true)
            updateFlashProgress(0)
            try {
                withContext(Dispatchers.IO) {
                    val s = ensureSession()
                    val loader = EspLoader(UsbSerialIo(s.port)) { m -> log(m) }
                    loader.connect()
                    if (!loader.isEsp32c3()) {
                        if (force) log("⚠ 未能确认芯片为 ESP32-C3,按高级选项继续")
                        else throw IllegalStateException("未能确认芯片为 ESP32-C3,已中止(可勾选高级选项忽略)")
                    }
                    loader.attachFlash()

                    // 写之前再核对一次设备分区表,避免按错布局写到别处
                    val md5 = try {
                        loader.md5Region(Layouts.TABLE_OFFSET, Layouts.TABLE_BYTES)
                    } catch (e: EspException) {
                        if (force && e.message?.contains("0x64") == true) {
                            log("⚠ 分区表 MD5 读取失败(0x64),按高级选项跳过核对并写入「${chosen.title}」")
                            null
                        } else {
                            throw e
                        }
                    }
                    if (md5 != null) {
                        val detected = Layouts.byMd5(md5)
                        if (detected == null) {
                            if (!force) {
                                throw IllegalStateException("无法识别设备的分区布局(分区表 MD5 $md5),为避免写错位置已中止。可勾选高级选项强制写入。")
                            }
                            log("⚠ 分区布局未识别,按所选布局「${chosen.title}」强制写入")
                        } else if (detected.id != chosen.id) {
                            throw IllegalStateException("设备分区布局是「${detected.title}」,与所选「${chosen.title}」不一致,已中止。请在布局里改选后重试。")
                        } else {
                            log("布局核对通过: ${detected.title}")
                        }
                    }

                    log("写入 ${slot.label} @${hex(slot.offset)},${data.size} 字节…")
                    var last = -1
                    loader.flash(slot.offset, data) { done, total ->
                        val pct = (done.toLong() * 100 / total).toInt()
                        if (pct != last) {
                            last = pct
                            updateFlashProgress(pct)
                        }
                    }
                    updateFlashProgress(100)
                    loader.verify(slot.offset, data)
                    loader.hardReset()
                }
                log("✔ 刷入完成:${slot.label}。设备已复位,可在切换器菜单里选择它。")
            } catch (e: Throwable) {
                log("✘ 刷入失败:${e.message ?: e.toString()}")
            } finally {
                closeSession()
                updateFlashProgress(0)
                setBusy(false)
            }
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.aipassport.flasher.USB_PERMISSION"
        private const val REQ_PICK = 1001
        private const val REQ_EXPORT = 1002
    }
}