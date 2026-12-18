package com.local.rowrite

import android.Manifest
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
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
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
import com.local.rowrite.model.DrawTool
import com.local.rowrite.model.InkStroke
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PaperSpec

class MainActivity : ComponentActivity() {
    private val viewModel: RoWriteViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF1F6FEB))) {
                RoWriteScreen(viewModel)
            }
        }
    }
}

private val InkColors = listOf(
    0xFF111827L, 0xFF2563EBL, 0xFFDC2626L, 0xFF16A34AL, 0xFF9333EAL, 0xFFF59E0BL
)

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
    val autoSync by viewModel.autoSync.collectAsState()

    var showBleSheet by remember { mutableStateOf(false) }
    var showDeviceSheet by remember { mutableStateOf(false) }
    var showLibrary by remember { mutableStateOf(false) }
    var showLogSheet by remember { mutableStateOf(false) }
    var showExportMenu by remember { mutableStateOf(false) }
    var filterRoWriteOnly by remember { mutableStateOf(true) }
    var renameIndex by remember { mutableStateOf<Int?>(null) }
    var deleteIndex by remember { mutableStateOf<Int?>(null) }
    var confirmWipeDevice by remember { mutableStateOf(false) }
    var syncIndex by remember { mutableStateOf(0) }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
    fun hasPermissions(): Boolean = requiredPermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            if (!viewModel.bleManager.reconnectLast()) {
                showBleSheet = true
                viewModel.bleManager.startScan(filterRoWriteOnly)
            }
        } else {
            Toast.makeText(context, "Cần quyền Bluetooth để kết nối bảng RoWrite", Toast.LENGTH_LONG).show()
        }
    }

    fun openScanner() {
        if (hasPermissions()) {
            showBleSheet = true
            viewModel.bleManager.startScan(filterRoWriteOnly)
        } else {
            permLauncher.launch(requiredPermissions)
        }
    }

    fun onBluetoothButton() {
        when {
            connState == BleConnectionState.READY ||
                connState == BleConnectionState.DISCOVERING_SERVICES -> showDeviceSheet = true
            !hasPermissions() -> permLauncher.launch(requiredPermissions)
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

    // Auto-reconnect to the last pad when the app opens (like the original app)
    LaunchedEffect(Unit) {
        if (hasPermissions() && viewModel.bleManager.isBluetoothEnabled()) {
            viewModel.bleManager.reconnectLast()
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
                            color = if (connState == BleConnectionState.READY) Color(0xFF15803D) else Color(0xFF6B7280)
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
                            tint = if (connState == BleConnectionState.READY) Color(0xFF2563EB) else Color(0xFF374151)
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
                                Toast.makeText(context, viewModel.exportPdf(false), Toast.LENGTH_SHORT).show()
                            })
                            DropdownMenuItem(text = { Text("Xuất PDF tất cả trang") }, onClick = {
                                showExportMenu = false
                                Toast.makeText(context, viewModel.exportPdf(true), Toast.LENGTH_SHORT).show()
                            })
                            DropdownMenuItem(text = { Text("Xuất ảnh PNG") }, onClick = {
                                showExportMenu = false
                                Toast.makeText(context, viewModel.exportPng(), Toast.LENGTH_SHORT).show()
                            })
                            DropdownMenuItem(text = { Text("Xuất SVG (vector)") }, onClick = {
                                showExportMenu = false
                                Toast.makeText(context, viewModel.exportSvg(), Toast.LENGTH_SHORT).show()
                            })
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Color(0xFFF3F4F6))
        ) {
            if (sync.active) {
                LinearProgressIndicator(
                    progress = { if (sync.total > 0) sync.current.toFloat() / sync.total else 0f },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // Page header: prev / title / next / important / new page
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
                        .clickable { renameIndex = uiState.currentPageIndex },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(page.title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${uiState.currentPageIndex + 1}/${uiState.pages.size} • chạm để đổi tên",
                        fontSize = 10.sp,
                        color = Color(0xFF6B7280)
                    )
                }
                IconButton(onClick = { viewModel.nextPage() }, enabled = uiState.currentPageIndex < uiState.pages.lastIndex) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Trang sau")
                }
                IconButton(onClick = { viewModel.setImportant(uiState.currentPageIndex, !page.important) }) {
                    Icon(
                        if (page.important) Icons.Default.Star else Icons.Default.StarBorder,
                        contentDescription = "Trang quan trọng",
                        tint = if (page.important) Color(0xFFF59E0B) else Color(0xFF6B7280)
                    )
                }
                IconButton(onClick = {
                    viewModel.createNewPage()
                    if (connState == BleConnectionState.READY) viewModel.bleManager.requestNewPageOnDevice()
                }) {
                    Icon(Icons.Default.Add, contentDescription = "Trang mới")
                }
            }

            // A5 paper
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                val ratio = PaperSpec.ASPECT
                val matchHeight = (maxWidth / maxHeight) > ratio
                DrawingPaperCanvas(
                    strokes = page.strokes,
                    activeStroke = uiState.activeStroke,
                    usePressure = uiState.usePressure,
                    replayPoints = uiState.replayPoints,
                    onTouchStart = viewModel::onTouchStart,
                    onTouchMove = viewModel::onTouchMove,
                    onTouchEnd = viewModel::onTouchEnd,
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

            // Toolbar
            Surface(tonalElevation = 3.dp, shadowElevation = 4.dp) {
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
                    color = Color(0xFF6B7280)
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
                                color = Color.Gray,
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
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = autoSync, onCheckedChange = { viewModel.setAutoSync(it) })
                    Spacer(Modifier.width(8.dp))
                    Text("Tự đồng bộ trang khi kết nối", fontSize = 13.sp)
                }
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
                TextButton(onClick = {
                    showDeviceSheet = false
                    showLogSheet = true
                }) {
                    Icon(Icons.Default.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Nhật ký BLE (chẩn đoán)")
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // ------------------------------------------------------------------ library
    if (showLibrary) {
        ModalBottomSheet(onDismissRequest = { showLibrary = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Thư viện (${uiState.pages.size} trang)", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    TextButton(onClick = {
                        viewModel.createNewPage()
                        showLibrary = false
                    }) { Text("+ Trang mới") }
                }
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 24.dp)
                ) {
                    itemsIndexed(uiState.pages, key = { _, p -> p.id }) { idx, p ->
                        PageThumbnail(
                            page = p,
                            selected = idx == uiState.currentPageIndex,
                            onOpen = {
                                viewModel.selectPage(idx)
                                showLibrary = false
                            },
                            onRename = { renameIndex = idx },
                            onDelete = { deleteIndex = idx },
                            onToggleStar = { viewModel.setImportant(idx, !p.important) }
                        )
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ BLE log
    if (showLogSheet) {
        ModalBottomSheet(onDismissRequest = { showLogSheet = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Text("Nhật ký BLE", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text("Tọa độ gần nhất: ${uiState.lastPointDebug}", fontSize = 12.sp, color = Color.DarkGray)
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
                        Toast.makeText(context, "Đã copy ${logs.size} dòng log", Toast.LENGTH_SHORT).show()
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

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, fontSize = 13.sp, color = Color(0xFF6B7280), modifier = Modifier.width(110.dp))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun PageThumbnail(
    page: NotePage,
    selected: Boolean,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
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
                val sx = size.width / PaperSpec.SENSOR_WIDTH
                val sy = size.height / PaperSpec.SENSOR_HEIGHT
                page.strokes.forEach { drawInk(it, sx, sy, usePressure = false, maxPoints = Int.MAX_VALUE) }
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
            Icon(Icons.Default.Edit, contentDescription = "Đổi tên", tint = Color(0xFF6B7280),
                modifier = Modifier.size(28.dp).clickable { onRename() }.padding(5.dp))
            Icon(if (page.important) Icons.Default.Star else Icons.Default.StarBorder, contentDescription = "Quan trọng",
                tint = Color(0xFFF59E0B), modifier = Modifier.size(28.dp).clickable { onToggleStar() }.padding(5.dp))
            Icon(Icons.Default.DeleteOutline, contentDescription = "Xóa", tint = Color(0xFFDC2626),
                modifier = Modifier.size(28.dp).clickable { onDelete() }.padding(5.dp))
        }
    }
}

/** Draws a stroke scaled from sensor units; [maxPoints] limits how much is drawn (replay). */
private fun DrawScope.drawInk(stroke: InkStroke, scaleX: Float, scaleY: Float, usePressure: Boolean, maxPoints: Int) {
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
}

@Composable
private fun DrawingPaperCanvas(
    strokes: List<InkStroke>,
    activeStroke: InkStroke?,
    usePressure: Boolean,
    replayPoints: Int?,
    onTouchStart: (Float, Float) -> Unit,
    onTouchMove: (Float, Float) -> Unit,
    onTouchEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    Canvas(
        modifier = modifier
            .pointerInput(Unit) {
                detectTapGestures(onTap = { offset ->
                    val sx = offset.x / size.width.coerceAtLeast(1) * PaperSpec.SENSOR_WIDTH
                    val sy = offset.y / size.height.coerceAtLeast(1) * PaperSpec.SENSOR_HEIGHT
                    onTouchStart(sx, sy)
                    onTouchEnd()
                })
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { offset ->
                        val sx = offset.x / size.width.coerceAtLeast(1) * PaperSpec.SENSOR_WIDTH
                        val sy = offset.y / size.height.coerceAtLeast(1) * PaperSpec.SENSOR_HEIGHT
                        onTouchStart(sx, sy)
                    },
                    onDrag = { change, _ ->
                        change.consume()
                        val sx = change.position.x / size.width.coerceAtLeast(1) * PaperSpec.SENSOR_WIDTH
                        val sy = change.position.y / size.height.coerceAtLeast(1) * PaperSpec.SENSOR_HEIGHT
                        onTouchMove(sx, sy)
                    },
                    onDragEnd = { onTouchEnd() },
                    onDragCancel = { onTouchEnd() }
                )
            }
    ) {
        val scaleX = size.width / PaperSpec.SENSOR_WIDTH
        val scaleY = size.height / PaperSpec.SENSOR_HEIGHT
        if (replayPoints != null) {
            var remaining = replayPoints
            for (s in strokes) {
                if (remaining <= 0) break
                drawInk(s, scaleX, scaleY, usePressure, remaining)
                remaining -= s.points.size
            }
        } else {
            strokes.forEach { drawInk(it, scaleX, scaleY, usePressure, Int.MAX_VALUE) }
            activeStroke?.let { drawInk(it, scaleX, scaleY, usePressure, Int.MAX_VALUE) }
        }
    }
}
