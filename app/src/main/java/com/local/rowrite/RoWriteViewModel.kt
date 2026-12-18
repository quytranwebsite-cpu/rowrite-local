package com.local.rowrite

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.local.rowrite.ble.BleConnectionState
import com.local.rowrite.ble.RoWriteBleManager
import com.local.rowrite.ble.RoWriteDeviceEvent
import com.local.rowrite.ble.RoWriteProtocol
import com.local.rowrite.ble.ScannedBleDevice
import com.local.rowrite.export.ExportHelper
import com.local.rowrite.model.InkStroke
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PageStorage
import com.local.rowrite.model.PaperAspect
import com.local.rowrite.model.StrokePoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

data class RoWriteUiState(
    val pages: List<NotePage> = listOf(NotePage(id = 1, title = "Trang 1")),
    val currentPageIndex: Int = 0,
    val activeStroke: InkStroke? = null,
    val penColorArgb: Long = 0xFF111827,
    val penWidth: Float = 4f,
    val usePressure: Boolean = true,
    val paperAspect: PaperAspect = PaperAspect.A5_PORTRAIT,
    val dynamicMaxX: Float = PaperAspect.A5_PORTRAIT.width,
    val dynamicMaxY: Float = PaperAspect.A5_PORTRAIT.height,
    val batteryPercent: Int? = null,
    val deviceStoragePages: Int? = null,
    val statusBanner: String = "Chưa kết nối bảng RoWrite",
    val lastPointDebug: String = "-"
) {
    val currentPage: NotePage
        get() = pages.getOrElse(currentPageIndex) { pages.first() }
}

class RoWriteViewModel(application: Application) : AndroidViewModel(application) {
    val bleManager = RoWriteBleManager(application)
    private val storageFile = File(application.filesDir, "rowrite_pages.json")

    private val _uiState = MutableStateFlow(RoWriteUiState())
    val uiState: StateFlow<RoWriteUiState> = _uiState.asStateFlow()

    val connectionState: StateFlow<BleConnectionState> = bleManager.connectionState
    val scannedDevices: StateFlow<List<ScannedBleDevice>> = bleManager.scannedDevices
    val connectedDeviceName: StateFlow<String?> = bleManager.connectedDeviceName
    val bleLogs: StateFlow<List<String>> = bleManager.logs

    private val currentStrokeBuffer = mutableListOf<StrokePoint>()

    init {
        loadSavedPages()
        viewModelScope.launch {
            bleManager.events.collect { event ->
                handleDeviceEvent(event)
            }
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
                _uiState.value = _uiState.value.copy(statusBanner = banner)
            }
        }
    }

    private fun handleDeviceEvent(event: RoWriteDeviceEvent) {
        when (event) {
            is RoWriteDeviceEvent.PointsReceived -> {
                for (pt in event.points) {
                    consumeBlePoint(pt)
                }
            }
            is RoWriteDeviceEvent.BatteryUpdate -> {
                _uiState.value = _uiState.value.copy(batteryPercent = event.percent)
            }
            is RoWriteDeviceEvent.StorageUpdate -> {
                _uiState.value = _uiState.value.copy(deviceStoragePages = event.pageCount)
            }
            is RoWriteDeviceEvent.HardwareButton -> {
                _uiState.value = _uiState.value.copy(statusBanner = event.label)
                if (event.eventCode == RoWriteProtocol.EVENT_CREATE_NEW_PAGE ||
                    event.eventCode == RoWriteProtocol.EVENT_BUTTON_1_TAP
                ) {
                    createNewPage()
                }
            }
            is RoWriteDeviceEvent.WorkModeChanged -> {
                val label = if (event.mode == 0) "Chế độ Real-time" else "Chế độ Đồng bộ trang"
                _uiState.value = _uiState.value.copy(statusBanner = "Đã kết nối • $label")
            }
            is RoWriteDeviceEvent.VersionInfo -> {
                _uiState.value = _uiState.value.copy(statusBanner = "Firmware: ${event.textHint}")
            }
            is RoWriteDeviceEvent.OfflinePageDownloaded -> {
                val pts = RoWriteProtocol.parseOfflinePage(event.rawBytes)
                if (pts.isNotEmpty()) {
                    importOfflinePoints(pts)
                } else {
                    _uiState.value = _uiState.value.copy(
                        statusBanner = "Trang offline #${event.pageIndex}: ${event.rawBytes.size} bytes, chưa giải mã được nét"
                    )
                }
            }
        }
    }

    private fun consumeBlePoint(pt: RoWriteProtocol.PenPoint) {
        val state = _uiState.value
        val fx = pt.x.toFloat()
        val fy = pt.y.toFloat()
        val newMaxX = maxOf(state.dynamicMaxX, fx + 50f)
        val newMaxY = maxOf(state.dynamicMaxY, fy + 50f)

        if (pt.pressure > 0) {
            currentStrokeBuffer.add(
                StrokePoint(
                    x = fx,
                    y = fy,
                    pressure = pt.pressure.toFloat(),
                    time = pt.time
                )
            )
            _uiState.value = state.copy(
                dynamicMaxX = newMaxX,
                dynamicMaxY = newMaxY,
                activeStroke = InkStroke(
                    points = currentStrokeBuffer.toList(),
                    colorArgb = state.penColorArgb,
                    baseWidth = state.penWidth
                ),
                lastPointDebug = "x=${pt.x} y=${pt.y} p=${pt.pressure}"
            )
        } else {
            commitActiveStroke(newMaxX, newMaxY, "hover x=${pt.x} y=${pt.y}")
        }
    }

    private fun commitActiveStroke(maxX: Float, maxY: Float, debugText: String) {
        val state = _uiState.value
        if (currentStrokeBuffer.isNotEmpty()) {
            val finished = InkStroke(
                points = currentStrokeBuffer.toList(),
                colorArgb = state.penColorArgb,
                baseWidth = state.penWidth
            )
            currentStrokeBuffer.clear()
            val updatedPages = state.pages.toMutableList()
            val page = updatedPages[state.currentPageIndex]
            updatedPages[state.currentPageIndex] = page.copy(strokes = page.strokes + finished)
            _uiState.value = state.copy(
                pages = updatedPages,
                activeStroke = null,
                dynamicMaxX = maxX,
                dynamicMaxY = maxY,
                lastPointDebug = debugText
            )
            savePages()
        } else {
            _uiState.value = state.copy(
                dynamicMaxX = maxX,
                dynamicMaxY = maxY,
                lastPointDebug = debugText
            )
        }
    }

    private fun importOfflinePoints(pts: List<RoWriteProtocol.PenPoint>) {
        val strokes = mutableListOf<InkStroke>()
        var buf = mutableListOf<StrokePoint>()
        for (pt in pts) {
            if (pt.pressure > 0) {
                buf.add(StrokePoint(pt.x.toFloat(), pt.y.toFloat(), pt.pressure.toFloat(), pt.time))
            } else if (buf.isNotEmpty()) {
                strokes.add(InkStroke(buf, _uiState.value.penColorArgb, _uiState.value.penWidth))
                buf = mutableListOf()
            }
        }
        if (buf.isNotEmpty()) {
            strokes.add(InkStroke(buf, _uiState.value.penColorArgb, _uiState.value.penWidth))
        }
        if (strokes.isNotEmpty()) {
            val nextId = (_uiState.value.pages.maxOfOrNull { it.id } ?: 0) + 1
            val newPage = NotePage(id = nextId, title = "Sync #$nextId", strokes = strokes)
            val updated = _uiState.value.pages + newPage
            val maxX = pts.maxOf { it.x }.toFloat() + 50f
            val maxY = pts.maxOf { it.y }.toFloat() + 50f
            _uiState.value = _uiState.value.copy(
                pages = updated,
                currentPageIndex = updated.lastIndex,
                dynamicMaxX = maxOf(_uiState.value.dynamicMaxX, maxX),
                dynamicMaxY = maxOf(_uiState.value.dynamicMaxY, maxY),
                statusBanner = "Đã nhập ${strokes.size} nét từ bộ nhớ bảng"
            )
            savePages()
        }
    }

    // Touch drawing support directly on screen (for testing or quick edits)
    fun onTouchStart(sensorX: Float, sensorY: Float) {
        currentStrokeBuffer.clear()
        currentStrokeBuffer.add(StrokePoint(sensorX, sensorY, 800f, System.currentTimeMillis()))
        _uiState.value = _uiState.value.copy(
            activeStroke = InkStroke(
                points = currentStrokeBuffer.toList(),
                colorArgb = _uiState.value.penColorArgb,
                baseWidth = _uiState.value.penWidth
            )
        )
    }

    fun onTouchMove(sensorX: Float, sensorY: Float) {
        currentStrokeBuffer.add(StrokePoint(sensorX, sensorY, 800f, System.currentTimeMillis()))
        _uiState.value = _uiState.value.copy(
            activeStroke = InkStroke(
                points = currentStrokeBuffer.toList(),
                colorArgb = _uiState.value.penColorArgb,
                baseWidth = _uiState.value.penWidth
            )
        )
    }

    fun onTouchEnd() {
        val s = _uiState.value
        commitActiveStroke(s.dynamicMaxX, s.dynamicMaxY, s.lastPointDebug)
    }

    fun setPenColor(argb: Long) {
        _uiState.value = _uiState.value.copy(penColorArgb = argb)
    }

    fun setPenWidth(width: Float) {
        _uiState.value = _uiState.value.copy(penWidth = width)
    }

    fun togglePressure() {
        _uiState.value = _uiState.value.copy(usePressure = !_uiState.value.usePressure)
    }

    fun setPaperAspect(aspect: PaperAspect) {
        _uiState.value = _uiState.value.copy(
            paperAspect = aspect,
            dynamicMaxX = aspect.width,
            dynamicMaxY = aspect.height
        )
    }

    fun undoLastStroke() {
        val state = _uiState.value
        val page = state.currentPage
        if (page.strokes.isEmpty()) return
        val updated = state.pages.toMutableList()
        updated[state.currentPageIndex] = page.copy(strokes = page.strokes.dropLast(1))
        _uiState.value = state.copy(pages = updated)
        savePages()
    }

    fun clearCurrentPage() {
        val state = _uiState.value
        val updated = state.pages.toMutableList()
        updated[state.currentPageIndex] = state.currentPage.copy(strokes = emptyList())
        _uiState.value = state.copy(pages = updated, activeStroke = null)
        currentStrokeBuffer.clear()
        savePages()
    }

    fun selectPage(index: Int) {
        if (index in _uiState.value.pages.indices) {
            _uiState.value = _uiState.value.copy(currentPageIndex = index, activeStroke = null)
            currentStrokeBuffer.clear()
        }
    }

    fun createNewPage() {
        val state = _uiState.value
        val nextId = (state.pages.maxOfOrNull { it.id } ?: 0) + 1
        val updated = state.pages + NotePage(id = nextId, title = "Trang $nextId")
        _uiState.value = state.copy(
            pages = updated,
            currentPageIndex = updated.lastIndex,
            activeStroke = null
        )
        currentStrokeBuffer.clear()
        savePages()
    }

    fun exportPngAndNotify(): String {
        val s = _uiState.value
        val uri = ExportHelper.exportPng(
            getApplication<Application>(),
            s.currentPage,
            s.dynamicMaxX,
            s.dynamicMaxY,
            s.usePressure
        )
        return if (uri != null) {
            ExportHelper.shareFile(getApplication<Application>(), uri, "image/png")
            "Đã lưu PNG vào Pictures/RoWriteLocal"
        } else {
            "Lỗi xuất PNG"
        }
    }

    fun exportSvgAndNotify(): String {
        val s = _uiState.value
        val uri = ExportHelper.exportSvg(
            getApplication<Application>(),
            s.currentPage,
            s.dynamicMaxX,
            s.dynamicMaxY,
            s.usePressure
        )
        return if (uri != null) {
            ExportHelper.shareFile(getApplication<Application>(), uri, "image/svg+xml")
            "Đã lưu SVG vào Documents/RoWriteLocal"
        } else {
            "Lỗi xuất SVG"
        }
    }

    private fun savePages() {
        try {
            storageFile.writeText(PageStorage.toJson(_uiState.value.pages))
        } catch (e: Throwable) {
        }
    }

    private fun loadSavedPages() {
        if (!storageFile.exists()) return
        try {
            val loaded = PageStorage.fromJson(storageFile.readText())
            if (loaded.isNotEmpty()) {
                _uiState.value = _uiState.value.copy(
                    pages = loaded,
                    currentPageIndex = loaded.lastIndex
                )
            }
        } catch (e: Throwable) {
        }
    }

    override fun onCleared() {
        super.onCleared()
        bleManager.disconnect()
    }
}
