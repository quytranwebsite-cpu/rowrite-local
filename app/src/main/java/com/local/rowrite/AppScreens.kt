package com.local.rowrite

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.local.rowrite.ble.BleConnectionState
import com.local.rowrite.ble.DeviceInfo
import com.local.rowrite.ble.SyncState
import com.local.rowrite.model.DEFAULT_NOTEBOOK
import com.local.rowrite.model.DrawTool
import com.local.rowrite.model.PaperBackground
import kotlinx.coroutines.launch

internal enum class Screen { LIBRARY, EDITOR }

internal val DangerRed = Color(0xFFDC2626)
internal val StarAmber = Color(0xFFF59E0B)

internal fun formatTime(ms: Long): String =
    java.text.SimpleDateFormat("HH:mm dd/MM/yyyy", java.util.Locale.getDefault()).format(java.util.Date(ms))

internal fun toolLabel(key: String): String = when (key) {
    "PEN" -> "Bút"
    "HIGHLIGHTER" -> "Bút dạ quang"
    "ERASER" -> "Tẩy"
    "SELECT" -> "Chọn vùng"
    "UNDO" -> "Hoàn tác"
    "REDO" -> "Làm lại"
    else -> key
}

internal fun toolIcon(key: String): ImageVector = when (key) {
    "PEN" -> Icons.Default.Edit
    "HIGHLIGHTER" -> Icons.Default.BorderColor
    "ERASER" -> Icons.Default.AutoFixNormal
    "SELECT" -> Icons.Default.Gesture
    "UNDO" -> Icons.AutoMirrored.Filled.Undo
    "REDO" -> Icons.AutoMirrored.Filled.Redo
    else -> Icons.Default.Edit
}

private fun List<String>.moved(from: Int, to: Int): List<String> {
    if (from !in indices || to !in indices) return this
    val m = toMutableList()
    m.add(to, m.removeAt(from))
    return m
}

// ====================================================================== root

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(viewModel: RoWriteViewModel) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val uiState by viewModel.uiState.collectAsState()
    val connState by viewModel.connectionState.collectAsState()
    val scannedDevices by viewModel.scannedDevices.collectAsState()
    val logs by viewModel.bleLogs.collectAsState()
    val device by viewModel.deviceInfo.collectAsState()
    val sync by viewModel.syncState.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val penActivity by viewModel.penActivity.collectAsState()
    val padPulse by viewModel.padPulse.collectAsState()

    val snackbar = remember { SnackbarHostState() }
    var screen by rememberSaveable { mutableStateOf(Screen.LIBRARY) }
    var showBleSheet by remember { mutableStateOf(false) }
    var showDeviceSheet by remember { mutableStateOf(false) }
    var showLogSheet by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showLan by remember { mutableStateOf(false) }
    var sharePreselected by remember { mutableStateOf<Set<Int>?>(null) }
    var filterRoWriteOnly by remember { mutableStateOf(true) }
    var renameIndex by remember { mutableStateOf<Int?>(null) }
    var tagIndex by remember { mutableStateOf<Int?>(null) }
    var moveIds by remember { mutableStateOf<Set<Int>?>(null) }
    var showNewNotebook by remember { mutableStateOf(false) }
    var manageNotebook by remember { mutableStateOf<String?>(null) }
    var confirmWipeDevice by remember { mutableStateOf(false) }
    var syncIndex by remember { mutableStateOf(0) }
    var replayGuide by remember { mutableStateOf(false) }
    var permTick by remember { mutableStateOf(0) }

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

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        permTick++
        if (requiredPermissions.all { grants[it] == true } || hasPermissions()) {
            if (!viewModel.bleManager.reconnectLast()) {
                showBleSheet = true
                viewModel.bleManager.startScan(filterRoWriteOnly)
            }
        } else {
            Toast.makeText(context, "Cần quyền Bluetooth để kết nối bảng RoWrite", Toast.LENGTH_LONG).show()
        }
    }
    val onboardingPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permTick++ }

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
                toast("Đang kết nối lại ${viewModel.bleManager.lastDeviceName()}...")
            }
            else -> openScanner()
        }
    }

    fun newPage() {
        viewModel.createNewPage()
        if (connState == BleConnectionState.READY) viewModel.bleManager.requestNewPageOnDevice()
    }

    // Reconnect to the last pad when the app opens (like the original app)
    LaunchedEffect(Unit) {
        if (settings.onboarded && hasPermissions() && viewModel.bleManager.isBluetoothEnabled()) {
            viewModel.bleManager.reconnectLast()
        }
    }

    // Messages from the ViewModel as snackbars (newest replaces the one on screen)
    LaunchedEffect(Unit) {
        viewModel.messages.collect { m ->
            snackbar.currentSnackbarData?.dismiss()
            launch {
                val result = snackbar.showSnackbar(
                    message = m.text,
                    actionLabel = m.actionLabel,
                    withDismissAction = m.actionLabel == null,
                    duration = if (m.actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short
                )
                if (result == SnackbarResult.ActionPerformed) m.action?.invoke()
            }
        }
    }

    // Haptic feedback when button 1 / 2 on the pad is pressed
    LaunchedEffect(padPulse) {
        if (padPulse > 0) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    // Writing on the pad opens the page being written
    LaunchedEffect(penActivity) {
        if (penActivity > 0L && screen == Screen.LIBRARY) screen = Screen.EDITOR
    }

    BackHandler(enabled = screen == Screen.EDITOR) { screen = Screen.LIBRARY }

    if (!settings.onboarded || replayGuide) {
        OnboardingScreen(
            permissionsGranted = permTick >= 0 && hasPermissions(),
            onRequestPermissions = { onboardingPermLauncher.launch(requiredPermissions + optionalPermissions) },
            onFinish = { connectNow ->
                replayGuide = false
                viewModel.finishOnboarding()
                if (connectNow) openScanner()
            }
        )
        return
    }

    val statusStrip: @Composable () -> Unit = {
        DeviceStatusStrip(
            connState = connState,
            device = device,
            sync = sync,
            status = uiState.statusBanner,
            onClick = { onBluetoothButton() },
            onSync = { viewModel.bleManager.syncAllPages() },
            onCancelSync = { viewModel.bleManager.cancelSync() }
        )
    }

    when (screen) {
        Screen.LIBRARY -> LibraryScreen(
            viewModel = viewModel,
            uiState = uiState,
            snackbar = snackbar,
            statusStrip = statusStrip,
            connected = connState == BleConnectionState.READY,
            onBluetooth = { onBluetoothButton() },
            onOpenPage = { id ->
                viewModel.selectPageById(id)
                screen = Screen.EDITOR
            },
            onNewPage = {
                newPage()
                screen = Screen.EDITOR
            },
            onShare = { ids -> sharePreselected = ids },
            onMove = { ids -> moveIds = ids },
            onRename = { idx -> renameIndex = idx },
            onTags = { idx -> tagIndex = idx },
            onNewNotebook = { showNewNotebook = true },
            onManageNotebook = { manageNotebook = it },
            onSettings = { showSettings = true },
            onBackup = { toast(viewModel.exportBackup()) },
            onWifiSync = { showLan = true },
            onRestore = { restoreLauncher.launch(arrayOf("application/zip", "application/octet-stream", "application/*")) },
            onLog = { showLogSheet = true },
            onGuide = { replayGuide = true }
        )
        Screen.EDITOR -> EditorScreen(
            viewModel = viewModel,
            uiState = uiState,
            settings = settings,
            snackbar = snackbar,
            statusStrip = statusStrip,
            onBack = { screen = Screen.LIBRARY },
            onShare = { sharePreselected = setOf(uiState.currentPage.id) },
            onRename = { renameIndex = uiState.currentPageIndex },
            onTags = { tagIndex = uiState.currentPageIndex },
            onMove = { moveIds = setOf(uiState.currentPage.id) },
            onNewPage = { newPage() }
        )
    }

    // ------------------------------------------------------------------ Wi-Fi sync sheet
    if (showLan) {
        LanSyncSheet(viewModel = viewModel, onDismiss = { showLan = false })
    }

    // ------------------------------------------------------------------ share sheet
    sharePreselected?.let { pre ->
        ShareSheet(
            uiState = uiState,
            preselected = pre,
            onDismiss = { sharePreselected = null },
            onExport = { pages, format -> viewModel.exportPages(pages, format) }
        )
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
                        Text("Xóa bộ nhớ bảng", color = DangerRed)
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
        SettingsSheet(
            viewModel = viewModel,
            settings = settings,
            usePressure = uiState.usePressure,
            onDismiss = { showSettings = false },
            onGuide = {
                showSettings = false
                replayGuide = true
            }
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

    tagIndex?.let { idx ->
        var text by remember(idx) { mutableStateOf(uiState.pages.getOrNull(idx)?.tags?.joinToString(", ") ?: "") }
        val known = remember(uiState.pages) { uiState.pages.flatMap { it.tags }.distinct().sorted() }
        AlertDialog(
            onDismissRequest = { tagIndex = null },
            title = { Text("Gắn thẻ cho trang") },
            text = {
                Column {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        singleLine = true,
                        placeholder = { Text("vd: họp, ý tưởng, khách hàng") }
                    )
                    Text(
                        "Các thẻ cách nhau bằng dấu phẩy.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    if (known.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            known.forEach { t ->
                                AssistChip(
                                    onClick = {
                                        val cur = text.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                                        if (t !in cur) text = (cur + t).joinToString(", ")
                                    },
                                    label = { Text("#$t") }
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setTags(idx, text)
                    tagIndex = null
                }) { Text("Lưu") }
            },
            dismissButton = { TextButton(onClick = { tagIndex = null }) { Text("Hủy") } }
        )
    }

    moveIds?.let { ids ->
        AlertDialog(
            onDismissRequest = { moveIds = null },
            title = { Text(if (ids.size == 1) "Chuyển sang sổ" else "Chuyển ${ids.size} trang sang sổ") },
            text = {
                Column {
                    val single = if (ids.size == 1) uiState.pages.firstOrNull { it.id in ids }?.notebook else null
                    uiState.notebooks.forEach { nb ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.movePagesToNotebook(ids, nb)
                                    moveIds = null
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = single == nb, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(nb)
                        }
                    }
                    TextButton(onClick = { showNewNotebook = true }) { Text("+ Tạo sổ mới") }
                }
            },
            confirmButton = { TextButton(onClick = { moveIds = null }) { Text("Đóng") } }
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
                        }) { Text("Xóa sổ (trang chuyển về \"$DEFAULT_NOTEBOOK\")", color = DangerRed) }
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
                Text("Mọi trang lưu trong bộ nhớ bảng RoWrite sẽ bị xóa vĩnh viễn, không hoàn tác được. Các trang đã đồng bộ vào app vẫn giữ nguyên. Nên bấm \"Đồng bộ tất cả trang\" trước.")
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.bleManager.deleteAllPagesOnDevice()
                    confirmWipeDevice = false
                }) { Text("Xóa vĩnh viễn", color = DangerRed) }
            },
            dismissButton = { TextButton(onClick = { confirmWipeDevice = false }) { Text("Hủy") } }
        )
    }
}

// ====================================================================== device status strip

@Composable
internal fun DeviceStatusStrip(
    connState: BleConnectionState,
    device: DeviceInfo,
    sync: SyncState,
    status: String,
    onClick: () -> Unit,
    onSync: () -> Unit,
    onCancelSync: () -> Unit
) {
    val ready = connState == BleConnectionState.READY
    val busy = connState == BleConnectionState.CONNECTING ||
        connState == BleConnectionState.DISCOVERING_SERVICES ||
        connState == BleConnectionState.SCANNING
    val lowBattery = ready && (device.batteryPercent ?: 100) <= 15
    Surface(
        color = if (ready) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().clickable { onClick() }
    ) {
        Column {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    if (ready) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        when {
                            ready -> device.name ?: "Bảng RoWrite"
                            busy -> status
                            else -> "Chưa kết nối bảng"
                        },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val detail = when {
                        sync.active -> "Đang đồng bộ ${sync.current}/${sync.total}..."
                        ready -> buildList {
                            device.batteryPercent?.let { add("Pin $it%" + if (device.charging) " (đang sạc)" else "") }
                            device.pageCount?.let { add(if (it > 0) "$it trang trên bảng" else "Bảng trống") }
                        }.joinToString(" • ").ifEmpty { status }
                        busy -> "Vui lòng chờ..."
                        else -> "Chạm để kết nối"
                    }
                    Text(
                        detail,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (lowBattery) DangerRed else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (ready) {
                    if (sync.active) {
                        TextButton(onClick = onCancelSync) { Text("Dừng") }
                    } else {
                        FilledTonalButton(
                            onClick = onSync,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Đồng bộ", fontSize = 13.sp)
                        }
                    }
                }
            }
            if (sync.active) {
                LinearProgressIndicator(
                    progress = { if (sync.total > 0) sync.current.toFloat() / sync.total else 0f },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
internal fun BusyBar(uiState: RoWriteUiState) {
    val busy = uiState.busyText ?: return
    val p = uiState.busyProgress
    if (p != null) {
        LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
    Text(busy, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp))
}

// ====================================================================== editor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EditorScreen(
    viewModel: RoWriteViewModel,
    uiState: RoWriteUiState,
    settings: AppSettings,
    snackbar: SnackbarHostState,
    statusStrip: @Composable () -> Unit,
    onBack: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onTags: () -> Unit,
    onMove: () -> Unit,
    onNewPage: () -> Unit
) {
    val page = uiState.currentPage
    var showPageMenu by remember { mutableStateOf(false) }
    var showBgMenu by remember { mutableStateOf(false) }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Về thư viện")
                    }
                },
                title = {
                    Column(modifier = Modifier.clickable { onRename() }) {
                        Text(page.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "${page.notebook} • ${formatTime(page.createdAt)}" +
                                if (page.tags.isNotEmpty()) " • #" + page.tags.joinToString(" #") else "",
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.setImportant(uiState.currentPageIndex, !page.important) }) {
                        Icon(
                            if (page.important) Icons.Default.Star else Icons.Default.StarBorder,
                            contentDescription = "Đánh dấu quan trọng",
                            tint = if (page.important) StarAmber else LocalContentColor.current
                        )
                    }
                    IconButton(onClick = onShare) { Icon(Icons.Default.Share, contentDescription = "Chia sẻ / xuất") }
                    Box {
                        IconButton(onClick = { showPageMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Tùy chọn trang")
                        }
                        DropdownMenu(expanded = showPageMenu, onDismissRequest = { showPageMenu = false }) {
                            MenuRow("Trang mới", Icons.Default.Add) { showPageMenu = false; onNewPage() }
                            MenuRow(
                                if (uiState.replayPoints != null) "Dừng phát lại" else "Phát lại quá trình viết",
                                if (uiState.replayPoints != null) Icons.Default.Stop else Icons.Default.PlayArrow
                            ) { showPageMenu = false; viewModel.toggleReplay() }
                            MenuRow("Nhận dạng chữ viết", Icons.Default.TextFields) {
                                showPageMenu = false
                                viewModel.recognizeCurrentPage()
                            }
                            if (page.ocrText != null) {
                                MenuRow("Xem văn bản đã nhận dạng", Icons.Default.Description) {
                                    showPageMenu = false
                                    viewModel.showSavedOcr()
                                }
                            }
                            HorizontalDivider()
                            MenuRow("Nền giấy: ${page.background.label}", Icons.Default.GridOn) {
                                showPageMenu = false
                                showBgMenu = true
                            }
                            MenuRow("Gắn thẻ", Icons.Default.Tag) { showPageMenu = false; onTags() }
                            MenuRow("Chuyển sang sổ khác", Icons.Default.Folder) { showPageMenu = false; onMove() }
                            MenuRow("Đổi tên trang", Icons.Default.Edit) { showPageMenu = false; onRename() }
                            HorizontalDivider()
                            MenuRow("Xóa nét trên trang", Icons.Default.DeleteOutline, DangerRed) {
                                showPageMenu = false
                                viewModel.clearCurrentPage()
                            }
                            MenuRow("Xóa trang này", Icons.Default.Delete, DangerRed) {
                                showPageMenu = false
                                viewModel.deletePage(uiState.currentPageIndex)
                            }
                        }
                        DropdownMenu(expanded = showBgMenu, onDismissRequest = { showBgMenu = false }) {
                            PaperBackground.entries.forEach { bg ->
                                DropdownMenuItem(
                                    text = { Text((if (page.background == bg) "✓  " else "     ") + bg.label) },
                                    onClick = {
                                        showBgMenu = false
                                        viewModel.setPageBackground(uiState.currentPageIndex, bg)
                                    }
                                )
                            }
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
                statusStrip()
                BusyBar(uiState)
                if (landscape) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        PaperArea(viewModel, uiState, Modifier.weight(1f).fillMaxHeight(), settings.fingerDraw)
                        Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxHeight()) {
                            DrawToolbar(viewModel, uiState, settings, vertical = true, onNewPage = onNewPage)
                        }
                    }
                } else {
                    PaperArea(viewModel, uiState, Modifier.weight(1f).fillMaxWidth(), settings.fingerDraw)
                    Surface(tonalElevation = 3.dp, shadowElevation = 4.dp) {
                        DrawToolbar(viewModel, uiState, settings, vertical = false, onNewPage = onNewPage)
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuRow(text: String, icon: ImageVector, color: Color? = null, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text, color = color ?: Color.Unspecified) },
        leadingIcon = { Icon(icon, contentDescription = null, tint = color ?: LocalContentColor.current) },
        onClick = onClick
    )
}

// ====================================================================== toolbar

// One compact toolbar. Tapping the selected pen or highlighter again opens colour and width.
@Composable
internal fun DrawToolbar(
    viewModel: RoWriteViewModel,
    uiState: RoWriteUiState,
    settings: AppSettings,
    vertical: Boolean,
    onNewPage: () -> Unit
) {
    var popoverFor by remember { mutableStateOf<String?>(null) }
    val items: @Composable () -> Unit = {
        settings.toolbar.forEach { key ->
            when (key) {
                "UNDO" -> IconButton(onClick = { viewModel.undo() }, enabled = uiState.canUndo) {
                    Icon(toolIcon(key), contentDescription = toolLabel(key))
                }
                "REDO" -> IconButton(onClick = { viewModel.redo() }, enabled = uiState.canRedo) {
                    Icon(toolIcon(key), contentDescription = toolLabel(key))
                }
                else -> {
                    val tool = DrawTool.valueOf(key)
                    val selected = uiState.tool == tool
                    Box {
                        IconButton(
                            onClick = {
                                if (selected && (tool == DrawTool.PEN || tool == DrawTool.HIGHLIGHTER)) {
                                    popoverFor = key
                                } else {
                                    viewModel.setTool(tool)
                                }
                            },
                            colors = if (selected) IconButtonDefaults.filledTonalIconButtonColors() else IconButtonDefaults.iconButtonColors()
                        ) {
                            Icon(toolIcon(key), contentDescription = toolLabel(key))
                        }
                        DropdownMenu(expanded = popoverFor == key, onDismissRequest = { popoverFor = null }) {
                            PenOptions(viewModel, uiState)
                        }
                    }
                }
            }
        }
        Box {
            IconButton(onClick = { popoverFor = "COLOR" }) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(Color(uiState.penColorArgb))
                        .border(2.dp, MaterialTheme.colorScheme.outline, CircleShape)
                )
            }
            DropdownMenu(expanded = popoverFor == "COLOR", onDismissRequest = { popoverFor = null }) {
                PenOptions(viewModel, uiState)
            }
        }
        IconButton(onClick = { viewModel.previousPage() }, enabled = uiState.currentPageIndex > 0) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Trang trước")
        }
        Text(
            "${uiState.currentPageIndex + 1}/${uiState.pages.size}",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        IconButton(onClick = { viewModel.nextPage() }, enabled = uiState.currentPageIndex < uiState.pages.lastIndex) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Trang sau")
        }
        IconButton(onClick = onNewPage) { Icon(Icons.Default.Add, contentDescription = "Trang mới") }
    }
    if (vertical) {
        Column(
            modifier = Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (uiState.tool == DrawTool.SELECT) SelectionActions(viewModel, uiState, vertical = true)
            items()
        }
    } else {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (uiState.tool == DrawTool.SELECT) SelectionActions(viewModel, uiState, vertical = false)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                items()
            }
        }
    }
}

@Composable
private fun PenOptions(viewModel: RoWriteViewModel, uiState: RoWriteUiState) {
    Column(modifier = Modifier.width(248.dp).padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text("Màu", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        InkColors.chunked(4).forEach { row ->
            Row(modifier = Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { argb ->
                    val selected = uiState.penColorArgb == argb
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Color(argb))
                            .border(
                                width = if (selected) 3.dp else 1.dp,
                                color = if (selected) MaterialTheme.colorScheme.primary else Color(0xFFD1D5DB),
                                shape = CircleShape
                            )
                            .clickable { viewModel.setPenColor(argb) }
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text("Độ dày: ${"%.1f".format(uiState.penWidth)}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(value = uiState.penWidth, onValueChange = { viewModel.setPenWidth(it) }, valueRange = 1.5f..12f)
        Box(modifier = Modifier.fillMaxWidth().height(28.dp), contentAlignment = Alignment.Center) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.8f)
                    .height((uiState.penWidth * 0.9f).dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(uiState.penColorArgb).copy(alpha = if (uiState.tool == DrawTool.HIGHLIGHTER) 0.38f else 1f))
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = uiState.usePressure, onCheckedChange = { viewModel.togglePressure() })
            Text("Nét dày mỏng theo lực nhấn", fontSize = 13.sp)
        }
    }
}

@Composable
private fun SelectionActions(viewModel: RoWriteViewModel, uiState: RoWriteUiState, vertical: Boolean) {
    val content: @Composable () -> Unit = {
        if (uiState.selection.isEmpty()) {
            Text(
                "Khoanh vùng quanh nét để chọn",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(8.dp)
            )
        } else {
            Text(
                "${uiState.selection.size} nét",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            TextButton(onClick = { viewModel.scaleSelection(1.15f) }) { Text("Phóng to") }
            TextButton(onClick = { viewModel.scaleSelection(0.87f) }) { Text("Thu nhỏ") }
            TextButton(onClick = { viewModel.deleteSelection() }) { Text("Xóa", color = DangerRed) }
            TextButton(onClick = { viewModel.clearSelection() }) { Text("Bỏ chọn") }
        }
    }
    if (vertical) {
        Column(modifier = Modifier.width(120.dp), horizontalAlignment = Alignment.CenterHorizontally) { content() }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically
        ) { content() }
    }
}

// ====================================================================== settings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(
    viewModel: RoWriteViewModel,
    settings: AppSettings,
    usePressure: Boolean,
    onDismiss: () -> Unit,
    onGuide: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Text("Cài đặt", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            SectionTitle("Đồng bộ")
            SettingSwitch("Tự đồng bộ trang khi kết nối", settings.autoSync) { v ->
                viewModel.updateSettings { it.copy(autoSync = v) }
            }
            SettingSwitch(
                "Tự xóa bộ nhớ bảng sau khi đồng bộ xong",
                settings.autoWipeAfterSync,
                "Chỉ xóa khi mọi trang đã về app an toàn. Nên sao lưu định kỳ."
            ) { v -> viewModel.updateSettings { it.copy(autoWipeAfterSync = v) } }

            SectionTitle("Viết")
            SettingSwitch(
                "Vẽ bằng ngón tay trên màn hình",
                settings.fingerDraw,
                "Tắt để dùng 1 ngón kéo trang và chạm đôi để phóng to (vẫn viết bằng bảng)."
            ) { v -> viewModel.updateSettings { it.copy(fingerDraw = v) } }
            SettingSwitch("Làm mượt nét chữ", settings.smoothing) { v ->
                viewModel.updateSettings { it.copy(smoothing = v) }
            }
            SettingSwitch("Nét dày mỏng theo lực nhấn", usePressure) { _ -> viewModel.togglePressure() }
            Text("Độ nhạy lực nhấn", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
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
            Text("Nền giấy mặc định cho trang mới", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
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

            SectionTitle("Thanh công cụ")
            Text(
                "Bật/tắt và đổi thứ tự các nút trên thanh công cụ.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val ordered = settings.toolbar + DEFAULT_TOOLBAR.filter { it !in settings.toolbar }
            ordered.forEach { key ->
                val visible = key in settings.toolbar
                val pos = settings.toolbar.indexOf(key)
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = visible,
                        onCheckedChange = { on ->
                            viewModel.updateSettings { s ->
                                s.copy(toolbar = if (on) s.toolbar + key else s.toolbar - key)
                            }
                        }
                    )
                    Icon(toolIcon(key), contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(toolLabel(key), fontSize = 14.sp, modifier = Modifier.weight(1f))
                    if (visible) {
                        IconButton(
                            onClick = { viewModel.updateSettings { s -> s.copy(toolbar = s.toolbar.moved(pos, pos - 1)) } },
                            enabled = pos > 0
                        ) { Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Lên") }
                        IconButton(
                            onClick = { viewModel.updateSettings { s -> s.copy(toolbar = s.toolbar.moved(pos, pos + 1)) } },
                            enabled = pos < settings.toolbar.lastIndex
                        ) { Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Xuống") }
                    }
                }
            }

            SectionTitle("Giao diện")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(ThemeMode.SYSTEM to "Theo máy", ThemeMode.LIGHT to "Sáng", ThemeMode.DARK to "Tối").forEach { (mode, label) ->
                    FilterChip(
                        selected = settings.themeMode == mode,
                        onClick = { viewModel.updateSettings { it.copy(themeMode = mode) } },
                        label = { Text(label) }
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SettingSwitch("Màu theo hình nền (Material You)", settings.dynamicColor) { v ->
                    viewModel.updateSettings { it.copy(dynamicColor = v) }
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onGuide) {
                Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Xem lại hướng dẫn sử dụng")
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "App chạy hoàn toàn offline, dữ liệu chỉ lưu trên máy này. Chỉ tính năng nhận dạng chữ cần mạng một lần để tải gói tiếng Việt của Google.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 14.dp, bottom = 2.dp)
    )
}

@Composable
private fun SettingSwitch(title: String, checked: Boolean, hint: String? = null, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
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
