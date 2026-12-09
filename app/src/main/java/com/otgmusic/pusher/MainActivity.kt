package com.otgmusic.pusher

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.otgmusic.pusher.databinding.ActivityMainBinding
import com.otgmusic.pusher.databinding.ViewStatusRowBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class LinkMode { MASS_STORAGE, MTP, AUDIO_DAC, OTHER }

private enum class Tab { CONNECT, FILES, PUSH }

private enum class Level { OK, WARN, ERR, IDLE }

private data class PushSummary(val copied: Int, val failed: Int, val error: String? = null)

/** Ảnh chụp tiến trình để cập nhật giao diện. */
private class Snap(
    val index: Int,
    val count: Int,
    val name: String,
    val doneBytes: Long,
    val totalBytes: Long,
    val copied: Int,
    val failed: Int,
    val startMs: Long
)

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.otgmusic.pusher.USB_PERMISSION"
        private const val PREFS = "otg_music_prefs"
        private const val KEY_TREE_URI = "tree_uri"

        private val AUDIO_EXT = setOf(
            "mp3", "flac", "wav", "m4a", "aac", "ogg", "oga", "opus", "wma", "ape",
            "alac", "dsf", "dff", "aif", "aiff", "mka", "wv", "m4b", "mp2", "tta"
        )
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbManager: UsbManager
    private lateinit var adapter: MusicAdapter
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    private val audioPermission: String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private val items = ArrayList<MusicItem>()

    private var currentTab = Tab.CONNECT
    private var targetTreeUri: Uri? = null
    private var targetName: String = ""
    private var targetWritable = false
    private var pushJob: Job? = null
    private var pushing = false
    private var scanning = false
    private val askedUsb = mutableSetOf<String>()
    private val logLines = ArrayDeque<String>()

    // ---------------------------------------------------------------- receivers

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val d = intent.usbDevice()
                    log("🔌 Vừa cắm: ${if (d != null) describe(d) else "thiết bị không rõ"}")
                    refreshAll(requestUsb = true)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val d = intent.usbDevice()
                    log("⏏️ Vừa rút: ${if (d != null) describe(d) else "thiết bị không rõ"}")
                    askedUsb.clear()
                    refreshAll()
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    log(if (granted) "Đã được cấp quyền USB" else "Quyền USB bị từ chối")
                    refreshAll(requestUsb = true)
                }
                Intent.ACTION_MEDIA_MOUNTED -> {
                    log("💾 Ổ ngoài đã được mount")
                    refreshAll()
                }
                Intent.ACTION_MEDIA_UNMOUNTED,
                Intent.ACTION_MEDIA_EJECT,
                Intent.ACTION_MEDIA_REMOVED,
                Intent.ACTION_MEDIA_BAD_REMOVAL -> {
                    log("💾 Ổ ngoài đã ngắt kết nối")
                    refreshAll()
                }
            }
        }
    }

    // ---------------------------------------------------------------- launchers

    private val requestAudio =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            log(if (granted) "Đã cấp quyền đọc nhạc" else "Chưa cấp quyền đọc nhạc (không bắt buộc)")
            askedUsb.clear()
            refreshAll(requestUsb = true)
        }

    private val pickTarget =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) onTargetPicked(uri) else log("Bạn đã huỷ chọn máy nghe nhạc")
        }

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) addFiles(uris) else log("Bạn đã huỷ chọn file")
        }

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) addFolder(uri) else log("Bạn đã huỷ chọn thư mục")
        }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        prefs.getString(KEY_TREE_URI, null)?.let { targetTreeUri = Uri.parse(it) }

        adapter = MusicAdapter(items, ::onSelectionChanged, ::removeAt)
        binding.pageFiles.rvFiles.layoutManager = LinearLayoutManager(this)
        binding.pageFiles.rvFiles.adapter = adapter

        binding.bottomNav.setOnItemSelectedListener {
            when (it.itemId) {
                R.id.nav_connect -> showTab(Tab.CONNECT)
                R.id.nav_files -> showTab(Tab.FILES)
                R.id.nav_push -> showTab(Tab.PUSH)
            }
            true
        }

        val c = binding.pageConnect
        c.btnPermission.setOnClickListener { onGrantClicked() }
        c.btnScan.setOnClickListener { onScanClicked() }
        c.btnPickTarget.setOnClickListener {
            log("Chọn ổ/thư mục của máy nghe nhạc, rồi bấm \"Sử dụng thư mục này\"")
            pickTarget.launch(null)
        }
        c.etSubFolder.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = updatePushSummary()
        })

        val f = binding.pageFiles
        f.btnAddFiles.setOnClickListener {
            val types = if (f.cbAllFiles.isChecked) arrayOf("*/*")
            else arrayOf("audio/*", "application/ogg")
            pickFiles.launch(types)
        }
        f.btnAddFolder.setOnClickListener {
            log("Chọn thư mục nhạc trong điện thoại")
            pickFolder.launch(null)
        }
        f.btnToggleAll.setOnClickListener {
            val allChecked = items.isNotEmpty() && items.all { it.checked }
            items.forEach { it.checked = !allChecked }
            adapter.notifyDataSetChanged()
            onSelectionChanged()
        }
        f.btnClearAll.setOnClickListener {
            items.clear()
            adapter.notifyDataSetChanged()
            onSelectionChanged()
        }

        val p = binding.pagePush
        p.btnPush.setOnClickListener { startPush() }
        p.btnCancel.setOnClickListener { pushJob?.cancel() }

        showTab(Tab.CONNECT)
        log("Sẵn sàng (Android ${Build.VERSION.RELEASE}). Cắm máy nghe nhạc qua cáp OTG.")
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val d = i.usbDevice()
            log("Mở app do cắm: ${if (d != null) describe(d) else "thiết bị USB"}")
            refreshAll(requestUsb = true)
        }
    }

    override fun onStart() {
        super.onStart()
        val usbFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        ContextCompat.registerReceiver(this, usbReceiver, usbFilter, ContextCompat.RECEIVER_EXPORTED)

        val mediaFilter = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        ContextCompat.registerReceiver(this, usbReceiver, mediaFilter, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    // ---------------------------------------------------------------- tabs

    private fun showTab(tab: Tab) {
        currentTab = tab
        binding.pageConnect.root.visibility = if (tab == Tab.CONNECT) View.VISIBLE else View.GONE
        binding.pageFiles.root.visibility = if (tab == Tab.FILES) View.VISIBLE else View.GONE
        binding.pagePush.root.visibility = if (tab == Tab.PUSH) View.VISIBLE else View.GONE
        if (tab == Tab.PUSH) updatePushSummary()
    }

    // ---------------------------------------------------------------- button handlers

    private fun onGrantClicked() {
        val audioGranted = ContextCompat.checkSelfPermission(this, audioPermission) ==
            PackageManager.PERMISSION_GRANTED
        if (!audioGranted) {
            requestAudio.launch(audioPermission)
        } else {
            askedUsb.clear()
            if (usbManager.deviceList.isEmpty()) {
                log("Chưa có thiết bị USB để cấp quyền — hãy cắm máy nghe nhạc qua OTG")
            }
            refreshAll(requestUsb = true)
        }
    }

    private fun onScanClicked() {
        askedUsb.clear()
        val devices = usbManager.deviceList.values
        log(
            if (devices.isEmpty()) "Quét: chưa thấy thiết bị USB nào"
            else "Quét: thấy ${devices.size} thiết bị — " + devices.joinToString { describe(it) }
        )
        refreshAll(requestUsb = true)
    }

    private fun onTargetPicked(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            log("Không lưu được quyền thư mục: ${e.message}")
        }
        targetTreeUri = uri
        prefs.edit().putString(KEY_TREE_URI, uri.toString()).apply()
        log("Đã chọn máy nghe nhạc đích")
        refreshAll()
    }

    // ---------------------------------------------------------------- file list

    private fun addFiles(uris: List<Uri>) {
        scanning = true
        updateButtons()
        lifecycleScope.launch {
            val metas = withContext(Dispatchers.IO) { uris.map { queryMeta(it) } }
            val added = mergeItems(metas)
            log("Đã thêm $added file (${uris.size - added} file trùng bị bỏ qua)")
            scanning = false
            onListChanged()
        }
    }

    private fun addFolder(tree: Uri) {
        scanning = true
        updateButtons()
        log("Đang quét thư mục…")
        val allTypes = binding.pageFiles.cbAllFiles.isChecked
        lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                val out = ArrayList<MusicItem>()
                val root = DocumentFile.fromTreeUri(this@MainActivity, tree)
                if (root != null) walk(root, root.name.orEmpty(), allTypes, out, 0)
                out
            }
            val added = mergeItems(found)
            log(
                if (found.isEmpty()) "Không tìm thấy file nhạc nào trong thư mục"
                else "Đã thêm $added file từ thư mục (${found.size - added} file trùng bị bỏ qua)"
            )
            scanning = false
            onListChanged()
        }
    }

    private suspend fun walk(
        dir: DocumentFile,
        rel: String,
        allTypes: Boolean,
        out: MutableList<MusicItem>,
        depth: Int
    ) {
        currentCoroutineContext().ensureActive()
        if (depth > 8) return
        for (f in dir.listFiles()) {
            val name = f.name ?: continue
            if (f.isDirectory) {
                walk(f, if (rel.isEmpty()) name else "$rel/$name", allTypes, out, depth + 1)
            } else if (f.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (allTypes || ext in AUDIO_EXT) {
                    out += MusicItem(f.uri, name, f.length(), rel)
                }
            }
        }
    }

    /** Thêm vào danh sách những mục chưa có, trả về số mục thực sự được thêm. */
    private fun mergeItems(newItems: List<MusicItem>): Int {
        val existing = items.map { it.uri.toString() }.toHashSet()
        var added = 0
        for (m in newItems) {
            if (existing.add(m.uri.toString())) {
                items.add(m)
                added++
            }
        }
        return added
    }

    private fun removeAt(pos: Int) {
        if (pos in items.indices && !pushing) {
            items.removeAt(pos)
            adapter.notifyItemRemoved(pos)
            onSelectionChanged()
        }
    }

    private fun onListChanged() {
        adapter.notifyDataSetChanged()
        onSelectionChanged()
    }

    private fun onSelectionChanged() {
        updateFilesSummary()
        updatePushSummary()
        updateButtons()
    }

    private fun updateFilesSummary() {
        val f = binding.pageFiles
        val checked = items.filter { it.checked }
        val checkedBytes = checked.sumOf { it.size.coerceAtLeast(0L) }
        val totalBytes = items.sumOf { it.size.coerceAtLeast(0L) }

        f.tvSummary.text = "Đã chọn ${checked.size} / ${items.size} file"
        val ext = checked
            .groupingBy { it.name.substringAfterLast('.', "?").uppercase(Locale.ROOT) }
            .eachCount()
            .entries.sortedByDescending { it.value }
            .take(5)
            .joinToString(" · ") { "${it.key}×${it.value}" }
        f.tvSummary2.text = buildString {
            append("Dung lượng chọn: ${Formatter.formatFileSize(this@MainActivity, checkedBytes)}")
            append(" / ${Formatter.formatFileSize(this@MainActivity, totalBytes)}")
            if (ext.isNotEmpty()) append("\n$ext")
        }
        f.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE

        val badge = binding.bottomNav.getOrCreateBadge(R.id.nav_files)
        if (checked.isEmpty()) {
            binding.bottomNav.removeBadge(R.id.nav_files)
        } else {
            badge.isVisible = true
            badge.number = checked.size
        }
    }

    // ---------------------------------------------------------------- status

    private fun refreshAll(requestUsb: Boolean = false) {
        refreshConnectStatus(requestUsb)
        refreshTargetStatus()
        updateFilesSummary()
        updatePushSummary()
        updateButtons()
    }

    private fun setRow(row: ViewStatusRowBinding, level: Level, title: String, detail: String) {
        val color = ContextCompat.getColor(
            this,
            when (level) {
                Level.OK -> R.color.ok_green
                Level.WARN -> R.color.warn_orange
                Level.ERR -> R.color.err_red
                Level.IDLE -> R.color.idle_grey
            }
        )
        row.dot.backgroundTintList = ColorStateList.valueOf(color)
        row.tvTitle.text = title
        row.tvDetail.text = detail
    }

    private fun refreshConnectStatus(requestUsb: Boolean) {
        val c = binding.pageConnect
        val hasHost = packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        val devices = usbManager.deviceList.values.toList()
        val volumes = removableVolumes()
        val audio = ContextCompat.checkSelfPermission(this, audioPermission) ==
            PackageManager.PERMISSION_GRANTED
        val usbGranted = devices.count { usbManager.hasPermission(it) }

        // Hàng 1: OTG
        when {
            !hasHost -> setRow(
                c.rowOtg, Level.ERR, "OTG: không hỗ trợ",
                "Điện thoại này không có USB Host nên không dùng được cáp OTG."
            )
            devices.isEmpty() -> setRow(
                c.rowOtg, Level.WARN, "OTG: sẵn sàng, chưa có thiết bị",
                "Cắm máy nghe nhạc bằng cáp OTG rồi bấm \"Quét lại\"."
            )
            else -> setRow(
                c.rowOtg, Level.OK, "OTG: đã kết nối ${devices.size} thiết bị USB",
                devices.joinToString("\n") { describe(it) }
            )
        }

        // Hàng 2: quyền
        val permLevel = when {
            audio && (devices.isEmpty() || usbGranted == devices.size) -> Level.OK
            else -> Level.WARN
        }
        setRow(
            c.rowPerm, permLevel, "Quyền truy cập",
            buildString {
                append(if (audio) "✅ Đọc nhạc: đã cấp" else "⚠️ Đọc nhạc: chưa cấp (không bắt buộc)")
                append("\n")
                append(
                    when {
                        devices.isEmpty() -> "ℹ️ USB: chưa có thiết bị"
                        usbGranted == devices.size -> "✅ USB: $usbGranted/${devices.size} thiết bị đã cấp"
                        else -> "⚠️ USB: $usbGranted/${devices.size} thiết bị đã cấp — bấm \"Cấp quyền\""
                    }
                )
                append("\n")
                append(if (targetTreeUri != null) "✅ Ghi vào máy nghe nhạc: đã chọn" else "⚠️ Ghi vào máy nghe nhạc: chưa chọn đích")
            }
        )

        // Hàng 3: máy nghe nhạc
        val modes = devices.map { classify(it) }
        val usable = modes.any { it == LinkMode.MASS_STORAGE || it == LinkMode.MTP } ||
            volumes.any { it.second }
        val dacOnly = devices.isNotEmpty() && modes.all { it == LinkMode.AUDIO_DAC }
        when {
            usable -> setRow(
                c.rowPlayer, Level.OK, "Máy nghe nhạc: đã nhận",
                buildString {
                    devices.forEach { append("• ${describe(it)}: ${modeText(classify(it))}\n") }
                    volumes.forEach { append("• Ổ ${it.first}\n") }
                }.trim()
            )
            dacOnly -> setRow(
                c.rowPlayer, Level.WARN, "Máy nghe nhạc: đang ở chế độ USB DAC",
                "Không copy file được. Trên máy nghe nhạc hãy chuyển sang USB Storage hoặc MTP."
            )
            devices.isNotEmpty() -> setRow(
                c.rowPlayer, Level.WARN, "Máy nghe nhạc: chưa rõ chế độ",
                "Trên máy nghe nhạc hãy bật USB Storage hoặc MTP rồi cắm lại."
            )
            else -> setRow(
                c.rowPlayer, Level.IDLE, "Máy nghe nhạc: chưa nhận",
                "Chưa thấy thiết bị nào."
            )
        }

        // Chi tiết thiết bị
        c.tvDeviceDetails.text = buildDeviceDetails(devices, volumes)

        binding.toolbar.subtitle = when {
            !hasHost -> "Máy không hỗ trợ OTG"
            devices.isEmpty() -> "Chưa có thiết bị USB"
            else -> "OTG: ${devices.size} thiết bị"
        }

        if (requestUsb) {
            devices.firstOrNull { !usbManager.hasPermission(it) && askedUsb.add(it.deviceName) }
                ?.let { requestUsbPermission(it) }
        }
    }

    private fun buildDeviceDetails(
        devices: List<UsbDevice>,
        volumes: List<Pair<String, Boolean>>
    ): String {
        if (devices.isEmpty() && volumes.isEmpty()) {
            return "Chưa có thiết bị USB nào.\nCắm máy nghe nhạc bằng cáp OTG, thông tin chi tiết sẽ hiện ở đây."
        }
        val sb = StringBuilder()
        devices.forEachIndexed { i, d ->
            if (i > 0) sb.append("\n")
            sb.append("■ Thiết bị ${i + 1}: ${safe { d.productName } ?: d.deviceName}\n")
            sb.append("  Hãng       : ${safe { d.manufacturerName } ?: "?"}\n")
            sb.append("  VID:PID    : %04X:%04X\n".format(d.vendorId, d.productId))
            sb.append("  Đường dẫn  : ${d.deviceName}\n")
            sb.append("  Lớp thiết bị: ${className(d.deviceClass)}\n")
            safe { d.version }?.let { sb.append("  USB version: $it\n") }
            safe { d.serialNumber }?.let { sb.append("  Serial     : $it\n") }
            safe { d.getConfiguration(0).maxPower }?.let { sb.append("  Điện tối đa: ${it * 2} mA\n") }
            sb.append("  Quyền USB  : ${if (usbManager.hasPermission(d)) "đã cấp" else "chưa cấp"}\n")
            sb.append("  Chế độ     : ${modeText(classify(d))}\n")
            for (n in 0 until d.interfaceCount) {
                val itf = d.getInterface(n)
                sb.append("  Giao diện $n : ${className(itf.interfaceClass)}")
                safe { itf.name }?.let { sb.append(" ($it)") }
                sb.append("\n")
            }
        }
        if (volumes.isNotEmpty()) {
            if (devices.isNotEmpty()) sb.append("\n")
            volumes.forEach {
                sb.append("■ Ổ ${it.first}\n")
            }
        }
        return sb.toString().trimEnd()
    }

    private fun refreshTargetStatus() {
        val c = binding.pageConnect
        val uri = targetTreeUri
        if (uri == null) {
            targetWritable = false
            targetName = ""
            setRow(c.rowTarget, Level.IDLE, "Chưa chọn đích", "Bấm \"Chọn máy nghe nhạc\" bên dưới.")
            updatePushSummary()
            updateButtons()
            return
        }
        lifecycleScope.launch {
            val (ok, name) = withContext(Dispatchers.IO) {
                try {
                    val d = DocumentFile.fromTreeUri(this@MainActivity, uri)
                    val writable = d != null && d.exists() && d.canWrite()
                    writable to (d?.name ?: "?")
                } catch (e: Exception) {
                    false to "?"
                }
            }
            targetWritable = ok
            targetName = name
            if (ok) {
                setRow(c.rowTarget, Level.OK, "Đích: $name", "Ghi được. Sẵn sàng đẩy file.")
            } else {
                setRow(
                    c.rowTarget, Level.WARN, "Đích: $name",
                    "Không truy cập được. Cắm lại máy nghe nhạc hoặc chọn lại."
                )
            }
            updatePushSummary()
            updateButtons()
        }
    }

    private fun updatePushSummary() {
        val p = binding.pagePush
        val checked = items.filter { it.checked }
        val bytes = checked.sumOf { it.size.coerceAtLeast(0L) }
        val sub = binding.pageConnect.etSubFolder.text.toString().trim()

        p.tvPushTarget.text =
            if (targetTreeUri == null) "Đích: chưa chọn"
            else "Đích: $targetName" + if (sub.isNotEmpty()) " / $sub" else ""
        p.tvPushFiles.text =
            "${checked.size} file · ${Formatter.formatFileSize(this, bytes)}"
        p.tvReady.text = buildString {
            append(if (targetWritable) "✅ Đích ghi được" else "❌ Đích chưa sẵn sàng (tab Kết nối)")
            append("\n")
            append(if (checked.isNotEmpty()) "✅ Có file được chọn" else "❌ Chưa chọn file nào (tab Nhạc)")
        }
    }

    private fun updateButtons() {
        val checkedCount = items.count { it.checked }
        val busy = pushing || scanning
        binding.pagePush.btnPush.isEnabled = !busy && targetWritable && checkedCount > 0
        binding.pagePush.btnCancel.isEnabled = pushing
        binding.pageFiles.btnAddFiles.isEnabled = !busy
        binding.pageFiles.btnAddFolder.isEnabled = !busy
        binding.pageFiles.btnToggleAll.isEnabled = !pushing && items.isNotEmpty()
        binding.pageFiles.btnClearAll.isEnabled = !pushing && items.isNotEmpty()
        binding.pageConnect.btnPickTarget.isEnabled = !pushing
    }

    // ---------------------------------------------------------------- USB helpers

    private fun requestUsbPermission(device: UsbDevice) {
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
        log("Xin quyền USB cho ${describe(device)}")
        usbManager.requestPermission(device, pi)
    }

    private fun classify(d: UsbDevice): LinkMode {
        val interfaces = (0 until d.interfaceCount).map { d.getInterface(it) }
        if (interfaces.any { it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE }) {
            return LinkMode.MASS_STORAGE
        }
        if (interfaces.any {
                it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE ||
                    (safe { it.name } ?: "").contains("MTP", ignoreCase = true)
            }
        ) {
            return LinkMode.MTP
        }
        if (interfaces.any { it.interfaceClass == UsbConstants.USB_CLASS_AUDIO }) {
            return LinkMode.AUDIO_DAC
        }
        return LinkMode.OTHER
    }

    private fun modeText(m: LinkMode): String = when (m) {
        LinkMode.MASS_STORAGE -> "ổ đĩa USB (Mass Storage) ✅"
        LinkMode.MTP -> "MTP / truyền file ✅"
        LinkMode.AUDIO_DAC -> "USB DAC (không copy file được)"
        LinkMode.OTHER -> "chưa rõ chế độ"
    }

    private fun className(c: Int): String = when (c) {
        UsbConstants.USB_CLASS_AUDIO -> "Audio"
        UsbConstants.USB_CLASS_COMM -> "CDC"
        UsbConstants.USB_CLASS_HID -> "HID"
        UsbConstants.USB_CLASS_STILL_IMAGE -> "Still Image / MTP"
        UsbConstants.USB_CLASS_PRINTER -> "Printer"
        UsbConstants.USB_CLASS_MASS_STORAGE -> "Mass Storage"
        UsbConstants.USB_CLASS_HUB -> "Hub"
        UsbConstants.USB_CLASS_CDC_DATA -> "CDC Data"
        UsbConstants.USB_CLASS_VENDOR_SPEC -> "Vendor"
        0 -> "Theo giao diện"
        else -> "0x%02X".format(c)
    }

    private fun describe(d: UsbDevice): String {
        val name = safe { d.productName } ?: d.deviceName
        return "%s [%04X:%04X]".format(name, d.vendorId, d.productId)
    }

    /** Trả về danh sách (mô tả, đã mount) cho các ổ tháo rời. */
    private fun removableVolumes(): List<Pair<String, Boolean>> {
        val sm = getSystemService(Context.STORAGE_SERVICE) as StorageManager
        return sm.storageVolumes
            .filter { it.isRemovable }
            .map {
                val mounted = it.state == android.os.Environment.MEDIA_MOUNTED
                "${it.getDescription(this)} (${if (mounted) "đã mount" else it.state})" to mounted
            }
    }

    private inline fun <T> safe(block: () -> T): T? =
        try {
            block()
        } catch (e: Exception) {
            null
        }

    @Suppress("DEPRECATION")
    private fun Intent.usbDevice(): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    // ---------------------------------------------------------------- push files

    private fun startPush() {
        val tree = targetTreeUri ?: return
        val idx = items.indices.filter { items[it].checked }
        if (idx.isEmpty()) return
        val queue = idx.map { items[it] }
        val sub = binding.pageConnect.etSubFolder.text.toString().trim()

        items.forEach {
            it.state = ItemState.PENDING
            it.progress = 0
            it.error = null
        }
        pushing = true
        adapter.locked = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val p = binding.pagePush
        p.progressOverall.progress = 0
        p.tvPercent.text = "0%"
        p.tvCurrent.text = "Đang chuẩn bị…"
        p.tvCounts.text = ""
        p.tvBytes.text = ""
        p.tvSpeed.text = ""
        log("▶️ Bắt đầu đẩy ${queue.size} file" + if (sub.isNotEmpty()) " vào \"$sub\"" else "")
        updateButtons()

        pushJob = lifecycleScope.launch {
            try {
                val s = withContext(Dispatchers.IO) { doPush(tree, sub, idx, queue) }
                p.tvCurrent.text = if (s.error != null) "Không thực hiện được" else "Hoàn tất"
                if (s.error == null) {
                    p.progressOverall.progress = 1000
                    p.tvPercent.text = "100%"
                }
                val msg = "Xong: ${s.copied} đã chép, ${s.failed} lỗi" + (s.error?.let { " — $it" } ?: "")
                log(msg)
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            } catch (e: CancellationException) {
                p.tvCurrent.text = "Đã dừng"
                log("⏹️ Đã dừng việc đẩy file")
                throw e
            } finally {
                pushing = false
                adapter.locked = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                updateButtons()
            }
        }
    }

    private suspend fun doPush(
        tree: Uri,
        subFolder: String,
        idx: List<Int>,
        queue: List<MusicItem>
    ): PushSummary {
        val root = DocumentFile.fromTreeUri(this, tree)
        if (root == null || !root.canWrite()) {
            return PushSummary(0, queue.size, "Không ghi được vào máy nghe nhạc, hãy chọn lại ở tab Kết nối")
        }
        val baseDir = resolveDir(root, subFolder)
            ?: return PushSummary(0, queue.size, "Không tạo được thư mục \"$subFolder\"")

        val dirCache = HashMap<String, DocumentFile>()
        dirCache[""] = baseDir

        val total = queue.sumOf { it.size.coerceAtLeast(0L) }
        val start = SystemClock.elapsedRealtime()
        var doneBytes = 0L
        var copied = 0
        var failed = 0
        var lastUi = 0L

        for ((i, item) in queue.withIndex()) {
            currentCoroutineContext().ensureActive()
            val pos = idx[i]
            val base = doneBytes
            val okSoFar = copied
            val failSoFar = failed

            ui {
                item.state = ItemState.COPYING
                item.progress = 0
                adapter.notifyItemChanged(pos)
                render(Snap(i, queue.size, item.name, base, total, okSoFar, failSoFar, start))
            }
            try {
                val dir = dirCache.getOrPut(item.relDir) {
                    resolveDir(baseDir, item.relDir)
                        ?: throw IOException("Không tạo được thư mục \"${item.relDir}\"")
                }
                copyOne(item, dir) { bytes ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUi > 150) {
                        lastUi = now
                        val pct = if (item.size > 0) (bytes * 100 / item.size).toInt().coerceIn(0, 100) else 0
                        val snap = Snap(i, queue.size, item.name, base + bytes, total, okSoFar, failSoFar, start)
                        ui {
                            item.progress = pct
                            adapter.notifyItemChanged(pos)
                            render(snap)
                        }
                    }
                }
                copied++
                ui {
                    item.state = ItemState.DONE
                    adapter.notifyItemChanged(pos)
                }
                log("✓ ${item.name}")
            } catch (e: CancellationException) {
                ui {
                    item.state = ItemState.PENDING
                    item.progress = 0
                    adapter.notifyItemChanged(pos)
                }
                throw e
            } catch (e: Exception) {
                failed++
                val msg = e.message ?: e.javaClass.simpleName
                ui {
                    item.state = ItemState.ERROR
                    item.error = msg
                    adapter.notifyItemChanged(pos)
                }
                log("✗ ${item.name}: $msg")
            }
            doneBytes += item.size.coerceAtLeast(0L)
        }

        val finalCopied = copied
        val finalFailed = failed
        ui { render(Snap(queue.size, queue.size, "", doneBytes, total, finalCopied, finalFailed, start)) }
        return PushSummary(copied, failed)
    }

    private suspend fun copyOne(item: MusicItem, dir: DocumentFile, onBytes: (Long) -> Unit) {
        dir.findFile(item.name)?.delete()

        val ext = item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val out = dir.createFile(mime, item.name) ?: throw IOException("Không tạo được file đích")

        try {
            val input = contentResolver.openInputStream(item.uri)
                ?: throw IOException("Không mở được file nguồn")
            val pfd = contentResolver.openFileDescriptor(out.uri, "w")
                ?: throw IOException("Không mở được file đích")
            input.use { ins ->
                pfd.use { p ->
                    FileOutputStream(p.fileDescriptor).use { fos ->
                        val buf = ByteArray(256 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = ins.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            total += n
                            onBytes(total)
                        }
                        fos.flush()
                        // Ép ghi xuống thiết bị để rút cáp an toàn; bỏ qua nếu hệ thống không hỗ trợ.
                        try {
                            fos.fd.sync()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            try {
                out.delete()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    /** Tìm hoặc tạo chuỗi thư mục con (cách nhau bằng / hoặc \). Trả về null nếu không tạo được. */
    private fun resolveDir(parent: DocumentFile, path: String): DocumentFile? {
        var dir = parent
        val parts = path.split('/', '\\').map { it.trim() }.filter { it.isNotEmpty() }
        for (part in parts) {
            val existing = dir.findFile(part)
            dir = if (existing != null && existing.isDirectory) existing
            else dir.createDirectory(part) ?: return null
        }
        return dir
    }

    private fun queryMeta(uri: Uri): MusicItem {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size = -1L
        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
            }
        }
        return MusicItem(uri, name, size)
    }

    // ---------------------------------------------------------------- progress rendering

    private fun render(s: Snap) {
        val p = binding.pagePush
        val permille =
            if (s.totalBytes > 0) (s.doneBytes * 1000 / s.totalBytes).toInt().coerceIn(0, 1000)
            else if (s.count > 0) (s.index * 1000 / s.count).coerceIn(0, 1000)
            else 0
        p.progressOverall.progress = permille
        p.tvPercent.text = "${permille / 10}%"
        p.tvCurrent.text = if (s.name.isEmpty()) "Hoàn tất" else s.name
        val shownIndex = minOf(s.index + 1, s.count)
        p.tvCounts.text = "File $shownIndex/${s.count} · đã chép ${s.copied} · lỗi ${s.failed}"
        p.tvBytes.text =
            "${Formatter.formatFileSize(this, s.doneBytes)} / ${Formatter.formatFileSize(this, s.totalBytes)}"

        val elapsed = SystemClock.elapsedRealtime() - s.startMs
        if (elapsed > 1000 && s.doneBytes > 0) {
            val bps = s.doneBytes * 1000 / elapsed
            val remainSec = if (bps > 0) ((s.totalBytes - s.doneBytes).coerceAtLeast(0) / bps) else 0
            p.tvSpeed.text =
                "Tốc độ ${Formatter.formatFileSize(this, bps)}/s · còn khoảng ${formatTime(remainSec)}"
        }
    }

    private fun formatTime(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    // ---------------------------------------------------------------- utils

    private fun ui(block: () -> Unit) = runOnUiThread { block() }

    private fun log(msg: String) = runOnUiThread {
        val t = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        logLines.addLast("[$t] $msg")
        while (logLines.size > 200) logLines.removeFirst()
        binding.pagePush.tvLog.text = logLines.joinToString("\n")
    }
}
