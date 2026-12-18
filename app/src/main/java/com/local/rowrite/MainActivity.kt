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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.local.rowrite.ble.BleConnectionState
import com.local.rowrite.export.ExportHelper
import com.local.rowrite.model.InkStroke
import com.local.rowrite.model.PaperAspect

class MainActivity : ComponentActivity() {
    private val viewModel: RoWriteViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                RoWriteScreen(viewModel)
            }
        }
    }
}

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

    var showBleSheet by remember { mutableStateOf(false) }
    var showDebugSheet by remember { mutableStateOf(false) }
    var showExportMenu by remember { mutableStateOf(false) }
    var filterRoWriteOnly by remember { mutableStateOf(false) }
    var syncIndex by remember { mutableStateOf(0) }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            showBleSheet = true
            viewModel.bleManager.startScan(filterRoWriteOnly)
        } else {
            Toast.makeText(context, "Cần quyền Bluetooth để quét RoWrite", Toast.LENGTH_LONG).show()
        }
    }

    fun openScannerWithPermissions() {
        val allGranted = requiredPermissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            showBleSheet = true
            viewModel.bleManager.startScan(filterRoWriteOnly)
        } else {
            permLauncher.launch(requiredPermissions)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("QUYTM ROWRITE", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(
                            text = connectedName?.let { "$it • ${uiState.statusBanner}" }
                                ?: uiState.statusBanner,
                            fontSize = 11.sp,
                            color = if (connState == BleConnectionState.READY) Color(0xFF15803D) else Color(0xFF6B7280)
                        )
                    }
                },
                actions = {
                    uiState.batteryPercent?.let { bat ->
                        Text(
                            text = "${bat}%",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(end = 4.dp)
                        )
                    }
                    IconButton(onClick = {
                        if (connState == BleConnectionState.READY || connState == BleConnectionState.CONNECTING) {
                            viewModel.bleManager.disconnect()
                        } else {
                            openScannerWithPermissions()
                        }
                    }) {
                        Icon(
                            imageVector = if (connState == BleConnectionState.READY) {
                                Icons.Default.BluetoothConnected
                            } else {
                                Icons.Default.Bluetooth
                            },
                            contentDescription = "Kết nối Bluetooth",
                            tint = if (connState == BleConnectionState.READY) Color(0xFF2563EB) else Color(0xFF374151)
                        )
                    }
                    IconButton(onClick = { showDebugSheet = true }) {
                        Icon(Icons.Default.BugReport, contentDescription = "BLE Log")
                    }
                    Box {
                        IconButton(onClick = { showExportMenu = true }) {
                            Icon(Icons.Default.Share, contentDescription = "Xuất file")
                        }
                        DropdownMenu(
                            expanded = showExportMenu,
                            onDismissRequest = { showExportMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Xuất PNG (Ảnh)") },
                                onClick = {
                                    showExportMenu = false
                                    Toast.makeText(context, viewModel.exportPngAndNotify(), Toast.LENGTH_SHORT).show()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Xuất SVG (Vector)") },
                                onClick = {
                                    showExportMenu = false
                                    Toast.makeText(context, viewModel.exportSvgAndNotify(), Toast.LENGTH_SHORT).show()
                                }
                            )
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
            // Page tabs bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                uiState.pages.forEachIndexed { idx, page ->
                    FilterChip(
                        selected = idx == uiState.currentPageIndex,
                        onClick = { viewModel.selectPage(idx) },
                        label = { Text(page.title, fontSize = 12.sp) }
                    )
                }
                AssistChip(
                    onClick = {
                        viewModel.createNewPage()
                        if (connState == BleConnectionState.READY) {
                            viewModel.bleManager.requestNewPageOnDevice()
                        }
                    },
                    label = { Text("+ Trang mới", fontSize = 12.sp) }
                )
            }

            // Drawing Paper Canvas
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(12.dp),
                contentAlignment = Alignment.Center
            ) {
                val ratio = (uiState.dynamicMaxX / uiState.dynamicMaxY).coerceIn(0.5f, 1.8f)
                val matchHeight = (maxWidth / maxHeight) > ratio
                DrawingPaperCanvas(
                    strokes = uiState.currentPage.strokes,
                    activeStroke = uiState.activeStroke,
                    sensorWidth = uiState.dynamicMaxX,
                    sensorHeight = uiState.dynamicMaxY,
                    usePressure = uiState.usePressure,
                    onTouchStart = viewModel::onTouchStart,
                    onTouchMove = viewModel::onTouchMove,
                    onTouchEnd = viewModel::onTouchEnd,
                    modifier = (if (matchHeight) {
                        Modifier.fillMaxHeight().aspectRatio(ratio, matchHeightConstraintsFirst = true)
                    } else {
                        Modifier.fillMaxWidth().aspectRatio(ratio, matchHeightConstraintsFirst = false)
                    })
                        .shadow(4.dp, RoundedCornerShape(8.dp))
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.White)
                )
            }

            // Bottom Toolbar
            Surface(tonalElevation = 3.dp, shadowElevation = 4.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Ink Colors
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val colors = listOf(
                            0xFF111827L,
                            0xFF2563EBL,
                            0xFFDC2626L,
                            0xFF16A34AL
                        )
                        colors.forEach { argb ->
                            val selected = uiState.penColorArgb == argb
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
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
                    }

                    // Tools: Pressure, Aspect, Undo, Clear
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { viewModel.togglePressure() }) {
                            Text(
                                if (uiState.usePressure) "Lực nhấn: Bật" else "Lực nhấn: Tắt",
                                fontSize = 11.sp
                            )
                        }
                        TextButton(onClick = {
                            val next = when (uiState.paperAspect) {
                                PaperAspect.A5_PORTRAIT -> PaperAspect.A5_LANDSCAPE
                                PaperAspect.A5_LANDSCAPE -> PaperAspect.LARGE_PORTRAIT
                                PaperAspect.LARGE_PORTRAIT -> PaperAspect.A5_PORTRAIT
                            }
                            viewModel.setPaperAspect(next)
                        }) {
                            Text(uiState.paperAspect.label, fontSize = 11.sp)
                        }
                        IconButton(onClick = { viewModel.undoLastStroke() }) {
                            Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Hoàn tác")
                        }
                        IconButton(onClick = {
                            viewModel.clearCurrentPage()
                        }) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = "Xóa trang")
                        }
                    }
                }
            }
        }
    }

    // BLE Device Scanner Modal
    if (showBleSheet) {
        ModalBottomSheet(onDismissRequest = {
            viewModel.bleManager.stopScan()
            showBleSheet = false
        }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Chọn bảng RoWrite (RY0201)", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    TextButton(onClick = { viewModel.bleManager.startScan(filterRoWriteOnly) }) {
                        Text(if (connState == BleConnectionState.SCANNING) "Đang quét..." else "Quét lại")
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = filterRoWriteOnly,
                        onCheckedChange = {
                            filterRoWriteOnly = it
                            viewModel.bleManager.startScan(it)
                        }
                    )
                    Text("Chỉ lọc UUID RoWrite (6E400001)", fontSize = 13.sp)
                }
                Spacer(Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 380.dp)
                ) {
                    if (scannedDevices.isEmpty()) {
                        item {
                            Text(
                                "Chưa thấy thiết bị. Hãy bật nguồn bảng RoWrite và giữ nút ghép nối nếu đèn chưa nhấp nháy.",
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
                                }) {
                                    Text("Kết nối")
                                }
                            }
                        )
                        HorizontalDivider()
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // Debug & Hardware Commands Sheet
    if (showDebugSheet) {
        ModalBottomSheet(onDismissRequest = { showDebugSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Text("Chẩn đoán BLE & Lệnh phần cứng", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text("Tọa độ gần nhất: ${uiState.lastPointDebug}", fontSize = 12.sp, color = Color.DarkGray)
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = { viewModel.bleManager.setRealTimeMode() }) {
                        Text("Real-Time", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { viewModel.bleManager.requestBattery() }) {
                        Text("Đọc Pin", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { viewModel.bleManager.requestStorageInfo() }) {
                        Text("Bộ nhớ (${uiState.deviceStoragePages ?: "?"})", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = {
                        viewModel.bleManager.syncOfflinePage(syncIndex)
                        syncIndex += 1
                    }) {
                        Text("Sync trang #$syncIndex", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { syncIndex = 0 }) {
                        Text("Về #0", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { viewModel.bleManager.requestSecurityState() }) {
                        Text("Security", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { viewModel.bleManager.requestVerifyLocalUid() }) {
                        Text("Verify UID", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = {
                        clipboard.setText(AnnotatedString(logs.joinToString("\n")))
                        Toast.makeText(context, "Đã copy ${logs.size} dòng log", Toast.LENGTH_SHORT).show()
                    }) {
                        Text("Copy log", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { viewModel.bleManager.clearLogs() }) {
                        Text("Xóa log", fontSize = 12.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp)
                        .background(Color(0xFF111827), RoundedCornerShape(8.dp))
                        .padding(8.dp)
                ) {
                    items(logs) { line ->
                        Text(
                            text = line,
                            color = Color(0xFFD1FAE5),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun DrawingPaperCanvas(
    strokes: List<InkStroke>,
    activeStroke: InkStroke?,
    sensorWidth: Float,
    sensorHeight: Float,
    usePressure: Boolean,
    onTouchStart: (Float, Float) -> Unit,
    onTouchMove: (Float, Float) -> Unit,
    onTouchEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    Canvas(
        modifier = modifier.pointerInput(sensorWidth, sensorHeight) {
            detectDragGestures(
                onDragStart = { offset ->
                    val sx = (offset.x / size.width.coerceAtLeast(1)) * sensorWidth
                    val sy = (offset.y / size.height.coerceAtLeast(1)) * sensorHeight
                    onTouchStart(sx, sy)
                },
                onDrag = { change, _ ->
                    change.consume()
                    val sx = (change.position.x / size.width.coerceAtLeast(1)) * sensorWidth
                    val sy = (change.position.y / size.height.coerceAtLeast(1)) * sensorHeight
                    onTouchMove(sx, sy)
                },
                onDragEnd = { onTouchEnd() },
                onDragCancel = { onTouchEnd() }
            )
        }
    ) {
        val scaleX = size.width / sensorWidth
        val scaleY = size.height / sensorHeight

        fun drawInkStroke(stroke: InkStroke) {
            val pts = stroke.points
            if (pts.isEmpty()) return
            val color = Color(stroke.colorArgb)
            if (pts.size == 1) {
                val p = pts[0]
                val w = ExportHelper.strokeWidth(stroke.baseWidth, p.pressure, usePressure)
                drawCircle(
                    color = color,
                    radius = w * 0.5f,
                    center = Offset(p.x * scaleX, p.y * scaleY)
                )
                return
            }
            for (i in 1 until pts.size) {
                val a = pts[i - 1]
                val b = pts[i]
                val avgP = (a.pressure + b.pressure) * 0.5f
                val w = ExportHelper.strokeWidth(stroke.baseWidth, avgP, usePressure)
                drawLine(
                    color = color,
                    start = Offset(a.x * scaleX, a.y * scaleY),
                    end = Offset(b.x * scaleX, b.y * scaleY),
                    strokeWidth = w,
                    cap = StrokeCap.Round
                )
            }
        }

        strokes.forEach { drawInkStroke(it) }
        activeStroke?.let { drawInkStroke(it) }
    }
}
