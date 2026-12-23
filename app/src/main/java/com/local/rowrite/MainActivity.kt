package com.local.rowrite

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.local.rowrite.ble.BleConnectionState
import com.local.rowrite.export.ExportHelper
import com.local.rowrite.model.DEFAULT_NOTEBOOK
import com.local.rowrite.model.DrawTool
import com.local.rowrite.model.InkSettings
import com.local.rowrite.model.InkStroke
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PaperBackground
import com.local.rowrite.model.PaperSpec

class MainActivity : ComponentActivity() {
    private val viewModel: RoWriteViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val settings by viewModel.settings.collectAsState()
            val dark = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            val scheme = if (dark) {
                darkColorScheme(primary = Color(0xFF7AA7FF))
            } else {
                lightColorScheme(primary = Color(0xFF1F6FEB))
            }
            MaterialTheme(colorScheme = scheme) {
                RoWriteScreen(viewModel)
            }
        }
    }
}

private val InkColors = listOf(
    0xFF111827L, 0xFF2563EBL, 0xFFDC2626L, 0xFF16A34AL, 0xFF9333EAL, 0xFFF59E0BL
)

private enum class SortOrder { NEWEST, OLDEST, TITLE }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoWriteScreen(viewModel: RoWriteViewModel) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val uiState by viewModel.uiState.collectAsState()
    val connState by viewModel.connectionState.collectAsState()
    val scannedDevices by viewModel.scannedDevices.collectAsState()
    val connectedName by viewModel.connectedDeviceName.collectAsState()
    val logs by viewModel.bleLogs.collectAsState()
    val device by viewModel.deviceInfo.collectAsState()
    val sync by viewModel.syncState.collectAsState()
    val settings by viewModel.settings.collectAsState()

    var showBleSheet by remember { mutableStateOf(false) }
    var showDeviceSheet by remember { mutableStateOf(false) }
    var showLibrary by remember { mutableStateOf(false) }
    var showLogSheet by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showExportMenu by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var filterRoWriteOnly by remember { mutableStateOf(true) }
    var renameIndex by remember { mutableStateOf<Int?>(null) }
    var deleteIndex by remember { mutableStateOf<Int?>(null) }
    var moveIndex by remember { mutableStateOf<Int?>(null) }
    var showNewNotebook by remember { mutableStateOf(false) }
    var manageNotebook by remember { mutableStateOf<String?>(null) }
    var confirmWipeDevice by remember { mutableStateOf(false) }
    var syncIndex by remember { mutableStateOf(0) }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
    val optionalPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyArray()
        }
    }
    fun hasPermissions(): Boolean = requiredPermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (requiredPermissions.all { grants[it] == true || hasPermissions() }) {
            if (!viewModel.bleManager.reconnectLast()) {
                showBleSheet = true
                viewModel.bleManager.startScan(filterRoWriteOnly)
            }
        } else {
            Toast.makeText(context, "Cần quyền Bluetooth để kết nối bảng RoWrite", Toast.LENGTH_LONG).show()
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importBackup(uri)
    }

    fun openScanner() {
        if (hasPermissions()) {
            showBleSheet = true
            viewModel.bleManager.startScan(filterRoWriteOnly)
        } else {
            permLauncher.launch(requiredPermissions + optionalPermissions)
        }
    }

    fun onBluetoothButton() {
        when {
            connState == BleConnectionState.READY ||
                connState == BleConnectionState.DISCOVERING_SERVICES -> showDeviceSheet = true
            !hasPermissions() -> permLauncher.launch(requiredPermissions + optionalPermissions)
            !viewModel.bleManager.isBluetoothEnabled() ->
                Toast.makeText(context, "Hãy bật Bluetooth trên điện thoại", Toast.LENGTH_LONG).show()
            viewModel.bleManager.lastDeviceName() != null &&
                connState == BleConnectionState.DISCONNECTED -> {
                viewModel.bleManager.reconnectLast()
                Toast.makeText(context, "Đang kết nối lại ${viewModel.bleManager.lastDeviceName()}...", Toast.LENGTH_SHORT).show()
            }
            else -> openScanner()
        }
    }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    // Auto-reconnect to the last pad when the app opens (like the original app)
    LaunchedEffect(Unit) {
        if (hasPermissions() && viewModel.bleManager.isBluetoothEnabled()) {
            viewModel.bleManager.reconnectLast()
        }
        if (optionalPermissions.isNotEmpty() && hasPermissions() &&
            optionalPermissions.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        ) {
            permLauncher.launch(optionalPermissions)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("QUYTM ROWRITE", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(
                            text = connectedName?.let { "$it • ${uiState.statusBanner}" } ?: uiState.statusBanner,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (connState == BleConnectionState.READY) Color(0xFF16A34A) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    device.batteryPercent?.let { bat ->
                        if (connState == BleConnectionState.READY) {
                            Text("$bat%", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    IconButton(onClick = { onBluetoothButton() }) {
                        Icon(
                            imageVector = if (connState == BleConnectionState.READY) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                            contentDescription = "Kết nối bảng",
                            tint = if (connState == BleConnectionState.READY) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(onClick = { showLibrary = true }) {
                        Icon(Icons.Default.PhotoLibrary, contentDescription = "Thư viện")
                    }
                    Box {
                        IconButton(onClick = { showExportMenu = true }) {
                            Icon(Icons.Default.Share, contentDescription = "Xuất / chia sẻ")
                        }
                        DropdownMenu(expanded = showExportMenu, onDismissRequest = { showExportMenu = false }) {
                            DropdownMenuItem(text = { Text("Xuất PDF trang này") }, onClick = {
                                showExportMenu = false
                                toast(viewModel.exportPdf(false))
                            })
                            DropdownMenuItem(text = { Text("Xuất PDF tất cả trang") }, onClick = {
                                showExportMenu = false
                                toast(viewModel.exportPdf(true))
                            })
                            DropdownMenuItem(text = { Text("Xuất ảnh PNG") }, onClick = {
                                showExportMenu = false
                                toast(viewModel.exportPng())
                            })
                            DropdownMenuItem(text = { Text("Xuất SVG (vector)") }, onClick = {
                                showExportMenu = false
                                toast(viewModel.exportSvg())
                            })
                            DropdownMenuItem(text = { Text("Xuất video MP4 quá trình viết") }, onClick = {
                                showExportMenu = false
                                viewModel.exportVideo()
                            })
                        }
                    }
                    Box {
                        IconButton(onClick = { showMoreMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Thêm")
                        }
                        DropdownMenu(expanded = showMoreMenu, onDismissRequest = { showMoreMenu = false }) {
                            DropdownMenuItem(text = { Text("Nhận dạng chữ viết → văn bản") }, onClick = {
                                showMoreMenu = false
                                viewModel.recognizeCurrentPage()
                            })
                            if (uiState.currentPage.ocrText != null) {
                                DropdownMenuItem(text = { Text("Xem văn bản đã nhận dạng") }, onClick = {
                                    showMoreMenu = false
                                    viewModel.showSavedOcr()
                                })
                            }
                            HorizontalDivider()
                            PaperBackground.entries.forEach { bg ->
                                DropdownMenuItem(
                                    text = {
                                        Text((if (uiState.currentPage.background == bg) "✓ " else "    ") + "Nền: ${bg.label}")
                                    },
                                    onClick = {
                                        showMoreMenu = false
                                        viewModel.setPageBackground(uiState.currentPageIndex, bg)
                                    }
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("Sao lưu tất cả ghi chú (.zip)") }, onClick = {
                                showMoreMenu = false
                                toast(viewModel.exportBackup())
                            })
                            DropdownMenuItem(text = { Text("Khôi phục từ bản sao lưu") }, onClick = {
                                showMoreMenu = false
                                restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                            })
                            HorizontalDivider()
                            DropdownMenuItem(text = { Text("Cài đặt") }, onClick = {
                                showMoreMenu = false
                                showSettings = true
                            })
                            DropdownMenuItem(text = { Text("Nhật ký BLE (chẩn đoán)") }, onClick = {
                                showMoreMenu = false
                                showLogSheet = true
                            })
                        }
                    }
                }
            )
        }
    ) { padding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
        ) {
            val landscape = maxWidth > maxHeight && maxWidth >= 600.dp
            Column(modifier = Modifier.fillMaxSize()) {
                if (sync.active) {
                    LinearProgressIndicator(
                        progress = { if (sync.total > 0) sync.current.toFloat() / sync.total else 0f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                uiState.busyText?.let { busy ->
                    val p = uiState.busyProgress
                    if (p != null) {
                        LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Text(busy, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp))
                }
                if (landscape) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        PaperArea(viewModel, uiState, Modifier.weight(1f).fillMaxHeight())
                        Surface(tonalElevation = 2.dp, modifier = Modifier.width(340.dp).fillMaxHeight()) {
                            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                                PageHeader(viewModel, uiState, connState) { renameIndex = it }
                                ToolPanel(viewModel, uiState)
                            }
                        }
                    }
                } else {
                    PageHeader(viewModel, uiState, connState) { renameIndex = it }
                    PaperArea(viewModel, uiState, Modifier.weight(1f).fillMaxWidth())
                    Surface(tonalElevation = 3.dp, shadowElevation = 4.dp) {
                        ToolPanel(viewModel, uiState)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ scanner sheet
    if (showBleSheet) {
        ModalBottomSheet(onDismissRequest = {
            viewModel.bleManager.stopScan()
            showBleSheet = false
        }) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Chọn bảng RoWrite", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    TextButton(onClick = { viewModel.bleManager.startScan(filterRoWriteOnly) }) {
                        Text(if (connState == BleConnectionState.SCANNING) "Đang quét..." else "Quét lại")
                    }
                }
                Text(
                    "Bật nguồn bảng (đèn xanh nhấp nháy), để bảng gần điện thoại.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = filterRoWriteOnly, onCheckedChange = {
                        filterRoWriteOnly = it
                        viewModel.bleManager.startScan(it)
                    })
                    Text("Chỉ hiện bảng RoWrite", fontSize = 13.sp)
                }
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 380.dp)) {
                    if (scannedDevices.isEmpty()) {
                        item {
                            Text(
                                "Chưa thấy bảng. Nhấn nút nguồn trên bảng rồi bấm \"Quét lại\".",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(vertical = 16.dp)
                            )
                        }
                    }
                    items(scannedDevices, key = { it.address }) { item ->
                        ListItem(
                            headlineContent = {
                                Text(
                                    item.name + if (item.hasRoWriteService) "  [RoWrite]" else "",
                                    fontWeight = if (item.hasRoWriteService) FontWeight.Bold else FontWeight.Normal
                                )
                            },
                            supportingContent = { Text("${item.address} • ${item.rssi} dBm") },
                            trailingContent = {
                                Button(onClick = {
                                    viewModel.bleManager.connect(item)
                                    showBleSheet = false
                                }) { Text("Kết nối") }
                            }
                        )
                        HorizontalDivider()
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // ------------------------------------------------------------------ device sheet
    if (showDeviceSheet) {
        ModalBottomSheet(onDismissRequest = { showDeviceSheet = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("Thiết bị", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.height(8.dp))
                InfoRow("Tên", device.name ?: "-")
                InfoRow("Địa chỉ", device.address ?: "-")
                InfoRow("Firmware", device.firmware ?: "-")
                InfoRow(
                    "Pin",
                    device.batteryPercent?.let { "$it%" + if (device.charging) " (đang sạc)" else "" } ?: "-"
                )
                InfoRow(
                    "Bộ nhớ bảng",
                    device.pageCount?.let {
                        val usedKb = device.usedBytes / 1024
                        val totalMb = device.totalBytes / (1024 * 1024)
                        "$it trang • $usedKb KB / $totalMb MB"
                    } ?: "-"
                )
                InfoRow("Nút 1 / Nút 2", "Đồng bộ / Trang mới")
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (sync.active) {
                        Button(onClick = { viewModel.bleManager.cancelSync() }) {
                            Text("Dừng đồng bộ (${sync.current}/${sync.total})")
                        }
                    } else {
                        Button(onClick = { viewModel.bleManager.syncAllPages() }) {
                            Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Đồng bộ tất cả trang")
                        }
                    }
                    OutlinedButton(onClick = {
                        viewModel.bleManager.requestBattery()
                        viewModel.bleManager.requestStorageInfo()
                    }) { Text("Làm mới") }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = {
                        viewModel.bleManager.disconnect()
                        showDeviceSheet = false
                    }) { Text("Ngắt kết nối") }
                    OutlinedButton(onClick = {
                        viewModel.bleManager.disconnect()
                        viewModel.bleManager.forgetLastDevice()
                        showDeviceSheet = false
                        openScanner()
                    }) { Text("Đổi bảng khác") }
                    OutlinedButton(onClick = { confirmWipeDevice = true }) {
                        Text("Xóa bộ nhớ bảng", color = Color(0xFFDC2626))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row {
                    TextButton(onClick = {
                        showDeviceSheet = false
                        showSettings = true
                    }) { Text("Cài đặt") }
                    TextButton(onClick = {
                        showDeviceSheet = false
                        showLogSheet = true
                    }) {
                        Icon(Icons.Default.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Nhật ký BLE")
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // ------------------------------------------------------------------ settings
    if (showSettings) {
        ModalBottomSheet(onDismissRequest = { showSettings = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text("Cài đặt", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.height(8.dp))
                SettingSwitch("Tự đồng bộ trang khi kết nối", settings.autoSync) { v ->
                    viewModel.updateSettings { it.copy(autoSync = v) }
                }
                SettingSwitch(
                    "Tự xóa bộ nhớ bảng sau khi đồng bộ xong",
                    settings.autoWipeAfterSync,
                    "Chỉ xóa khi mọi trang đã về app an toàn. Nên bật sao lưu định kỳ."
                ) { v -> viewModel.updateSettings { it.copy(autoWipeAfterSync = v) } }
                SettingSwitch("Làm mượt nét chữ", settings.smoothing) { v ->
                    viewModel.updateSettings { it.copy(smoothing = v) }
                }
                SettingSwitch("Nét dày mỏng theo lực nhấn", uiState.usePressure) { _ ->
                    viewModel.togglePressure()
                }
                Text("Độ nhạy lực nhấn", fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Nhạy", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Slider(
                        value = settings.pressureGamma,
                        onValueChange = { g -> viewModel.updateSettings { it.copy(pressureGamma = g) } },
                        valueRange = 0.4f..2.2f,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                    )
                    Text("Cứng", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("Giao diện", fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(ThemeMode.SYSTEM to "Theo máy", ThemeMode.LIGHT to "Sáng", ThemeMode.DARK to "Tối").forEach { (mode, label) ->
                        FilterChip(
                            selected = settings.themeMode == mode,
                            onClick = { viewModel.updateSettings { it.copy(themeMode = mode) } },
                            label = { Text(label) }
                        )
                    }
                }
                Text("Nền giấy mặc định cho trang mới", fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PaperBackground.entries.forEach { bg ->
                        FilterChip(
                            selected = settings.defaultBackground == bg,
                            onClick = { viewModel.updateSettings { it.copy(defaultBackground = bg) } },
                            label = { Text(bg.label) }
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    "App chạy hoàn toàn offline. Chỉ tính năng nhận dạng chữ cần mạng một lần để tải gói tiếng Việt của Google.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    // ------------------------------------------------------------------ library
    if (showLibrary) {
        LibrarySheet(
            viewModel = viewModel,
            uiState = uiState,
            onDismiss = { showLibrary = false },
            onRename = { renameIndex = it },
            onDelete = { deleteIndex = it },
            onMove = { moveIndex = it },
            onNewNotebook = { showNewNotebook = true },
            onManageNotebook = { manageNotebook = it }
        )
    }

    // ------------------------------------------------------------------ BLE log
    if (showLogSheet) {
        ModalBottomSheet(onDismissRequest = { showLogSheet = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Text("Nhật ký BLE", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text("Tọa độ gần nhất: ${uiState.lastPointDebug}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = { viewModel.bleManager.setRealTimeMode() }) { Text("Real-time", fontSize = 12.sp) }
                    OutlinedButton(onClick = {
                        viewModel.bleManager.verboseLog = true
                        viewModel.bleManager.syncOfflinePage(syncIndex)
                        syncIndex += 1
                    }) { Text("Sync trang #$syncIndex (hex)", fontSize = 12.sp) }
                    OutlinedButton(onClick = { syncIndex = 0 }) { Text("Về #0", fontSize = 12.sp) }
                    OutlinedButton(onClick = {
                        clipboard.setText(AnnotatedString(logs.joinToString("\n")))
                        toast("Đã copy ${logs.size} dòng log")
                    }) { Text("Copy log", fontSize = 12.sp) }
                    OutlinedButton(onClick = { viewModel.bleManager.clearLogs() }) { Text("Xóa log", fontSize = 12.sp) }
                }
                Spacer(Modifier.height(10.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                        .background(Color(0xFF111827), RoundedCornerShape(8.dp))
                        .padding(8.dp)
                ) {
                    items(logs) { line ->
                        Text(line, color = Color(0xFFD1FAE5), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // ------------------------------------------------------------------ dialogs
    renameIndex?.let { idx ->
        var text by remember(idx) { mutableStateOf(uiState.pages.getOrNull(idx)?.title ?: "") }
        AlertDialog(
            onDismissRequest = { renameIndex = null },
            title = { Text("Đổi tên trang") },
            text = { OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.renamePage(idx, text)
                    renameIndex = null
                }) { Text("Lưu") }
            },
            dismissButton = { TextButton(onClick = { renameIndex = null }) { Text("Hủy") } }
        )
    }

    deleteIndex?.let { idx ->
        AlertDialog(
            onDismissRequest = { deleteIndex = null },
            title = { Text("Xóa trang?") },
            text = { Text("Trang \"${uiState.pages.getOrNull(idx)?.title ?: ""}\" sẽ bị xóa khỏi app (không xóa trên bảng).") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deletePage(idx)
                    deleteIndex = null
                }) { Text("Xóa", color = Color(0xFFDC2626)) }
            },
            dismissButton = { TextButton(onClick = { deleteIndex = null }) { Text("Hủy") } }
        )
    }

    moveIndex?.let { idx ->
        AlertDialog(
            onDismissRequest = { moveIndex = null },
            title = { Text("Chuyển sang sổ") },
            text = {
                Column {
                    uiState.notebooks.forEach { nb ->
                        val current = uiState.pages.getOrNull(idx)?.notebook == nb
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.movePageToNotebook(idx, nb)
                                    moveIndex = null
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = current, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(nb)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { moveIndex = null }) { Text("Đóng") } }
        )
    }

    if (showNewNotebook) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewNotebook = false },
            title = { Text("Sổ mới") },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, placeholder = { Text("Tên sổ") }) },
            confirmButton = {
                TextButton(onClick = {
                    if (viewModel.addNotebook(name)) {
                        viewModel.setActiveNotebook(name.trim())
                        showNewNotebook = false
                    } else {
                        toast("Tên sổ trống hoặc đã có")
                    }
                }) { Text("Tạo") }
            },
            dismissButton = { TextButton(onClick = { showNewNotebook = false }) { Text("Hủy") } }
        )
    }

    manageNotebook?.let { nb ->
        var name by remember(nb) { mutableStateOf(nb) }
        AlertDialog(
            onDismissRequest = { manageNotebook = null },
            title = { Text("Sổ \"$nb\"") },
            text = {
                Column {
                    OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("Tên sổ") })
                    if (nb != DEFAULT_NOTEBOOK) {
                        Spacer(Modifier.height(8.dp))
                        TextButton(onClick = {
                            viewModel.deleteNotebook(nb)
                            manageNotebook = null
                        }) { Text("Xóa sổ (trang chuyển về \"$DEFAULT_NOTEBOOK\")", color = Color(0xFFDC2626)) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (name.trim() == nb || viewModel.renameNotebook(nb, name)) {
                        manageNotebook = null
                    } else {
                        toast("Tên sổ trống hoặc đã có")
                    }
                }) { Text("Lưu") }
            },
            dismissButton = { TextButton(onClick = { manageNotebook = null }) { Text("Hủy") } }
        )
    }

    uiState.ocrResult?.let { text ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissOcr() },
            title = { Text("Văn bản nhận dạng") },
            text = {
                SelectionContainer {
                    Text(text, modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(text))
                    toast("Đã copy văn bản")
                }) { Text("Copy") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        context.startActivity(Intent.createChooser(send, "Chia sẻ văn bản"))
                    }) { Text("Chia sẻ") }
                    TextButton(onClick = { viewModel.dismissOcr() }) { Text("Đóng") }
                }
            }
        )
    }

    if (confirmWipeDevice) {
        AlertDialog(
            onDismissRequest = { confirmWipeDevice = false },
            title = { Text("Xóa toàn bộ trang trong bảng?") },
            text = {
                Text("Mọi trang lưu trong bộ nhớ bảng RoWrite sẽ bị xóa vĩnh viễn. Các trang đã đồng bộ vào app vẫn giữ nguyên. Nên bấm \"Đồng bộ tất cả trang\" trước.")
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.bleManager.deleteAllPagesOnDevice()
                    confirmWipeDevice = false
                }) { Text("Xóa vĩnh viễn", color = Color(0xFFDC2626)) }
            },
            dismissButton = { TextButton(onClick = { confirmWipeDevice = false }) { Text("Hủy") } }
        )
    }
}

// ====================================================================== page header

@Composable
private fun PageHeader(
    viewModel: RoWriteViewModel,
    uiState: RoWriteUiState,
    connState: BleConnectionState,
    onRename: (Int) -> Unit
) {
    val page = uiState.currentPage
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = { viewModel.previousPage() }, enabled = uiState.currentPageIndex > 0) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Trang trước")
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable { onRename(uiState.currentPageIndex) },
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(page.title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${uiState.currentPageIndex + 1}/${uiState.pages.size} • ${page.notebook}",
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        IconButton(onClick = { viewModel.nextPage() }, enabled = uiState.currentPageIndex < uiState.pages.lastIndex) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Trang sau")
        }
        IconButton(onClick = { viewModel.setImportant(uiState.currentPageIndex, !page.important) }) {
            Icon(
                if (page.important) Icons.Default.Star else Icons.Default.StarBorder,
                contentDescription = "Trang quan trọng",
                tint = if (page.important) Color(0xFFF59E0B) else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        IconButton(onClick = {
            viewModel.createNewPage()
            if (connState == BleConnectionState.READY) viewModel.bleManager.requestNewPageOnDevice()
        }) {
            Icon(Icons.Default.Add, contentDescription = "Trang mới")
        }
    }
}

// ====================================================================== tools

@Composable
private fun ToolPanel(viewModel: RoWriteViewModel, uiState: RoWriteUiState) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = uiState.tool == DrawTool.PEN,
                onClick = { viewModel.setTool(DrawTool.PEN) },
                label = { Text("Bút", fontSize = 12.sp) },
                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp)) }
            )
            FilterChip(
                selected = uiState.tool == DrawTool.HIGHLIGHTER,
                onClick = { viewModel.setTool(DrawTool.HIGHLIGHTER) },
                label = { Text("Dạ quang", fontSize = 12.sp) },
                leadingIcon = { Icon(Icons.Default.BorderColor, contentDescription = null, modifier = Modifier.size(16.dp)) }
            )
            FilterChip(
                selected = uiState.tool == DrawTool.ERASER,
                onClick = { viewModel.setTool(DrawTool.ERASER) },
                label = { Text("Tẩy", fontSize = 12.sp) },
                leadingIcon = { Icon(Icons.Default.Clear, contentDescription = null, modifier = Modifier.size(16.dp)) }
            )
            FilterChip(
                selected = uiState.tool == DrawTool.SELECT,
                onClick = { viewModel.setTool(DrawTool.SELECT) },
                label = { Text("Chọn vùng", fontSize = 12.sp) },
                leadingIcon = { Icon(Icons.Default.Gesture, contentDescription = null, modifier = Modifier.size(16.dp)) }
            )
            IconButton(onClick = { viewModel.undo() }, enabled = uiState.canUndo) {
                Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Hoàn tác")
            }
            IconButton(onClick = { viewModel.redo() }, enabled = uiState.canRedo) {
                Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Làm lại")
            }
            IconButton(onClick = { viewModel.toggleReplay() }) {
                Icon(
                    if (uiState.replayPoints != null) Icons.Default.Stop else Icons.Default.PlayArrow,
                    contentDescription = "Phát lại"
                )
            }
            IconButton(onClick = { viewModel.clearCurrentPage() }) {
                Icon(Icons.Default.DeleteOutline, contentDescription = "Xóa nét trên trang")
            }
        }
        if (uiState.tool == DrawTool.SELECT) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (uiState.selection.isEmpty()) {
                    Text(
                        "Khoanh vùng quanh nét để chọn. Kéo trong khung để di chuyển.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text("${uiState.selection.size} nét", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    OutlinedButton(onClick = { viewModel.scaleSelection(1.15f) }) { Text("Phóng to", fontSize = 12.sp) }
                    OutlinedButton(onClick = { viewModel.scaleSelection(0.87f) }) { Text("Thu nhỏ", fontSize = 12.sp) }
                    OutlinedButton(onClick = { viewModel.deleteSelection() }) { Text("Xóa", fontSize = 12.sp, color = Color(0xFFDC2626)) }
                    TextButton(onClick = { viewModel.clearSelection() }) { Text("Bỏ chọn", fontSize = 12.sp) }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            InkColors.forEach { argb ->
                val selected = uiState.penColorArgb == argb && uiState.tool != DrawTool.ERASER
                Box(
                    modifier = Modifier
                        .padding(end = 6.dp)
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(Color(argb))
                        .border(
                            width = if (selected) 3.dp else 1.dp,
                            color = if (selected) Color(0xFF93C5FD) else Color(0xFFD1D5DB),
                            shape = CircleShape
                        )
                        .clickable { viewModel.setPenColor(argb) }
                )
            }
            Slider(
                value = uiState.penWidth,
                onValueChange = { viewModel.setPenWidth(it) },
                valueRange = 1.5f..12f,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun SettingSwitch(title: String, checked: Boolean, hint: String? = null, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            if (hint != null) Text(hint, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(110.dp))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

// ====================================================================== library

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibrarySheet(
    viewModel: RoWriteViewModel,
    uiState: RoWriteUiState,
    onDismiss: () -> Unit,
    onRename: (Int) -> Unit,
    onDelete: (Int) -> Unit,
    onMove: (Int) -> Unit,
    onNewNotebook: () -> Unit,
    onManageNotebook: (String) -> Unit
) {
    var query by remember { mutableStateOf("") }
    var filterNotebook by remember { mutableStateOf<String?>(null) }
    var onlyStarred by remember { mutableStateOf(false) }
    var sort by remember { mutableStateOf(SortOrder.NEWEST) }

    val visible = remember(uiState.pages, query, filterNotebook, onlyStarred, sort) {
        val q = query.trim()
        uiState.pages.withIndex()
            .filter { (_, p) ->
                (filterNotebook == null || p.notebook == filterNotebook) &&
                    (!onlyStarred || p.important) &&
                    (q.isEmpty() || p.title.contains(q, ignoreCase = true) || (p.ocrText?.contains(q, ignoreCase = true) == true))
            }
            .let { list ->
                when (sort) {
                    SortOrder.NEWEST -> list.sortedByDescending { it.value.createdAt }
                    SortOrder.OLDEST -> list.sortedBy { it.value.createdAt }
                    SortOrder.TITLE -> list.sortedBy { it.value.title.lowercase() }
                }
            }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Thư viện (${visible.size}/${uiState.pages.size} trang)", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                TextButton(onClick = {
                    filterNotebook?.let { viewModel.setActiveNotebook(it) }
                    viewModel.createNewPage()
                    onDismiss()
                }) { Text("+ Trang mới") }
            }
            // Notebooks
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(selected = filterNotebook == null, onClick = { filterNotebook = null }, label = { Text("Tất cả") })
                uiState.notebooks.forEach { nb ->
                    val count = uiState.pages.count { it.notebook == nb }
                    FilterChip(
                        selected = filterNotebook == nb,
                        onClick = {
                            if (filterNotebook == nb) {
                                onManageNotebook(nb)
                            } else {
                                filterNotebook = nb
                                viewModel.setActiveNotebook(nb)
                            }
                        },
                        label = { Text("$nb ($count)") },
                        leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    )
                }
                AssistChip(onClick = onNewNotebook, label = { Text("+ Sổ") })
            }
            if (filterNotebook != null) {
                Text(
                    "Trang mới sẽ vào sổ \"$filterNotebook\". Chạm lại vào sổ để đổi tên/xóa.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Tìm theo tên trang hoặc chữ đã nhận dạng") },
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(selected = sort == SortOrder.NEWEST, onClick = { sort = SortOrder.NEWEST }, label = { Text("Mới nhất") })
                FilterChip(selected = sort == SortOrder.OLDEST, onClick = { sort = SortOrder.OLDEST }, label = { Text("Cũ nhất") })
                FilterChip(selected = sort == SortOrder.TITLE, onClick = { sort = SortOrder.TITLE }, label = { Text("Tên A-Z") })
                FilterChip(selected = onlyStarred, onClick = { onlyStarred = !onlyStarred }, label = { Text("★ Quan trọng") })
            }
            Spacer(Modifier.height(6.dp))
            if (visible.isEmpty()) {
                Text(
                    "Không có trang nào.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp)
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 104.dp),
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                items(visible, key = { it.value.id }) { entry ->
                    val idx = entry.index
                    val p = entry.value
                    PageThumbnail(
                        page = p,
                        selected = idx == uiState.currentPageIndex,
                        onOpen = {
                            viewModel.selectPage(idx)
                            onDismiss()
                        },
                        onRename = { onRename(idx) },
                        onDelete = { onDelete(idx) },
                        onMove = { onMove(idx) },
                        onToggleStar = { viewModel.setImportant(idx, !p.important) }
                    )
                }
            }
        }
    }
}

@Composable
private fun PageThumbnail(
    page: NotePage,
    selected: Boolean,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onMove: () -> Unit,
    onToggleStar: () -> Unit
) {
    Column {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(PaperSpec.ASPECT)
                .clip(RoundedCornerShape(4.dp))
                .background(Color.White)
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) Color(0xFF2563EB) else Color(0xFFD1D5DB),
                    shape = RoundedCornerShape(4.dp)
                )
                .clickable { onOpen() }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawPaperBackground(page.background)
                val sx = size.width / PaperSpec.SENSOR_WIDTH
                val sy = size.height / PaperSpec.SENSOR_HEIGHT
                page.strokes.forEach { drawInk(it, sx, sy, usePressure = false, maxPoints = Int.MAX_VALUE, smooth = false) }
            }
            if (page.important) {
                Icon(
                    Icons.Default.Star,
                    contentDescription = null,
                    tint = Color(0xFFF59E0B),
                    modifier = Modifier.align(Alignment.TopEnd).padding(2.dp).size(16.dp)
                )
            }
        }
        Text(page.title, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
        Row {
            Icon(Icons.Default.Edit, contentDescription = "Đổi tên", tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(26.dp).clickable { onRename() }.padding(4.dp))
            Icon(Icons.Default.Folder, contentDescription = "Chuyển sổ", tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(26.dp).clickable { onMove() }.padding(4.dp))
            Icon(if (page.important) Icons.Default.Star else Icons.Default.StarBorder, contentDescription = "Quan trọng",
                tint = Color(0xFFF59E0B), modifier = Modifier.size(26.dp).clickable { onToggleStar() }.padding(4.dp))
            Icon(Icons.Default.DeleteOutline, contentDescription = "Xóa", tint = Color(0xFFDC2626),
                modifier = Modifier.size(26.dp).clickable { onDelete() }.padding(4.dp))
        }
    }
}

// ====================================================================== paper (zoom + draw)

@Composable
private fun PaperArea(viewModel: RoWriteViewModel, uiState: RoWriteUiState, modifier: Modifier) {
    BoxWithConstraints(
        modifier = modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        val ratio = PaperSpec.ASPECT
        val matchHeight = (maxWidth / maxHeight) > ratio
        val selectionBox = if (uiState.selection.isNotEmpty()) viewModel.selectionBounds() else null
        ZoomablePaper(
            uiState = uiState,
            selectionBox = selectionBox,
            onTouchStart = viewModel::onTouchStart,
            onTouchMove = viewModel::onTouchMove,
            onTouchEnd = viewModel::onTouchEnd,
            onTouchCancel = viewModel::onTouchCancel,
            modifier = (if (matchHeight) {
                Modifier.fillMaxHeight().aspectRatio(ratio, matchHeightConstraintsFirst = true)
            } else {
                Modifier.fillMaxWidth().aspectRatio(ratio, matchHeightConstraintsFirst = false)
            })
                .shadow(4.dp, RoundedCornerShape(6.dp))
                .clip(RoundedCornerShape(6.dp))
                .background(Color.White)
        )
    }
}

/**
 * The paper: one finger draws (pen, highlighter, eraser, lasso), two fingers pinch-zoom and pan.
 */
@Composable
private fun ZoomablePaper(
    uiState: RoWriteUiState,
    selectionBox: FloatArray?,
    onTouchStart: (Float, Float) -> Unit,
    onTouchMove: (Float, Float) -> Unit,
    onTouchEnd: () -> Unit,
    onTouchCancel: () -> Unit,
    modifier: Modifier
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val page = uiState.currentPage

    Box(modifier = modifier.clipToBounds()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        fun toSensor(p: Offset): Offset {
                            val cx = w / 2f
                            val cy = h / 2f
                            val lx = (p.x - offset.x - cx) / scale + cx
                            val ly = (p.y - offset.y - cy) / scale + cy
                            return Offset(lx / w * PaperSpec.SENSOR_WIDTH, ly / h * PaperSpec.SENSOR_HEIGHT)
                        }
                        val start = toSensor(down.position)
                        onTouchStart(start.x, start.y)
                        down.consume()
                        var multi = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2) {
                                if (!multi) {
                                    multi = true
                                    onTouchCancel()
                                }
                                val zoom = event.calculateZoom()
                                val pan = event.calculatePan()
                                val newScale = (scale * zoom).coerceIn(1f, 5f)
                                val maxX = (newScale - 1f) * w / 2f
                                val maxY = (newScale - 1f) * h / 2f
                                scale = newScale
                                offset = Offset(
                                    (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    (offset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                                event.changes.forEach { it.consume() }
                            } else if (!multi) {
                                val c = pressed[0]
                                val sp = toSensor(c.position)
                                onTouchMove(sp.x, sp.y)
                                c.consume()
                            }
                        }
                        if (!multi) onTouchEnd()
                    }
                }
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    }
            ) {
                drawRect(Color.White)
                drawPaperBackground(page.background)
                val sx = size.width / PaperSpec.SENSOR_WIDTH
                val sy = size.height / PaperSpec.SENSOR_HEIGHT
                val smooth = InkSettings.smoothing
                val replay = uiState.replayPoints
                if (replay != null) {
                    var remaining = replay
                    for (s in page.strokes) {
                        if (remaining <= 0) break
                        drawInk(s, sx, sy, uiState.usePressure, remaining, smooth)
                        remaining -= s.points.size
                    }
                } else {
                    page.strokes.forEachIndexed { i, s ->
                        drawInk(s, sx, sy, uiState.usePressure, Int.MAX_VALUE, smooth)
                        if (i in uiState.selection) {
                            // Light halo on selected strokes
                            drawInk(
                                s.copy(colorArgb = 0xFF60A5FA, highlighter = true, baseWidth = 1.5f),
                                sx, sy, false, Int.MAX_VALUE, false
                            )
                        }
                    }
                    uiState.activeStroke?.let { drawInk(it, sx, sy, uiState.usePressure, Int.MAX_VALUE, smooth) }
                }
                // Lasso being drawn
                val lasso = uiState.lasso
                if (lasso.size >= 4) {
                    val path = Path()
                    path.moveTo(lasso[0] * sx, lasso[1] * sy)
                    var k = 2
                    while (k + 1 < lasso.size) {
                        path.lineTo(lasso[k] * sx, lasso[k + 1] * sy)
                        k += 2
                    }
                    drawPath(
                        path,
                        color = Color(0xFF2563EB),
                        style = Stroke(width = 2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f)))
                    )
                }
                // Selection box
                if (selectionBox != null) {
                    val pad = 60f
                    drawRect(
                        color = Color(0xFF2563EB),
                        topLeft = Offset((selectionBox[0] - pad) * sx, (selectionBox[1] - pad) * sy),
                        size = Size((selectionBox[2] - selectionBox[0] + 2 * pad) * sx, (selectionBox[3] - selectionBox[1] + 2 * pad) * sy),
                        style = Stroke(width = 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))
                    )
                }
            }
        }
        if (scale > 1.01f) {
            SmallFloatingActionButton(
                onClick = {
                    scale = 1f
                    offset = Offset.Zero
                },
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
            ) {
                Text("${(scale * 100).toInt()}%", fontSize = 11.sp)
            }
        }
    }
}

/** Ruled / grid / dotted paper, same spacing as the PDF export. */
private fun DrawScope.drawPaperBackground(bg: PaperBackground) {
    if (bg == PaperBackground.PLAIN) return
    val color = Color(0xFFCBD5E1)
    val step = ExportHelper.PATTERN_SPACING * size.width / PaperSpec.SENSOR_WIDTH
    val line = (size.width / 1080f).coerceAtLeast(0.6f)
    when (bg) {
        PaperBackground.LINED -> {
            var y = step * 2
            while (y < size.height) {
                drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = line)
                y += step
            }
        }
        PaperBackground.GRID -> {
            var x = step
            while (x < size.width) {
                drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = line)
                x += step
            }
            var y = step
            while (y < size.height) {
                drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = line)
                y += step
            }
        }
        PaperBackground.DOTS -> {
            val r = (size.width / 1080f * 2.2f).coerceAtLeast(0.8f)
            var y = step
            while (y < size.height) {
                var x = step
                while (x < size.width) {
                    drawCircle(color, radius = r, center = Offset(x, y))
                    x += step
                }
                y += step
            }
        }
        PaperBackground.PLAIN -> Unit
    }
}

/** Draws a stroke scaled from sensor units; [maxPoints] limits how much is drawn (replay). */
private fun DrawScope.drawInk(
    stroke: InkStroke,
    scaleX: Float,
    scaleY: Float,
    usePressure: Boolean,
    maxPoints: Int,
    smooth: Boolean
) {
    val pts = stroke.points
    if (pts.isEmpty() || maxPoints <= 0) return
    val n = minOf(pts.size, maxPoints)
    val base = Color(stroke.colorArgb)
    val color = if (stroke.highlighter) base.copy(alpha = 0.38f) else base
    val widthScale = size.width / 1080f * 2f
    if (n == 1) {
        val p = pts[0]
        drawCircle(
            color = color,
            radius = ExportHelper.strokeWidth(stroke, p.pressure, usePressure) * widthScale * 0.5f,
            center = Offset(p.x * scaleX, p.y * scaleY)
        )
        return
    }
    if (stroke.highlighter) {
        val path = Path()
        path.moveTo(pts[0].x * scaleX, pts[0].y * scaleY)
        for (i in 1 until n) path.lineTo(pts[i].x * scaleX, pts[i].y * scaleY)
        drawPath(
            path,
            color = color,
            style = Stroke(width = ExportHelper.strokeWidth(stroke, 0f, false) * widthScale, cap = StrokeCap.Round)
        )
        return
    }
    if (!smooth || n < 3) {
        for (i in 1 until n) {
            val a = pts[i - 1]
            val b = pts[i]
            drawLine(
                color = color,
                start = Offset(a.x * scaleX, a.y * scaleY),
                end = Offset(b.x * scaleX, b.y * scaleY),
                strokeWidth = ExportHelper.strokeWidth(stroke, (a.pressure + b.pressure) * 0.5f, usePressure) * widthScale,
                cap = StrokeCap.Round
            )
        }
        return
    }
    val path = Path()
    for (i in 1 until n - 1) {
        val prev = pts[i - 1]
        val cur = pts[i]
        val next = pts[i + 1]
        val startX = if (i == 1) prev.x else (prev.x + cur.x) * 0.5f
        val startY = if (i == 1) prev.y else (prev.y + cur.y) * 0.5f
        val endX = if (i == n - 2) next.x else (cur.x + next.x) * 0.5f
        val endY = if (i == n - 2) next.y else (cur.y + next.y) * 0.5f
        path.reset()
        path.moveTo(startX * scaleX, startY * scaleY)
        path.quadraticBezierTo(cur.x * scaleX, cur.y * scaleY, endX * scaleX, endY * scaleY)
        drawPath(
            path,
            color = color,
            style = Stroke(
                width = ExportHelper.strokeWidth(stroke, cur.pressure, usePressure) * widthScale,
                cap = StrokeCap.Round
            )
        )
    }
}
