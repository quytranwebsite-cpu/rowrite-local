package com.local.rowrite

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.local.rowrite.ble.BleConnectionState
import com.local.rowrite.ble.DeviceInfo
import com.local.rowrite.ble.RoWriteBleManager
import com.local.rowrite.ble.RoWriteDeviceEvent
import com.local.rowrite.ble.RoWriteProtocol
import com.local.rowrite.ble.ScannedBleDevice
import com.local.rowrite.ble.SyncState
import com.local.rowrite.export.ExportHelper
import com.local.rowrite.model.DrawTool
import com.local.rowrite.model.InkStroke
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PageStorage
import com.local.rowrite.model.StrokePoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest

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
    val canRedo: Boolean = false
) {
    val currentPage: NotePage
        get() = pages.getOrElse(currentPageIndex) { pages.first() }
}

class RoWriteViewModel(application: Application) : AndroidViewModel(application) {
    val bleManager = RoWriteBleManager(application)
    private val storageFile = File(application.filesDir, "rowrite_pages.json")
    private val prefs = application.getSharedPreferences("rowrite_ui", android.content.Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow(RoWriteUiState())
    val uiState: StateFlow<RoWriteUiState> = _uiState.asStateFlow()

    val connectionState: StateFlow<BleConnectionState> = bleManager.connectionState
    val scannedDevices: StateFlow<List<ScannedBleDevice>> = bleManager.scannedDevices
    val connectedDeviceName: StateFlow<String?> = bleManager.connectedDeviceName
    val bleLogs: StateFlow<List<String>> = bleManager.logs
    val deviceInfo: StateFlow<DeviceInfo> = bleManager.deviceInfo
    val syncState: StateFlow<SyncState> = bleManager.syncState

    private val _autoSync = MutableStateFlow(prefs.getBoolean("auto_sync", true))
    val autoSync: StateFlow<Boolean> = _autoSync.asStateFlow()

    private val currentStrokeBuffer = mutableListOf<StrokePoint>()
    private var lastPenTime = 0L
    private var syncImported = 0
    private var syncSkipped = 0

    // Undo / redo as snapshots of (pageIndex, strokes)
    private val undoStack = ArrayDeque<Pair<Int, List<InkStroke>>>()
    private val redoStack = ArrayDeque<Pair<Int, List<InkStroke>>>()
    private var eraseGestureSnapshotTaken = false

    private var replayJob: Job? = null

    init {
        bleManager.autoSyncOnConnect = _autoSync.value
        loadSavedPages()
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
                setBanner(banner)
            }
        }
        viewModelScope.launch {
            bleManager.syncState.collect { s ->
                if (s.active) setBanner("Đang đồng bộ trang ${s.current}/${s.total}...")
            }
        }
    }

    private fun setBanner(text: String) {
        _uiState.value = _uiState.value.copy(statusBanner = text)
    }

    // ---------------------------------------------------------------- device events

    private fun handleDeviceEvent(event: RoWriteDeviceEvent) {
        when (event) {
            is RoWriteDeviceEvent.PointsReceived -> event.points.forEach { consumeBlePoint(it) }
            is RoWriteDeviceEvent.BatteryUpdate -> {
                if (event.percent <= 15) setBanner("Pin bảng yếu: ${event.percent}%")
            }
            is RoWriteDeviceEvent.StorageUpdate -> Unit
            is RoWriteDeviceEvent.HardwareButton -> handlePadEvent(event.eventCode, event.label)
            is RoWriteDeviceEvent.WorkModeChanged -> {
                if (!bleManager.syncState.value.active) {
                    val label = if (event.mode == 0) "Sẵn sàng viết (real-time)" else "Chế độ đồng bộ trang"
                    setBanner("Đã kết nối • $label")
                }
            }
            is RoWriteDeviceEvent.VersionInfo -> Unit
            is RoWriteDeviceEvent.OfflinePageDownloaded -> importOfflinePage(event.pageIndex, event.rawBytes)
            is RoWriteDeviceEvent.SyncFinished -> {
                setBanner(
                    if (event.total == 0) "Bảng không có trang nào"
                    else "Đồng bộ xong: $syncImported trang mới, $syncSkipped trang đã có"
                )
                syncImported = 0
                syncSkipped = 0
            }
        }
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
                if (bleManager.syncState.value.active) {
                    setBanner("Đang đồng bộ, vui lòng chờ...")
                } else {
                    commitActiveStroke("pad button 1")
                    setBanner("Nút 1: đồng bộ trang từ bảng...")
                    bleManager.syncAllPages()
                }
            }
            RoWriteProtocol.EVENT_BUTTON_2_TAP -> {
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
        val nextId = (state.pages.maxOfOrNull { it.id } ?: 0) + 1
        val newPage = NotePage(
            id = nextId,
            title = "Bảng #${pageIndex + 1}",
            strokes = strokes,
            syncKey = key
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
        _uiState.value = state.copy(pages = updated, currentPageIndex = cur, activeStroke = null)
        syncImported++
        if (!bleManager.syncState.value.active) {
            setBanner("Đã nhập ${strokes.size} nét từ trang #${pageIndex + 1} của bảng")
        }
        clearHistory()
        savePages()
    }

    // ---------------------------------------------------------------- touch drawing / eraser

    fun onTouchStart(sx: Float, sy: Float) {
        stopReplay()
        val s = _uiState.value
        if (s.tool == DrawTool.ERASER) {
            eraseGestureSnapshotTaken = false
            eraseAt(sx, sy)
            return
        }
        currentStrokeBuffer.clear()
        currentStrokeBuffer.add(StrokePoint(sx, sy, 1000f, System.currentTimeMillis()))
        _uiState.value = s.copy(
            activeStroke = InkStroke(currentStrokeBuffer.toList(), s.penColorArgb, s.penWidth, s.tool == DrawTool.HIGHLIGHTER)
        )
    }

    fun onTouchMove(sx: Float, sy: Float) {
        val s = _uiState.value
        if (s.tool == DrawTool.ERASER) {
            eraseAt(sx, sy)
            return
        }
        currentStrokeBuffer.add(StrokePoint(sx, sy, 1000f, System.currentTimeMillis()))
        _uiState.value = s.copy(
            activeStroke = InkStroke(currentStrokeBuffer.toList(), s.penColorArgb, s.penWidth, s.tool == DrawTool.HIGHLIGHTER)
        )
    }

    fun onTouchEnd() {
        if (_uiState.value.tool == DrawTool.ERASER) {
            if (eraseGestureSnapshotTaken) savePages()
            return
        }
        commitActiveStroke("touch")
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
            if (!eraseGestureSnapshotTaken) {
                pushUndo(s.currentPageIndex, page.strokes)
                eraseGestureSnapshotTaken = true
            }
            updatePage(s.currentPageIndex) { it.copy(strokes = keep) }
        }
    }

    // ---------------------------------------------------------------- tools

    fun setTool(tool: DrawTool) {
        _uiState.value = _uiState.value.copy(tool = tool)
    }

    fun setPenColor(argb: Long) {
        val s = _uiState.value
        _uiState.value = s.copy(penColorArgb = argb, tool = if (s.tool == DrawTool.ERASER) DrawTool.PEN else s.tool)
    }

    fun setPenWidth(width: Float) {
        _uiState.value = _uiState.value.copy(penWidth = width)
    }

    fun togglePressure() {
        _uiState.value = _uiState.value.copy(usePressure = !_uiState.value.usePressure)
    }

    fun setAutoSync(enabled: Boolean) {
        _autoSync.value = enabled
        bleManager.autoSyncOnConnect = enabled
        prefs.edit().putBoolean("auto_sync", enabled).apply()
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
        _uiState.value = _uiState.value.copy(currentPageIndex = idx)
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
        _uiState.value = _uiState.value.copy(currentPageIndex = idx)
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

    // ---------------------------------------------------------------- pages

    private fun updatePage(index: Int, transform: (NotePage) -> NotePage) {
        val pages = _uiState.value.pages.toMutableList()
        if (index !in pages.indices) return
        pages[index] = transform(pages[index])
        _uiState.value = _uiState.value.copy(pages = pages)
    }

    fun clearCurrentPage() {
        val s = _uiState.value
        currentStrokeBuffer.clear()
        if (s.currentPage.strokes.isEmpty()) return
        pushUndo(s.currentPageIndex, s.currentPage.strokes)
        updatePage(s.currentPageIndex) { it.copy(strokes = emptyList()) }
        _uiState.value = _uiState.value.copy(activeStroke = null)
        savePages()
    }

    fun selectPage(index: Int) {
        if (index in _uiState.value.pages.indices) {
            stopReplay()
            commitActiveStroke("switch page")
            _uiState.value = _uiState.value.copy(currentPageIndex = index, activeStroke = null)
        }
    }

    fun previousPage() = selectPage(_uiState.value.currentPageIndex - 1)

    fun nextPage() = selectPage(_uiState.value.currentPageIndex + 1)

    fun createNewPage() {
        stopReplay()
        val state = _uiState.value
        val nextId = (state.pages.maxOfOrNull { it.id } ?: 0) + 1
        val updated = state.pages + NotePage(id = nextId, title = "Trang $nextId")
        _uiState.value = state.copy(pages = updated, currentPageIndex = updated.lastIndex, activeStroke = null)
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

    fun deletePage(index: Int) {
        stopReplay()
        val s = _uiState.value
        if (index !in s.pages.indices) return
        val remaining = s.pages.filterIndexed { i, _ -> i != index }
        val pages = remaining.ifEmpty { listOf(NotePage(id = 1, title = "Trang 1")) }
        val cur = when {
            s.currentPageIndex > index -> s.currentPageIndex - 1
            s.currentPageIndex == index -> (index - 1).coerceAtLeast(0)
            else -> s.currentPageIndex
        }.coerceIn(0, pages.lastIndex)
        _uiState.value = s.copy(pages = pages, currentPageIndex = cur, activeStroke = null)
        clearHistory()
        savePages()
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
        val pages = if (allPages) s.pages.filter { it.strokes.isNotEmpty() } else listOf(s.currentPage)
        if (pages.isEmpty()) return "Không có trang nào có nét để xuất"
        val title = if (allPages) "tat_ca_${pages.size}_trang" else s.currentPage.title
        val uri = ExportHelper.exportPdf(getApplication<Application>(), pages, s.usePressure, title)
            ?: return "Lỗi xuất PDF"
        ExportHelper.shareFile(getApplication<Application>(), uri, "application/pdf")
        return "Đã lưu PDF (${pages.size} trang) vào Documents/QUYTM_ROWRITE"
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
        if (!storageFile.exists()) return
        try {
            val loaded = PageStorage.fromJson(storageFile.readText())
            if (loaded.isNotEmpty()) {
                _uiState.value = _uiState.value.copy(pages = loaded, currentPageIndex = loaded.lastIndex)
            }
        } catch (e: Throwable) {
            // Keep a backup of the unreadable file instead of losing it on the next save
            try {
                storageFile.copyTo(File(storageFile.parentFile, "rowrite_pages_broken.json"), overwrite = true)
            } catch (e2: Throwable) {
            }
        }
    }

    private fun sha1(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    override fun onCleared() {
        super.onCleared()
        bleManager.disconnect()
    }
}
