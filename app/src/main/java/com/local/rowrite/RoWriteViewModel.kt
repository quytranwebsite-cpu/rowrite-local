package com.local.rowrite

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.local.rowrite.ble.BleConnectionState
import com.local.rowrite.ble.BleForegroundService
import com.local.rowrite.ble.DeviceInfo
import com.local.rowrite.ble.RoWriteBleManager
import com.local.rowrite.ble.RoWriteDeviceEvent
import com.local.rowrite.ble.RoWriteProtocol
import com.local.rowrite.ble.ScannedBleDevice
import com.local.rowrite.ble.SyncState
import com.local.rowrite.export.BackupHelper
import com.local.rowrite.export.ExportHelper
import com.local.rowrite.export.HandwritingRecognizer
import com.local.rowrite.export.VideoExporter
import com.local.rowrite.model.DEFAULT_NOTEBOOK
import com.local.rowrite.model.DrawTool
import com.local.rowrite.model.InkSettings
import com.local.rowrite.model.InkStroke
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PageStorage
import com.local.rowrite.model.PaperBackground
import com.local.rowrite.model.StrokePoint
import com.local.rowrite.model.isPristine
import com.local.rowrite.sync.FoundPc
import com.local.rowrite.sync.LanSyncClient
import com.local.rowrite.sync.LanSyncException
import com.local.rowrite.sync.LanSyncResult
import com.local.rowrite.sync.PairedPc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** 0 = follow system, 1 = light, 2 = dark */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

data class AppSettings(
    val autoSync: Boolean = true,
    val autoWipeAfterSync: Boolean = false,
    val smoothing: Boolean = true,
    val pressureGamma: Float = 1f,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val defaultBackground: PaperBackground = PaperBackground.PLAIN,
    val fingerDraw: Boolean = true,
    val dynamicColor: Boolean = true,
    val toolbar: List<String> = DEFAULT_TOOLBAR,
    val onboarded: Boolean = false
)

// Items of the drawing toolbar, in the order shown. Items not in the list are hidden.
val DEFAULT_TOOLBAR = listOf("PEN", "HIGHLIGHTER", "ERASER", "SELECT", "UNDO", "REDO")

// One pop-up message (snackbar), optionally with an action such as "Hoàn tác"
data class UiMessage(
    val text: String,
    val actionLabel: String? = null,
    val action: (() -> Unit)? = null
)

/** Wi-Fi sync with the QUYTM ROWRITE Windows app. */
data class LanUiState(
    val paired: PairedPc? = null,
    val busy: Boolean = false,
    val searching: Boolean = false,
    val searched: Boolean = false,
    val found: List<FoundPc> = emptyList(),
    val lastSync: Long = 0L,
    val lastResult: String? = null,
    val error: String? = null
)

data class RoWriteUiState(
    val pages: List<NotePage> = listOf(NotePage(id = 1, title = "Trang 1")),
    val currentPageIndex: Int = 0,
    val activeStroke: InkStroke? = null,
    val tool: DrawTool = DrawTool.PEN,
    val penColorArgb: Long = 0xFF111827,
    val penWidth: Float = 4f,
    val usePressure: Boolean = true,
    val statusBanner: String = "Chưa kết nối bảng RoWrite",
    val lastPointDebug: String = "-",
    /** Number of points shown while replaying the current page, null when not replaying. */
    val replayPoints: Int? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    /** Indices (in the current page) of strokes selected with the lasso. */
    val selection: Set<Int> = emptySet(),
    /** Lasso being drawn, in sensor units (x0, y0, x1, y1, ...). */
    val lasso: List<Float> = emptyList(),
    val notebooks: List<String> = listOf(DEFAULT_NOTEBOOK),
    /** Notebook new pages go into. */
    val activeNotebook: String = DEFAULT_NOTEBOOK,
    /** Long task in progress (video, OCR download...), shown as a progress bar. */
    val busyText: String? = null,
    val busyProgress: Float? = null,
    /** Result of the last handwriting recognition, shown in a dialog. */
    val ocrResult: String? = null
) {
    val currentPage: NotePage
        get() = pages.getOrElse(currentPageIndex) { pages.first() }
}

class RoWriteViewModel(application: Application) : AndroidViewModel(application) {
    val bleManager = RoWriteBleManager.get(application)
    private val storageFile = File(application.filesDir, "rowrite_pages.json")
    private val prefs = application.getSharedPreferences("rowrite_ui", android.content.Context.MODE_PRIVATE)

    private val tombFile = File(application.filesDir, "rowrite_deleted.json")
    private val lanBaseFile = File(application.filesDir, "rowrite_lan_base.json")
    /** Deleted pages (uid -> time), so a deletion reaches the other devices. */
    private val tombstones = HashMap<String, Long>()

    private val _uiState = MutableStateFlow(RoWriteUiState())
    val uiState: StateFlow<RoWriteUiState> = _uiState.asStateFlow()

    val connectionState: StateFlow<BleConnectionState> = bleManager.connectionState
    val scannedDevices: StateFlow<List<ScannedBleDevice>> = bleManager.scannedDevices
    val connectedDeviceName: StateFlow<String?> = bleManager.connectedDeviceName
    val bleLogs: StateFlow<List<String>> = bleManager.logs
    val deviceInfo: StateFlow<DeviceInfo> = bleManager.deviceInfo
    val syncState: StateFlow<SyncState> = bleManager.syncState

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _messages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 16)
    val messages: SharedFlow<UiMessage> = _messages.asSharedFlow()

    // Changes when the pen starts a stroke on the pad (the UI jumps to the editor)
    private val _penActivity = MutableStateFlow(0L)
    val penActivity: StateFlow<Long> = _penActivity.asStateFlow()

    // Changes when pad button 1 or 2 is pressed (the UI gives haptic feedback)
    private val _padPulse = MutableStateFlow(0)
    val padPulse: StateFlow<Int> = _padPulse.asStateFlow()

    private var lowBatteryWarned = false

    // State before the last destructive action (delete page / notebook), for "Hoàn tác"
    private var destructiveSnapshot: Triple<List<NotePage>, List<String>, Int>? = null

    private val currentStrokeBuffer = mutableListOf<StrokePoint>()
    private var lastPenTime = 0L
    private var syncImported = 0
    private var syncSkipped = 0

    // Undo / redo as snapshots of (pageIndex, strokes)
    private val undoStack = ArrayDeque<Pair<Int, List<InkStroke>>>()
    private val redoStack = ArrayDeque<Pair<Int, List<InkStroke>>>()
    private var gestureSnapshotTaken = false

    // Lasso move
    private var movingSelection = false
    private var lastMoveX = 0f
    private var lastMoveY = 0f

    private var replayJob: Job? = null

    // Wi-Fi sync
    private val lanDeviceId: String by lazy {
        prefs.getString("lan_device_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("lan_device_id", it).apply()
        }
    }
    private val lanClient by lazy {
        val name = listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL)
            .filter { !it.isNullOrBlank() }.distinct().joinToString(" ").ifBlank { "Điện thoại Android" }
        LanSyncClient(lanDeviceId, name)
    }
    private val _lan = MutableStateFlow(
        LanUiState(
            paired = PairedPc.fromJson(prefs.getString("lan_pc", null)),
            lastSync = prefs.getLong("lan_last_sync", 0L)
        )
    )
    val lanState: StateFlow<LanUiState> = _lan.asStateFlow()

    init {
        applySettings(_settings.value)
        loadTombstones()
        loadSavedPages()
        _uiState.value = _uiState.value.copy(
            penColorArgb = prefs.getLong("pen_color", 0xFF111827),
            penWidth = prefs.getFloat("pen_width", 4f)
        )
        viewModelScope.launch {
            bleManager.events.collect { event -> handleDeviceEvent(event) }
        }
        viewModelScope.launch {
            bleManager.connectionState.collect { st ->
                val banner = when (st) {
                    BleConnectionState.DISCONNECTED -> "Chưa kết nối bảng RoWrite"
                    BleConnectionState.SCANNING -> "Đang quét tìm RoWrite (RY0201)..."
                    BleConnectionState.CONNECTING -> "Đang kết nối..."
                    BleConnectionState.DISCOVERING_SERVICES -> "Đang đọc dịch vụ BLE..."
                    BleConnectionState.READY -> "Đã kết nối • Sẵn sàng viết"
                }
                setStatus(banner)
                // Keep the connection alive with the screen off (foreground service)
                val ctx = getApplication<Application>()
                when (st) {
                    BleConnectionState.READY -> BleForegroundService.start(
                        ctx,
                        "Đã kết nối ${bleManager.connectedDeviceName.value ?: "bảng RoWrite"}"
                    )
                    BleConnectionState.DISCONNECTED -> BleForegroundService.stop(ctx)
                    else -> Unit
                }
            }
        }
        viewModelScope.launch {
            bleManager.syncState.collect { s ->
                if (s.active) setStatus("Đang đồng bộ trang ${s.current}/${s.total}...")
            }
        }
    }

    // Status line only, no pop-up
    private fun setStatus(text: String) {
        _uiState.value = _uiState.value.copy(statusBanner = text)
    }

    // Status line and a snackbar message
    private fun setBanner(text: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        setStatus(text)
        _messages.tryEmit(UiMessage(text, actionLabel, action))
    }

    fun finishOnboarding() = updateSettings { it.copy(onboarded = true) }

    // ---------------------------------------------------------------- settings

    private fun loadSettings(): AppSettings = AppSettings(
        autoSync = prefs.getBoolean("auto_sync", true),
        autoWipeAfterSync = prefs.getBoolean("auto_wipe", false),
        smoothing = prefs.getBoolean("smoothing", true),
        pressureGamma = prefs.getFloat("pressure_gamma", 1f),
        themeMode = ThemeMode.entries.getOrElse(prefs.getInt("theme", 0)) { ThemeMode.SYSTEM },
        defaultBackground = try {
            PaperBackground.valueOf(prefs.getString("default_bg", "PLAIN") ?: "PLAIN")
        } catch (e: IllegalArgumentException) {
            PaperBackground.PLAIN
        },
        fingerDraw = prefs.getBoolean("finger_draw", true),
        dynamicColor = prefs.getBoolean("dynamic_color", true),
        toolbar = (prefs.getString("toolbar", null) ?: DEFAULT_TOOLBAR.joinToString(","))
            .split(",").filter { it in DEFAULT_TOOLBAR }.distinct(),
        onboarded = prefs.getBoolean("onboarded", false)
    )

    private fun applySettings(s: AppSettings) {
        bleManager.autoSyncOnConnect = s.autoSync
        InkSettings.smoothing = s.smoothing
        InkSettings.pressureGamma = s.pressureGamma
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val s = transform(_settings.value)
        _settings.value = s
        applySettings(s)
        prefs.edit()
            .putBoolean("auto_sync", s.autoSync)
            .putBoolean("auto_wipe", s.autoWipeAfterSync)
            .putBoolean("smoothing", s.smoothing)
            .putFloat("pressure_gamma", s.pressureGamma)
            .putInt("theme", s.themeMode.ordinal)
            .putString("default_bg", s.defaultBackground.name)
            .putBoolean("finger_draw", s.fingerDraw)
            .putBoolean("dynamic_color", s.dynamicColor)
            .putString("toolbar", s.toolbar.joinToString(","))
            .putBoolean("onboarded", s.onboarded)
            .apply()
        // Force a redraw so smoothing / pressure changes show at once
        _uiState.value = _uiState.value.copy(pages = _uiState.value.pages.toList())
    }

    // ---------------------------------------------------------------- device events

    private fun handleDeviceEvent(event: RoWriteDeviceEvent) {
        when (event) {
            is RoWriteDeviceEvent.PointsReceived -> event.points.forEach { consumeBlePoint(it) }
            is RoWriteDeviceEvent.BatteryUpdate -> {
                if (event.percent <= 15 && !lowBatteryWarned) {
                    lowBatteryWarned = true
                    setBanner("Pin bảng yếu: ${event.percent}%. Hãy sạc bảng sớm.")
                } else if (event.percent > 20) {
                    lowBatteryWarned = false
                }
            }
            is RoWriteDeviceEvent.StorageUpdate -> Unit
            is RoWriteDeviceEvent.HardwareButton -> handlePadEvent(event.eventCode, event.label)
            is RoWriteDeviceEvent.WorkModeChanged -> {
                if (!bleManager.syncState.value.active) {
                    val label = if (event.mode == 0) "Sẵn sàng viết (real-time)" else "Chế độ đồng bộ trang"
                    setStatus("Đã kết nối • $label")
                }
            }
            is RoWriteDeviceEvent.VersionInfo -> Unit
            is RoWriteDeviceEvent.OfflinePageDownloaded -> importOfflinePage(event.pageIndex, event.rawBytes)
            is RoWriteDeviceEvent.SyncFinished -> onSyncFinished(event.total, event.failed)
        }
    }

    private fun onSyncFinished(total: Int, failed: Int) {
        if (total == 0) {
            setBanner("Bảng không có trang nào")
        } else {
            var text = "Đồng bộ xong: $syncImported trang mới, $syncSkipped trang đã có"
            if (failed > 0) text += ", $failed trang lỗi"
            // Optional: free the pad memory, only when every page arrived safely
            if (_settings.value.autoWipeAfterSync && failed == 0 && syncImported + syncSkipped == total) {
                bleManager.deleteAllPagesOnDevice()
                text += " • đã xóa bộ nhớ bảng"
            }
            if (failed > 0) {
                setBanner(text, "Thử lại") { bleManager.syncAllPages() }
            } else {
                setBanner(text)
            }
        }
        val newPages = syncImported
        syncImported = 0
        syncSkipped = 0
        if (newPages > 0 && _lan.value.paired != null) lanSyncNow(manual = false)
    }

    /**
     * Buttons / events from the pad, mapped like the original Royole app:
     *  - Button 1: sync the pages stored on the pad into the app
     *  - Button 2: save the current page and start a new blank page
     *  - "new page created" / "page cleaned" from the pad: notification only
     *  - Important-note event: toggle the star on the current page
     */
    private fun handlePadEvent(code: Int, label: String) {
        when (code) {
            RoWriteProtocol.EVENT_BUTTON_1_TAP -> {
                _padPulse.value = _padPulse.value + 1
                if (bleManager.syncState.value.active) {
                    setBanner("Đang đồng bộ, vui lòng chờ...")
                } else {
                    commitActiveStroke("pad button 1")
                    setBanner("Nút 1: đồng bộ trang từ bảng...")
                    bleManager.syncAllPages()
                }
            }
            RoWriteProtocol.EVENT_BUTTON_2_TAP -> {
                _padPulse.value = _padPulse.value + 1
                commitActiveStroke("pad button 2")
                if (_uiState.value.currentPage.strokes.isEmpty()) {
                    setBanner("Nút 2: đã ở trang mới")
                } else {
                    createNewPage()
                    setBanner("Nút 2: đã lưu trang và tạo trang mới")
                }
            }
            RoWriteProtocol.EVENT_CREATE_NEW_PAGE -> setBanner("Bảng đã tạo trang mới")
            RoWriteProtocol.EVENT_CLEAN_PAGE -> setBanner("Bảng: trang đã được xóa trên bảng")
            RoWriteProtocol.EVENT_IMPORTANT_NOTE -> {
                val idx = _uiState.value.currentPageIndex
                val now = !_uiState.value.currentPage.important
                setImportant(idx, now)
                setBanner(if (now) "Đã đánh dấu trang quan trọng" else "Đã bỏ đánh dấu quan trọng")
            }
            RoWriteProtocol.EVENT_LOW_POWER -> setBanner("Pin bảng yếu, hãy sạc bảng")
            RoWriteProtocol.EVENT_FULL_STORAGE -> setBanner("Bộ nhớ bảng đầy: đồng bộ rồi xóa bộ nhớ bảng")
            RoWriteProtocol.EVENT_LESS_STORAGE -> setBanner("Bộ nhớ bảng sắp đầy")
            else -> setBanner(label)
        }
    }

    private fun consumeBlePoint(pt: RoWriteProtocol.PenPoint) {
        // A gap > 300 ms also ends a stroke (same rule as the original app)
        if (currentStrokeBuffer.isNotEmpty() && pt.time - lastPenTime > 300) {
            commitActiveStroke("gap")
        }
        lastPenTime = pt.time
        val state = _uiState.value
        if (pt.pressure > 0) {
            if (currentStrokeBuffer.isEmpty()) _penActivity.value = System.currentTimeMillis()
            currentStrokeBuffer.add(StrokePoint(pt.x.toFloat(), pt.y.toFloat(), pt.pressure.toFloat(), pt.time))
            _uiState.value = state.copy(
                activeStroke = InkStroke(
                    points = currentStrokeBuffer.toList(),
                    colorArgb = state.penColorArgb,
                    baseWidth = state.penWidth,
                    highlighter = state.tool == DrawTool.HIGHLIGHTER
                ),
                lastPointDebug = "x=${pt.x} y=${pt.y} p=${pt.pressure}"
            )
        } else {
            commitActiveStroke("hover x=${pt.x} y=${pt.y}")
        }
    }

    private fun commitActiveStroke(debugText: String) {
        val state = _uiState.value
        if (currentStrokeBuffer.isEmpty()) {
            if (state.activeStroke != null) _uiState.value = state.copy(activeStroke = null)
            return
        }
        val finished = InkStroke(
            points = currentStrokeBuffer.toList(),
            colorArgb = state.penColorArgb,
            baseWidth = state.penWidth,
            highlighter = state.tool == DrawTool.HIGHLIGHTER
        )
        currentStrokeBuffer.clear()
        pushUndo(state.currentPageIndex, state.currentPage.strokes)
        updatePage(state.currentPageIndex) { it.copy(strokes = it.strokes + finished) }
        _uiState.value = _uiState.value.copy(activeStroke = null, lastPointDebug = debugText)
        savePages()
    }

    // ---------------------------------------------------------------- offline sync import

    private fun importOfflinePage(pageIndex: Int, raw: ByteArray) {
        val key = sha1(raw)
        if (_uiState.value.pages.any { it.syncKey == key }) {
            syncSkipped++
            return
        }
        val pts = RoWriteProtocol.parseOfflinePage(raw)
        val strokes = mutableListOf<InkStroke>()
        var buf = mutableListOf<StrokePoint>()
        for (pt in pts) {
            if (pt.pressure > 0) {
                buf.add(StrokePoint(pt.x.toFloat(), pt.y.toFloat(), pt.pressure.toFloat(), pt.time))
            } else if (buf.isNotEmpty()) {
                strokes.add(InkStroke(buf, 0xFF111827, 4f))
                buf = mutableListOf()
            }
        }
        if (buf.isNotEmpty()) strokes.add(InkStroke(buf, 0xFF111827, 4f))
        if (strokes.isEmpty()) {
            syncSkipped++
            return
        }
        val state = _uiState.value

        // Same page already written in real time? Link it instead of importing a duplicate.
        val dupIndex = findRealtimeDuplicate(strokes, state.pages)
        if (dupIndex >= 0) {
            updatePage(dupIndex) { it.copy(syncKey = key) }
            syncSkipped++
            savePages()
            return
        }

        val nextId = (state.pages.maxOfOrNull { it.id } ?: 0) + 1
        val newPage = NotePage(
            id = nextId,
            title = "Bảng #${pageIndex + 1}",
            strokes = strokes,
            createdAt = padTimestamp(strokes),
            syncKey = key,
            notebook = state.activeNotebook,
            background = _settings.value.defaultBackground
        )
        // Replace an untouched empty first page instead of keeping it around
        val base = if (state.pages.size == 1 && state.pages[0].strokes.isEmpty() && state.pages[0].syncKey == null) {
            emptyList()
        } else {
            state.pages
        }
        val updated = base + newPage
        // Stay on the page being written; only jump when the current page is empty
        val stay = base.isNotEmpty() && state.currentPage.strokes.isNotEmpty()
        val cur = if (stay) state.currentPageIndex else updated.lastIndex
        _uiState.value = state.copy(pages = updated, currentPageIndex = cur, activeStroke = null, selection = emptySet())
        syncImported++
        if (!bleManager.syncState.value.active) {
            setStatus("Đã nhập ${strokes.size} nét từ trang #${pageIndex + 1} của bảng")
        }
        clearHistory()
        savePages()
    }

    /**
     * A page written in real time is usually also stored on the pad. Compare stroke start
     * points and lengths; when most strokes match an app page, it is the same page.
     */
    // When the page was written, from the pad's own timestamps if they look like a real date
    private fun padTimestamp(strokes: List<InkStroke>): Long {
        val now = System.currentTimeMillis()
        val t = strokes.firstOrNull()?.points?.firstOrNull()?.time ?: return now
        val minSec = 1_483_228_800L
        return when {
            t in minSec..(now / 1000 + 86_400) -> t * 1000
            t in (minSec * 1000)..(now + 86_400_000) -> t
            else -> now
        }
    }

    private fun findRealtimeDuplicate(offline: List<InkStroke>, pages: List<NotePage>): Int {
        pages.forEachIndexed { idx, page ->
            if (page.syncKey != null || page.strokes.isEmpty()) return@forEachIndexed
            val candidates = page.strokes.filter { !it.highlighter && it.points.isNotEmpty() }
            if (candidates.size < offline.size / 2) return@forEachIndexed
            var matched = 0
            for (s in offline) {
                val f = s.points.first()
                val hit = candidates.any { c ->
                    val cf = c.points.first()
                    val near = kotlin.math.abs(cf.x - f.x) < 80f && kotlin.math.abs(cf.y - f.y) < 80f
                    val lenOk = kotlin.math.abs(c.points.size - s.points.size) <= maxOf(6, s.points.size / 3)
                    near && lenOk
                }
                if (hit) matched++
            }
            if (matched >= offline.size * 0.7f) return idx
        }
        return -1
    }

    // ---------------------------------------------------------------- touch: pen / eraser / lasso

    fun onTouchStart(sx: Float, sy: Float) {
        stopReplay()
        val s = _uiState.value
        when (s.tool) {
            DrawTool.ERASER -> {
                gestureSnapshotTaken = false
                eraseAt(sx, sy)
            }
            DrawTool.SELECT -> {
                val box = selectionBounds()
                if (box != null && sx in (box[0] - 150f)..(box[2] + 150f) && sy in (box[1] - 150f)..(box[3] + 150f)) {
                    movingSelection = true
                    gestureSnapshotTaken = false
                    lastMoveX = sx
                    lastMoveY = sy
                } else {
                    movingSelection = false
                    _uiState.value = s.copy(selection = emptySet(), lasso = listOf(sx, sy))
                }
            }
            else -> {
                currentStrokeBuffer.clear()
                currentStrokeBuffer.add(StrokePoint(sx, sy, 1000f, System.currentTimeMillis()))
                _uiState.value = s.copy(
                    activeStroke = InkStroke(currentStrokeBuffer.toList(), s.penColorArgb, s.penWidth, s.tool == DrawTool.HIGHLIGHTER)
                )
            }
        }
    }

    fun onTouchMove(sx: Float, sy: Float) {
        val s = _uiState.value
        when (s.tool) {
            DrawTool.ERASER -> eraseAt(sx, sy)
            DrawTool.SELECT -> {
                if (movingSelection) {
                    val dx = sx - lastMoveX
                    val dy = sy - lastMoveY
                    lastMoveX = sx
                    lastMoveY = sy
                    transformSelection { p -> p.copy(x = p.x + dx, y = p.y + dy) }
                } else {
                    _uiState.value = s.copy(lasso = s.lasso + listOf(sx, sy))
                }
            }
            else -> {
                currentStrokeBuffer.add(StrokePoint(sx, sy, 1000f, System.currentTimeMillis()))
                _uiState.value = s.copy(
                    activeStroke = InkStroke(currentStrokeBuffer.toList(), s.penColorArgb, s.penWidth, s.tool == DrawTool.HIGHLIGHTER)
                )
            }
        }
    }

    fun onTouchEnd() {
        when (_uiState.value.tool) {
            DrawTool.ERASER -> if (gestureSnapshotTaken) savePages()
            DrawTool.SELECT -> {
                if (movingSelection) {
                    movingSelection = false
                    if (gestureSnapshotTaken) savePages()
                } else {
                    finishLasso()
                }
            }
            else -> commitActiveStroke("touch")
        }
    }

    /** A second finger touched the paper: drop the stroke being drawn (zoom gesture). */
    fun onTouchCancel() {
        currentStrokeBuffer.clear()
        movingSelection = false
        val s = _uiState.value
        _uiState.value = s.copy(activeStroke = null, lasso = emptyList())
    }

    /** Stroke eraser: removes every stroke passing near the touch point (sensor units). */
    private fun eraseAt(sx: Float, sy: Float) {
        val s = _uiState.value
        val page = s.currentPage
        val r2 = 220f * 220f
        val keep = page.strokes.filter { st ->
            st.points.none { p -> (p.x - sx) * (p.x - sx) + (p.y - sy) * (p.y - sy) < r2 }
        }
        if (keep.size != page.strokes.size) {
            if (!gestureSnapshotTaken) {
                pushUndo(s.currentPageIndex, page.strokes)
                gestureSnapshotTaken = true
            }
            updatePage(s.currentPageIndex) { it.copy(strokes = keep) }
        }
    }

    // ---------------------------------------------------------------- lasso selection

    private fun finishLasso() {
        val s = _uiState.value
        val poly = s.lasso
        if (poly.size < 6) {
            _uiState.value = s.copy(lasso = emptyList())
            return
        }
        val selected = mutableSetOf<Int>()
        s.currentPage.strokes.forEachIndexed { i, st ->
            if (st.points.isEmpty()) return@forEachIndexed
            val inside = st.points.count { pointInPolygon(it.x, it.y, poly) }
            if (inside >= st.points.size * 0.6f) selected.add(i)
        }
        _uiState.value = s.copy(lasso = emptyList(), selection = selected)
        setBanner(if (selected.isEmpty()) "Không chọn được nét nào" else "Đã chọn ${selected.size} nét")
    }

    private fun pointInPolygon(x: Float, y: Float, poly: List<Float>): Boolean {
        var inside = false
        val n = poly.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = poly[2 * i]
            val yi = poly[2 * i + 1]
            val xj = poly[2 * j]
            val yj = poly[2 * j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / ((yj - yi).takeIf { it != 0f } ?: 0.0001f) + xi) {
                inside = !inside
            }
            j = i
        }
        return inside
    }

    /** [minX, minY, maxX, maxY] of the selected strokes, or null. */
    fun selectionBounds(): FloatArray? {
        val s = _uiState.value
        val pts = s.selection.mapNotNull { s.currentPage.strokes.getOrNull(it) }.flatMap { it.points }
        if (pts.isEmpty()) return null
        return floatArrayOf(pts.minOf { it.x }, pts.minOf { it.y }, pts.maxOf { it.x }, pts.maxOf { it.y })
    }

    private fun transformSelection(f: (StrokePoint) -> StrokePoint) {
        val s = _uiState.value
        if (s.selection.isEmpty()) return
        if (!gestureSnapshotTaken) {
            pushUndo(s.currentPageIndex, s.currentPage.strokes)
            gestureSnapshotTaken = true
        }
        updatePage(s.currentPageIndex) { page ->
            page.copy(strokes = page.strokes.mapIndexed { i, st ->
                if (i in s.selection) st.copy(points = st.points.map(f)) else st
            })
        }
    }

    fun scaleSelection(factor: Float) {
        val box = selectionBounds() ?: return
        val cx = (box[0] + box[2]) / 2f
        val cy = (box[1] + box[3]) / 2f
        gestureSnapshotTaken = false
        transformSelection { p -> p.copy(x = cx + (p.x - cx) * factor, y = cy + (p.y - cy) * factor) }
        savePages()
    }

    fun recolorSelection(argb: Long) {
        val s = _uiState.value
        if (s.selection.isEmpty()) return
        pushUndo(s.currentPageIndex, s.currentPage.strokes)
        updatePage(s.currentPageIndex) { page ->
            page.copy(strokes = page.strokes.mapIndexed { i, st -> if (i in s.selection) st.copy(colorArgb = argb) else st })
        }
        savePages()
    }

    fun deleteSelection() {
        val s = _uiState.value
        if (s.selection.isEmpty()) return
        pushUndo(s.currentPageIndex, s.currentPage.strokes)
        updatePage(s.currentPageIndex) { page ->
            page.copy(strokes = page.strokes.filterIndexed { i, _ -> i !in s.selection })
        }
        _uiState.value = _uiState.value.copy(selection = emptySet())
        savePages()
    }

    fun clearSelection() {
        _uiState.value = _uiState.value.copy(selection = emptySet(), lasso = emptyList())
    }

    // ---------------------------------------------------------------- tools

    fun setTool(tool: DrawTool) {
        _uiState.value = _uiState.value.copy(
            tool = tool,
            selection = if (tool == DrawTool.SELECT) _uiState.value.selection else emptySet(),
            lasso = emptyList()
        )
    }

    fun setPenColor(argb: Long) {
        val s = _uiState.value
        if (s.tool == DrawTool.SELECT && s.selection.isNotEmpty()) {
            recolorSelection(argb)
            _uiState.value = _uiState.value.copy(penColorArgb = argb)
            return
        }
        _uiState.value = s.copy(penColorArgb = argb, tool = if (s.tool == DrawTool.ERASER) DrawTool.PEN else s.tool)
        prefs.edit().putLong("pen_color", argb).apply()
    }

    fun setPenWidth(width: Float) {
        _uiState.value = _uiState.value.copy(penWidth = width)
        prefs.edit().putFloat("pen_width", width).apply()
    }

    fun togglePressure() {
        _uiState.value = _uiState.value.copy(usePressure = !_uiState.value.usePressure)
    }

    // ---------------------------------------------------------------- undo / redo

    private fun pushUndo(pageIndex: Int, strokes: List<InkStroke>) {
        undoStack.addLast(pageIndex to strokes)
        while (undoStack.size > 60) undoStack.removeFirst()
        redoStack.clear()
        refreshHistoryFlags()
    }

    private fun clearHistory() {
        undoStack.clear()
        redoStack.clear()
        refreshHistoryFlags()
    }

    private fun refreshHistoryFlags() {
        _uiState.value = _uiState.value.copy(canUndo = undoStack.isNotEmpty(), canRedo = redoStack.isNotEmpty())
    }

    fun undo() {
        val entry = undoStack.removeLastOrNull() ?: return
        val idx = entry.first
        val pages = _uiState.value.pages
        if (idx !in pages.indices) {
            refreshHistoryFlags()
            return
        }
        redoStack.addLast(idx to pages[idx].strokes)
        updatePage(idx) { it.copy(strokes = entry.second) }
        _uiState.value = _uiState.value.copy(currentPageIndex = idx, selection = emptySet())
        refreshHistoryFlags()
        savePages()
    }

    fun redo() {
        val entry = redoStack.removeLastOrNull() ?: return
        val idx = entry.first
        val pages = _uiState.value.pages
        if (idx !in pages.indices) {
            refreshHistoryFlags()
            return
        }
        undoStack.addLast(idx to pages[idx].strokes)
        updatePage(idx) { it.copy(strokes = entry.second) }
        _uiState.value = _uiState.value.copy(currentPageIndex = idx, selection = emptySet())
        refreshHistoryFlags()
        savePages()
    }

    // ---------------------------------------------------------------- replay

    fun toggleReplay() {
        if (replayJob != null) {
            stopReplay()
            return
        }
        val total = _uiState.value.currentPage.strokes.sumOf { it.points.size }
        if (total == 0) return
        replayJob = viewModelScope.launch {
            var shown = 0
            val step = (total / 400).coerceAtLeast(2)
            while (shown < total) {
                shown = (shown + step).coerceAtMost(total)
                _uiState.value = _uiState.value.copy(replayPoints = shown)
                delay(16)
            }
            delay(400)
            _uiState.value = _uiState.value.copy(replayPoints = null)
            replayJob = null
        }
    }

    private fun stopReplay() {
        replayJob?.cancel()
        replayJob = null
        if (_uiState.value.replayPoints != null) {
            _uiState.value = _uiState.value.copy(replayPoints = null)
        }
    }

    // ---------------------------------------------------------------- pages & notebooks

    private fun updatePage(index: Int, transform: (NotePage) -> NotePage) {
        val pages = _uiState.value.pages.toMutableList()
        if (index !in pages.indices) return
        pages[index] = transform(pages[index]).copy(updatedAt = System.currentTimeMillis())
        _uiState.value = _uiState.value.copy(pages = pages)
    }

    fun clearCurrentPage() {
        val s = _uiState.value
        currentStrokeBuffer.clear()
        if (s.currentPage.strokes.isEmpty()) return
        pushUndo(s.currentPageIndex, s.currentPage.strokes)
        updatePage(s.currentPageIndex) { it.copy(strokes = emptyList()) }
        _uiState.value = _uiState.value.copy(activeStroke = null, selection = emptySet())
        savePages()
        setBanner("Đã xóa nét trên trang", "Hoàn tác") { undo() }
    }

    fun selectPage(index: Int) {
        if (index in _uiState.value.pages.indices) {
            stopReplay()
            commitActiveStroke("switch page")
            _uiState.value = _uiState.value.copy(currentPageIndex = index, activeStroke = null, selection = emptySet(), lasso = emptyList())
        }
    }

    fun previousPage() = selectPage(_uiState.value.currentPageIndex - 1)

    fun nextPage() = selectPage(_uiState.value.currentPageIndex + 1)

    fun createNewPage() {
        stopReplay()
        val state = _uiState.value
        val nextId = (state.pages.maxOfOrNull { it.id } ?: 0) + 1
        val updated = state.pages + NotePage(
            id = nextId,
            title = "Trang $nextId",
            notebook = state.activeNotebook,
            background = _settings.value.defaultBackground
        )
        _uiState.value = state.copy(pages = updated, currentPageIndex = updated.lastIndex, activeStroke = null, selection = emptySet())
        currentStrokeBuffer.clear()
        savePages()
    }

    fun renamePage(index: Int, title: String) {
        val t = title.trim()
        if (t.isEmpty()) return
        updatePage(index) { it.copy(title = t) }
        savePages()
    }

    fun setImportant(index: Int, important: Boolean) {
        updatePage(index) { it.copy(important = important) }
        savePages()
    }

    fun setPageBackground(index: Int, bg: PaperBackground) {
        updatePage(index) { it.copy(background = bg) }
        savePages()
    }

    fun deletePage(index: Int) {
        val p = _uiState.value.pages.getOrNull(index) ?: return
        deletePages(setOf(p.id))
    }

    // Deletes pages by id; the snackbar offers "Hoàn tác"
    fun deletePages(ids: Set<Int>) {
        stopReplay()
        val s = _uiState.value
        val removed = s.pages.filter { it.id in ids }
        if (removed.isEmpty()) return
        takeSnapshot()
        val currentId = s.currentPage.id
        val remaining = s.pages.filter { it.id !in ids }
        val pages = remaining.ifEmpty {
            listOf(NotePage(id = (s.pages.maxOfOrNull { it.id } ?: 0) + 1, title = "Trang mới", notebook = s.activeNotebook))
        }
        val before = removed.count { s.pages.indexOf(it) < s.currentPageIndex }
        val cur = pages.indexOfFirst { it.id == currentId }.takeIf { it >= 0 }
            ?: (s.currentPageIndex - before).coerceIn(0, pages.lastIndex)
        _uiState.value = s.copy(pages = pages, currentPageIndex = cur, activeStroke = null, selection = emptySet())
        clearHistory()
        val now = System.currentTimeMillis()
        removed.filter { !it.isPristine() }.forEach { tombstones[it.uid] = now }
        saveTombstones()
        savePages()
        val label = if (removed.size == 1) "Đã xóa \"${removed[0].title}\"" else "Đã xóa ${removed.size} trang"
        setBanner(label, "Hoàn tác") { restoreSnapshot() }
    }

    private fun takeSnapshot() {
        val s = _uiState.value
        destructiveSnapshot = Triple(s.pages, s.notebooks, s.currentPageIndex)
    }

    private fun restoreSnapshot() {
        val snap = destructiveSnapshot ?: return
        destructiveSnapshot = null
        _uiState.value = _uiState.value.copy(
            pages = snap.first,
            notebooks = snap.second,
            currentPageIndex = snap.third.coerceIn(0, snap.first.lastIndex.coerceAtLeast(0)),
            activeStroke = null,
            selection = emptySet()
        )
        clearHistory()
        snap.first.forEach { tombstones.remove(it.uid) }
        saveTombstones()
        saveNotebooks()
        savePages()
        setStatus("Đã hoàn tác")
    }

    fun setImportantMany(ids: Set<Int>, important: Boolean) {
        _uiState.value = _uiState.value.copy(
            pages = _uiState.value.pages.map { if (it.id in ids && it.important != important) it.copy(important = important, updatedAt = System.currentTimeMillis()) else it }
        )
        savePages()
    }

    fun movePagesToNotebook(ids: Set<Int>, notebook: String) {
        _uiState.value = _uiState.value.copy(
            pages = _uiState.value.pages.map { if (it.id in ids && it.notebook != notebook) it.copy(notebook = notebook, updatedAt = System.currentTimeMillis()) else it }
        )
        savePages()
        setBanner(if (ids.size == 1) "Đã chuyển sang sổ \"$notebook\"" else "Đã chuyển ${ids.size} trang sang sổ \"$notebook\"")
    }

    fun setTags(index: Int, raw: String) {
        val tags = raw.split(",", "#").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        updatePage(index) { it.copy(tags = tags) }
        savePages()
    }

    fun selectPageById(id: Int) {
        val idx = _uiState.value.pages.indexOfFirst { it.id == id }
        if (idx >= 0) selectPage(idx)
    }

    fun setActiveNotebook(name: String) {
        _uiState.value = _uiState.value.copy(activeNotebook = name)
        prefs.edit().putString("active_notebook", name).apply()
    }

    fun addNotebook(name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty() || n in _uiState.value.notebooks) return false
        _uiState.value = _uiState.value.copy(notebooks = _uiState.value.notebooks + n)
        saveNotebooks()
        return true
    }

    fun renameNotebook(old: String, new: String): Boolean {
        val n = new.trim()
        val s = _uiState.value
        if (n.isEmpty() || n in s.notebooks || old !in s.notebooks) return false
        _uiState.value = s.copy(
            notebooks = s.notebooks.map { if (it == old) n else it },
            pages = s.pages.map { if (it.notebook == old) it.copy(notebook = n, updatedAt = System.currentTimeMillis()) else it },
            activeNotebook = if (s.activeNotebook == old) n else s.activeNotebook
        )
        saveNotebooks()
        savePages()
        return true
    }

    /** Deletes a notebook; its pages move to the default notebook (nothing is lost). */
    fun deleteNotebook(name: String) {
        if (name == DEFAULT_NOTEBOOK) return
        takeSnapshot()
        val s = _uiState.value
        _uiState.value = s.copy(
            notebooks = s.notebooks.filter { it != name },
            pages = s.pages.map { if (it.notebook == name) it.copy(notebook = DEFAULT_NOTEBOOK, updatedAt = System.currentTimeMillis()) else it },
            activeNotebook = if (s.activeNotebook == name) DEFAULT_NOTEBOOK else s.activeNotebook
        )
        saveNotebooks()
        savePages()
        setBanner("Đã xóa sổ \"$name\", các trang chuyển về \"$DEFAULT_NOTEBOOK\"", "Hoàn tác") { restoreSnapshot() }
    }

    fun movePageToNotebook(index: Int, notebook: String) {
        updatePage(index) { it.copy(notebook = notebook) }
        savePages()
    }

    private fun saveNotebooks() {
        prefs.edit().putString("notebooks", JSONArray(_uiState.value.notebooks).toString()).apply()
    }

    private fun loadNotebooks(pages: List<NotePage>): List<String> {
        val list = mutableListOf(DEFAULT_NOTEBOOK)
        try {
            val arr = JSONArray(prefs.getString("notebooks", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val n = arr.getString(i)
                if (n !in list) list.add(n)
            }
        } catch (e: Throwable) {
        }
        pages.map { it.notebook }.distinct().forEach { if (it !in list) list.add(it) }
        return list
    }

    // ---------------------------------------------------------------- export

    fun exportPng(): String {
        val s = _uiState.value
        val uri = ExportHelper.exportPng(getApplication<Application>(), s.currentPage, s.usePressure)
            ?: return "Lỗi xuất PNG"
        ExportHelper.shareFile(getApplication<Application>(), uri, "image/png")
        return "Đã lưu PNG vào Pictures/QUYTM_ROWRITE"
    }

    fun exportSvg(): String {
        val s = _uiState.value
        val uri = ExportHelper.exportSvg(getApplication<Application>(), s.currentPage, s.usePressure)
            ?: return "Lỗi xuất SVG"
        ExportHelper.shareFile(getApplication<Application>(), uri, "image/svg+xml")
        return "Đã lưu SVG vào Documents/QUYTM_ROWRITE"
    }

    fun exportPdf(allPages: Boolean): String {
        val s = _uiState.value
        val pages = if (allPages) s.pages.filter { it.strokes.isNotEmpty() }.sortedBy { it.createdAt } else listOf(s.currentPage)
        if (pages.isEmpty()) return "Không có trang nào có nét để xuất"
        val title = if (allPages) "tat_ca_${pages.size}_trang" else s.currentPage.title
        val uri = ExportHelper.exportPdf(getApplication<Application>(), pages, s.usePressure, title)
            ?: return "Lỗi xuất PDF"
        ExportHelper.shareFile(getApplication<Application>(), uri, "application/pdf")
        return "Đã lưu PDF (${pages.size} trang) vào Documents/QUYTM_ROWRITE"
    }

    fun exportVideo(target: NotePage? = null) {
        val s = _uiState.value
        if (s.busyText != null) return
        val page = target ?: s.currentPage
        if (page.strokes.isEmpty()) {
            setBanner("Trang trống, không có gì để quay")
            return
        }
        _uiState.value = s.copy(busyText = "Đang tạo video...", busyProgress = 0f)
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val uri = withContext(Dispatchers.Default) {
                VideoExporter.export(ctx, page, s.usePressure) { p ->
                    _uiState.value = _uiState.value.copy(busyProgress = p)
                }
            }
            _uiState.value = _uiState.value.copy(busyText = null, busyProgress = null)
            if (uri == null) {
                setBanner("Lỗi tạo video")
            } else {
                setBanner("Đã lưu video vào Movies/QUYTM_ROWRITE")
                ExportHelper.shareFile(ctx, uri, "video/mp4")
            }
        }
    }

    // One export entry point for the share sheet: any format, any set of pages
    fun exportPages(pages: List<NotePage>, format: ExportFormat) {
        val ctx = getApplication<Application>()
        val usePressure = _uiState.value.usePressure
        val list = pages.sortedBy { it.createdAt }
        if (list.isEmpty()) {
            setBanner("Chưa chọn trang nào")
            return
        }
        if (format == ExportFormat.VIDEO) {
            exportVideo(list.first())
            return
        }
        if (_uiState.value.busyText != null) return
        _uiState.value = _uiState.value.copy(busyText = "Đang xuất ${list.size} trang...", busyProgress = null)
        viewModelScope.launch {
            val result: Pair<List<Uri>, String>? = withContext(Dispatchers.IO) {
                try {
                    when (format) {
                        ExportFormat.PDF -> {
                            val title = if (list.size == 1) list[0].title else "${list.size}_trang"
                            ExportHelper.exportPdf(ctx, list, usePressure, title)?.let { listOf(it) to "application/pdf" }
                        }
                        ExportFormat.PNG -> list.mapNotNull { ExportHelper.exportPng(ctx, it, usePressure) }
                            .takeIf { it.isNotEmpty() }?.let { it to "image/png" }
                        ExportFormat.SVG -> list.mapNotNull { ExportHelper.exportSvg(ctx, it, usePressure) }
                            .takeIf { it.isNotEmpty() }?.let { it to "image/svg+xml" }
                        ExportFormat.TEXT -> {
                            val fmt = java.text.SimpleDateFormat("HH:mm dd/MM/yyyy", java.util.Locale.getDefault())
                            val text = buildString {
                                for (p in list) {
                                    append("=== ").append(p.title).append(" (")
                                        .append(fmt.format(java.util.Date(p.createdAt))).append(") ===\n")
                                    append(p.ocrText?.ifBlank { null } ?: "(Trang này chưa được nhận dạng chữ)")
                                    append("\n\n")
                                }
                            }
                            val name = "QUYTM_van_ban_${ExportHelper.stamp()}.txt"
                            ExportHelper.saveBytes(ctx, name, "text/plain", android.os.Environment.DIRECTORY_DOCUMENTS) { out ->
                                out.write(text.toByteArray(Charsets.UTF_8))
                            }?.let { listOf(it) to "text/plain" }
                        }
                        ExportFormat.VIDEO -> null
                    }
                } catch (e: Throwable) {
                    null
                }
            }
            _uiState.value = _uiState.value.copy(busyText = null, busyProgress = null)
            if (result == null) {
                setBanner("Xuất không thành công")
            } else {
                setBanner("Đã xuất ${list.size} trang (${format.label})")
                ExportHelper.shareFiles(ctx, result.first, result.second)
            }
        }
    }

    // ---------------------------------------------------------------- backup / restore

    fun exportBackup(): String {
        val s = _uiState.value
        val uri = BackupHelper.export(getApplication<Application>(), s.pages, s.notebooks)
            ?: return "Lỗi tạo bản sao lưu"
        ExportHelper.shareFile(getApplication<Application>(), uri, "application/zip")
        return "Đã lưu bản sao lưu (${s.pages.size} trang) vào Download/QUYTM_ROWRITE"
    }

    /** Merges a backup: pages already present (same sync key or same creation time + title) are skipped. */
    fun importBackup(uri: Uri) {
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val backup = try {
                withContext(Dispatchers.IO) { BackupHelper.read(ctx, uri) }
            } catch (e: Throwable) {
                setBanner("Không đọc được bản sao lưu: ${e.message}")
                return@launch
            }
            val s = _uiState.value
            var nextId = (s.pages.maxOfOrNull { it.id } ?: 0) + 1
            val existing = s.pages
            val added = mutableListOf<NotePage>()
            for (p in backup.pages) {
                val dup = existing.any { e ->
                    e.uid == p.uid ||
                        (p.syncKey != null && e.syncKey == p.syncKey) ||
                        (e.createdAt == p.createdAt && e.title == p.title && e.strokes.size == p.strokes.size)
                }
                if (dup) continue
                added.add(p.copy(id = nextId++))
            }
            val base = if (existing.size == 1 && existing[0].strokes.isEmpty() && existing[0].syncKey == null) emptyList() else existing
            val pages = base + added
            val notebooks = (s.notebooks + backup.notebooks + added.map { it.notebook }).distinct()
            _uiState.value = s.copy(
                pages = pages.ifEmpty { existing },
                notebooks = notebooks,
                currentPageIndex = if (base.isEmpty() && added.isNotEmpty()) 0 else s.currentPageIndex.coerceAtMost(pages.lastIndex.coerceAtLeast(0)),
                selection = emptySet()
            )
            clearHistory()
            saveNotebooks()
            savePages()
            setBanner("Khôi phục xong: ${added.size} trang mới, ${backup.pages.size - added.size} trang đã có")
        }
    }

    // ---------------------------------------------------------------- Wi-Fi sync (Windows app)

    private fun loadTombstones() {
        tombstones.clear()
        try {
            if (tombFile.exists()) {
                val o = JSONObject(tombFile.readText())
                val oldest = System.currentTimeMillis() - 180L * 24 * 3600 * 1000
                o.keys().forEach { k -> val t = o.getLong(k); if (t >= oldest) tombstones[k] = t }
            }
        } catch (e: Throwable) {
        }
    }

    private fun saveTombstones() {
        try {
            val o = JSONObject()
            tombstones.forEach { (k, v) -> o.put(k, v) }
            tombFile.writeText(o.toString())
        } catch (e: Throwable) {
        }
    }

    private fun loadLanBase(): Map<String, Long> {
        val out = HashMap<String, Long>()
        try {
            if (lanBaseFile.exists()) {
                val o = JSONObject(lanBaseFile.readText())
                if (o.optString("pcId") == _lan.value.paired?.pcId) {
                    val b = o.getJSONObject("base")
                    b.keys().forEach { k -> out[k] = b.getLong(k) }
                }
            }
        } catch (e: Throwable) {
        }
        return out
    }

    private fun saveLanBase(pcId: String, base: Map<String, Long>) {
        try {
            val b = JSONObject()
            base.forEach { (k, v) -> b.put(k, v) }
            lanBaseFile.writeText(JSONObject().put("pcId", pcId).put("base", b).toString())
        } catch (e: Throwable) {
        }
    }

    /** Looks for computers running QUYTM ROWRITE on the same Wi-Fi. */
    fun lanDiscover() {
        if (_lan.value.searching) return
        _lan.value = _lan.value.copy(searching = true, error = null)
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) {
                try { lanClient.discover(2000) } catch (e: Throwable) { emptyList() }
            }
            _lan.value = _lan.value.copy(searching = false, searched = true, found = found)
        }
    }

    /** Pairs with a computer using the 6-digit code shown on its screen. */
    fun lanPair(host: String, port: Int, code: String) {
        if (_lan.value.busy) return
        val c = code.filter { it.isDigit() }
        if (c.length != 6) {
            _lan.value = _lan.value.copy(error = "Mã ghép gồm 6 chữ số")
            return
        }
        if (host.isBlank()) {
            _lan.value = _lan.value.copy(error = "Chưa chọn máy tính hoặc nhập địa chỉ IP")
            return
        }
        _lan.value = _lan.value.copy(busy = true, error = null)
        viewModelScope.launch {
            try {
                val pc = withContext(Dispatchers.IO) { lanClient.pair(host.trim(), port, c) }
                prefs.edit().putString("lan_pc", pc.toJson()).remove("lan_last_sync").apply()
                lanBaseFile.delete()
                _lan.value = LanUiState(paired = pc)
                setBanner("Đã ghép với máy tính ${pc.pcName}")
                lanSyncNow(manual = true)
            } catch (e: LanSyncException) {
                _lan.value = _lan.value.copy(busy = false, error = e.message)
            } catch (e: Throwable) {
                _lan.value = _lan.value.copy(busy = false, error = "Ghép lỗi: ${e.message}")
            }
        }
    }

    fun lanUnpair() {
        prefs.edit().remove("lan_pc").remove("lan_last_sync").apply()
        lanBaseFile.delete()
        _lan.value = LanUiState()
        setBanner("Đã bỏ ghép máy tính. Ghi chú trên điện thoại vẫn giữ nguyên.")
    }

    /** Called when the app comes to the front: quiet sync if the last one is older than a minute. */
    fun onAppResumed() {
        val st = _lan.value
        if (st.paired != null && !st.busy && System.currentTimeMillis() - st.lastSync > 60_000) {
            lanSyncNow(manual = false)
        }
    }

    fun lanSyncNow(manual: Boolean = true) {
        val pc = _lan.value.paired ?: return
        if (_lan.value.busy) return
        _lan.value = _lan.value.copy(busy = true, error = null)
        if (manual) setStatus("Đang đồng bộ Wi-Fi với ${pc.pcName}...")
        viewModelScope.launch {
            val snapshot = _uiState.value.pages
            val tombSnap = HashMap(tombstones)
            val base = loadLanBase()
            try {
                val (usedPc, result) = withContext(Dispatchers.IO) {
                    try {
                        pc to lanClient.sync(pc, snapshot, tombSnap, base)
                    } catch (e: LanSyncException) {
                        if (!e.unreachable) throw e
                        // The computer may have a new IP address: look for it by id and retry once
                        val again = lanClient.discover(1500).firstOrNull { it.id == pc.pcId } ?: throw e
                        val moved = pc.copy(host = again.host, port = again.port)
                        moved to lanClient.sync(moved, snapshot, tombSnap, base)
                    }
                }
                applyLanResult(snapshot, tombSnap, result)
                saveLanBase(usedPc.pcId, result.base)
                val now = System.currentTimeMillis()
                val edit = prefs.edit().putLong("lan_last_sync", now)
                if (usedPc != pc) edit.putString("lan_pc", usedPc.toJson())
                edit.apply()
                val parts = mutableListOf<String>()
                if (result.pulled > 0) parts += "nhận ${result.pulled} trang"
                if (result.pushed > 0) parts += "gửi ${result.pushed} trang"
                if (result.removeUids.isNotEmpty()) parts += "xóa ${result.removeUids.size} trang"
                if (result.conflicts > 0) parts += "${result.conflicts} trang sửa cả hai nơi (giữ cả hai bản)"
                val text = if (parts.isEmpty()) "Wi-Fi: đã khớp với ${usedPc.pcName}" else "Wi-Fi: " + parts.joinToString(", ")
                _lan.value = _lan.value.copy(paired = usedPc, busy = false, lastSync = now, lastResult = text, error = null)
                if (manual || parts.isNotEmpty()) setBanner(text) else setStatus(text)
            } catch (e: LanSyncException) {
                if (e.notPaired) {
                    prefs.edit().remove("lan_pc").remove("lan_last_sync").apply()
                    lanBaseFile.delete()
                    _lan.value = LanUiState(error = e.message)
                    setBanner(e.message ?: "Máy tính đã bỏ ghép")
                } else {
                    _lan.value = _lan.value.copy(busy = false, error = e.message)
                    if (manual) setBanner(e.message ?: "Đồng bộ Wi-Fi lỗi", "Thử lại") { lanSyncNow(true) }
                }
            } catch (e: Throwable) {
                _lan.value = _lan.value.copy(busy = false, error = "Đồng bộ Wi-Fi lỗi: ${e.message}")
                if (manual) setBanner("Đồng bộ Wi-Fi lỗi: ${e.message}")
            }
        }
    }

    // Applies what the computer sent. Pages edited on the phone while the sync ran are kept
    // (the next sync sends them).
    private fun applyLanResult(snapshot: List<NotePage>, tombSnap: Map<String, Long>, r: LanSyncResult) {
        val snapUpdated = snapshot.associate { it.uid to it.updatedAt }
        val s = _uiState.value
        val currentId = s.currentPage.id
        val freshInstall = s.pages.all { it.isPristine() }
        val pages = s.pages.toMutableList()
        var nextId = (pages.maxOfOrNull { it.id } ?: 0) + 1
        var changed = false
        for (p in r.upserts) {
            val i = pages.indexOfFirst { it.uid == p.uid }
            if (i >= 0) {
                if (pages[i].updatedAt != snapUpdated[p.uid]) continue
                pages[i] = p.copy(id = pages[i].id)
            } else {
                pages.add(p.copy(id = nextId++))
            }
            changed = true
        }
        if (pages.removeAll { it.uid in r.removeUids && it.updatedAt == snapUpdated[it.uid] }) changed = true
        if (freshInstall && r.upserts.isNotEmpty()) {
            if (pages.removeAll { it.isPristine() }) changed = true
        }
        // Deletion marks: the merged ones, plus any made on the phone during the sync
        val merged = HashMap(r.tombstones)
        tombstones.forEach { (k, v) -> if (tombSnap[k] != v) merged[k] = v }
        tombstones.clear()
        tombstones.putAll(merged)
        saveTombstones()
        if (!changed) return
        stopReplay()
        if (pages.isEmpty()) {
            pages.add(NotePage(id = nextId, title = "Trang mới", notebook = s.activeNotebook))
        }
        val cur = pages.indexOfFirst { it.id == currentId }.takeIf { it >= 0 } ?: pages.lastIndex
        val notebooks = (s.notebooks + pages.map { it.notebook }).distinct()
        _uiState.value = s.copy(pages = pages, currentPageIndex = cur, notebooks = notebooks, activeStroke = null, selection = emptySet())
        clearHistory()
        saveNotebooks()
        savePages()
    }

    // ---------------------------------------------------------------- handwriting recognition

    fun recognizeCurrentPage() {
        val s = _uiState.value
        if (s.busyText != null) return
        val page = s.currentPage
        val index = s.currentPageIndex
        if (page.strokes.isEmpty()) {
            setBanner("Trang trống, không có chữ để nhận dạng")
            return
        }
        viewModelScope.launch {
            try {
                if (!HandwritingRecognizer.isModelDownloaded()) {
                    _uiState.value = _uiState.value.copy(busyText = "Đang tải gói nhận dạng tiếng Việt (một lần, ~20 MB)...", busyProgress = null)
                    HandwritingRecognizer.downloadModel()
                }
                _uiState.value = _uiState.value.copy(busyText = "Đang nhận dạng chữ viết...", busyProgress = null)
                val text = HandwritingRecognizer.recognizePage(page.strokes)
                updatePage(index) { it.copy(ocrText = text) }
                savePages()
                _uiState.value = _uiState.value.copy(
                    busyText = null,
                    ocrResult = text.ifEmpty { "(Không nhận dạng được chữ nào)" }
                )
            } catch (e: Throwable) {
                _uiState.value = _uiState.value.copy(busyText = null, busyProgress = null)
                setBanner("Nhận dạng lỗi: ${e.message ?: "cần kết nối mạng cho lần tải gói đầu tiên"}")
            }
        }
    }

    fun showSavedOcr() {
        val text = _uiState.value.currentPage.ocrText ?: return
        _uiState.value = _uiState.value.copy(ocrResult = text)
    }

    fun dismissOcr() {
        _uiState.value = _uiState.value.copy(ocrResult = null)
    }

    // ---------------------------------------------------------------- persistence

    private fun savePages() {
        try {
            storageFile.writeText(PageStorage.toJson(_uiState.value.pages))
        } catch (e: Throwable) {
            setBanner("Không lưu được ghi chú: ${e.message}")
        }
    }

    private fun loadSavedPages() {
        var pages = _uiState.value.pages
        if (storageFile.exists()) {
            try {
                val text = storageFile.readText()
                val loaded = PageStorage.fromJson(text)
                if (loaded.isNotEmpty()) pages = loaded
                // Pages from older versions get a permanent uid now (needed by Wi-Fi sync)
                if (loaded.isNotEmpty() && !text.contains("\"uid\"")) {
                    storageFile.writeText(PageStorage.toJson(loaded))
                }
            } catch (e: Throwable) {
                // Keep a backup of the unreadable file instead of losing it on the next save
                try {
                    storageFile.copyTo(File(storageFile.parentFile, "rowrite_pages_broken.json"), overwrite = true)
                } catch (e2: Throwable) {
                }
            }
        }
        val notebooks = loadNotebooks(pages)
        val active = prefs.getString("active_notebook", DEFAULT_NOTEBOOK)?.takeIf { it in notebooks } ?: DEFAULT_NOTEBOOK
        _uiState.value = _uiState.value.copy(
            pages = pages,
            currentPageIndex = pages.lastIndex,
            notebooks = notebooks,
            activeNotebook = active
        )
    }

    private fun sha1(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    override fun onCleared() {
        super.onCleared()
        bleManager.disconnect()
        BleForegroundService.stop(getApplication<Application>())
    }
}
