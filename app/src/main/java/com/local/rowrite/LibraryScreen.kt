package com.local.rowrite

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PaperSpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private enum class SortOrder { NEWEST, OLDEST, TITLE }

private enum class DateRange(val label: String, val days: Int) {
    ALL("Mọi lúc", 0), TODAY("Hôm nay", 1), WEEK("7 ngày", 7), MONTH("30 ngày", 30)
}

private const val DAY_MS = 86_400_000L

private fun startOfDay(ms: Long): Long {
    val c = Calendar.getInstance()
    c.timeInMillis = ms
    c.set(Calendar.HOUR_OF_DAY, 0)
    c.set(Calendar.MINUTE, 0)
    c.set(Calendar.SECOND, 0)
    c.set(Calendar.MILLISECOND, 0)
    return c.timeInMillis
}

private fun dayBucket(ms: Long): String {
    val today = startOfDay(System.currentTimeMillis())
    return when {
        ms >= today -> "Hôm nay"
        ms >= today - DAY_MS -> "Hôm qua"
        ms >= today - 6 * DAY_MS -> "7 ngày qua"
        else -> "Tháng " + SimpleDateFormat("M/yyyy", Locale.getDefault()).format(Date(ms))
    }
}

private fun shortTime(ms: Long): String {
    val pattern = if (ms >= startOfDay(System.currentTimeMillis())) "HH:mm" else "HH:mm dd/MM"
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ms))
}

private fun Set<Int>.toggled(id: Int): Set<Int> = if (id in this) this - id else this + id

@Composable
internal fun PageCanvas(page: NotePage, modifier: Modifier) {
    Canvas(modifier = modifier) {
        drawPaperBackground(page.background)
        val sx = size.width / PaperSpec.SENSOR_WIDTH
        val sy = size.height / PaperSpec.SENSOR_HEIGHT
        page.strokes.forEach { drawInk(it, sx, sy, usePressure = false, maxPoints = Int.MAX_VALUE, smooth = false) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryScreen(
    viewModel: RoWriteViewModel,
    uiState: RoWriteUiState,
    snackbar: SnackbarHostState,
    statusStrip: @Composable () -> Unit,
    connected: Boolean,
    onBluetooth: () -> Unit,
    onOpenPage: (Int) -> Unit,
    onNewPage: () -> Unit,
    onShare: (Set<Int>) -> Unit,
    onMove: (Set<Int>) -> Unit,
    onRename: (Int) -> Unit,
    onTags: (Int) -> Unit,
    onNewNotebook: () -> Unit,
    onManageNotebook: (String) -> Unit,
    onSettings: () -> Unit,
    onBackup: () -> Unit,
    onWifiSync: () -> Unit,
    onRestore: () -> Unit,
    onLog: () -> Unit,
    onGuide: () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filterNotebook by rememberSaveable { mutableStateOf<String?>(null) }
    var onlyStarred by rememberSaveable { mutableStateOf(false) }
    var sort by rememberSaveable { mutableStateOf(SortOrder.NEWEST) }
    var range by rememberSaveable { mutableStateOf(DateRange.ALL) }
    var tagFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var timeline by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<Int>()) }
    var showMenu by remember { mutableStateOf(false) }
    val selecting = selected.isNotEmpty()
    val lan by viewModel.lanState.collectAsState()

    BackHandler(enabled = selecting) { selected = emptySet() }

    // Drop ids of pages that no longer exist
    LaunchedEffect(uiState.pages) {
        val ids = uiState.pages.map { it.id }.toSet()
        if (selected.any { it !in ids }) selected = selected.filter { it in ids }.toSet()
    }

    val allTags = remember(uiState.pages) { uiState.pages.flatMap { it.tags }.distinct().sorted() }
    val visible = remember(uiState.pages, query, filterNotebook, onlyStarred, sort, range, tagFilter) {
        val q = query.trim()
        val since = if (range.days == 0) 0L else startOfDay(System.currentTimeMillis()) - (range.days - 1) * DAY_MS
        uiState.pages.filter { p ->
            (filterNotebook == null || p.notebook == filterNotebook) &&
                (!onlyStarred || p.important) &&
                (tagFilter?.let { it in p.tags } ?: true) &&
                p.createdAt >= since &&
                (q.isEmpty() || p.title.contains(q, ignoreCase = true) ||
                    p.ocrText?.contains(q, ignoreCase = true) == true ||
                    p.tags.any { it.contains(q, ignoreCase = true) })
        }.let { list ->
            when (sort) {
                SortOrder.NEWEST -> list.sortedByDescending { it.createdAt }
                SortOrder.OLDEST -> list.sortedBy { it.createdAt }
                SortOrder.TITLE -> list.sortedBy { it.title.lowercase() }
            }
        }
    }
    val grouped = sort != SortOrder.TITLE
    val emptyLibrary = uiState.pages.all { it.strokes.isEmpty() }
    fun indexOf(id: Int) = uiState.pages.indexOfFirst { it.id == id }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (selecting) {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { selected = emptySet() }) {
                            Icon(Icons.Default.Close, contentDescription = "Bỏ chọn")
                        }
                    },
                    title = { Text("Đã chọn ${selected.size}") },
                    actions = {
                        IconButton(onClick = { selected = visible.map { it.id }.toSet() }) {
                            Icon(Icons.Default.SelectAll, contentDescription = "Chọn tất cả")
                        }
                        IconButton(onClick = { onShare(selected) }) {
                            Icon(Icons.Default.Share, contentDescription = "Chia sẻ các trang đã chọn")
                        }
                        IconButton(onClick = { onMove(selected) }) {
                            Icon(Icons.Default.Folder, contentDescription = "Chuyển sổ")
                        }
                        IconButton(onClick = {
                            val allStarred = uiState.pages.filter { it.id in selected }.all { it.important }
                            viewModel.setImportantMany(selected, !allStarred)
                        }) {
                            Icon(Icons.Default.Star, contentDescription = "Đánh dấu quan trọng")
                        }
                        IconButton(onClick = {
                            viewModel.deletePages(selected)
                            selected = emptySet()
                        }) {
                            Icon(Icons.Default.Delete, contentDescription = "Xóa các trang đã chọn", tint = DangerRed)
                        }
                    }
                )
            } else {
                TopAppBar(
                    title = {
                        Column {
                            Text("QUYTM ROWRITE", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                            val lanPc = lan.paired
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = if (lanPc != null) Modifier.clickable { onWifiSync() } else Modifier
                            ) {
                                Icon(
                                    if (lanPc != null) Icons.Default.Wifi else Icons.Default.Lock,
                                    contentDescription = null,
                                    modifier = Modifier.size(12.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    when {
                                        lanPc == null -> "Dữ liệu chỉ lưu trên máy này"
                                        lan.busy -> "Wi-Fi: đang đồng bộ với ${lanPc.pcName}..."
                                        else -> "Wi-Fi: đồng bộ ${lanTimeText(lan.lastSync)}"
                                    },
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    actions = {
                        IconButton(onClick = onBluetooth) {
                            Icon(
                                if (connected) Icons.Default.BluetoothConnected else Icons.Default.Bluetooth,
                                contentDescription = "Kết nối bảng",
                                tint = if (connected) MaterialTheme.colorScheme.primary else LocalContentColor.current
                            )
                        }
                        IconButton(onClick = { timeline = !timeline }) {
                            Icon(
                                if (timeline) Icons.Default.ViewModule else Icons.Default.ViewAgenda,
                                contentDescription = if (timeline) "Xem dạng lưới" else "Xem dạng cuộn"
                            )
                        }
                        Box {
                            IconButton(onClick = { showMenu = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = "Thêm")
                            }
                            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Đồng bộ Wi-Fi với máy tính") },
                                    leadingIcon = { Icon(Icons.Default.Wifi, contentDescription = null) },
                                    onClick = { showMenu = false; onWifiSync() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Sao lưu tất cả (.zip)") },
                                    leadingIcon = { Icon(Icons.Default.Backup, contentDescription = null) },
                                    onClick = { showMenu = false; onBackup() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Khôi phục từ bản sao lưu") },
                                    leadingIcon = { Icon(Icons.Default.Restore, contentDescription = null) },
                                    onClick = { showMenu = false; onRestore() }
                                )
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text("Cài đặt") },
                                    leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) },
                                    onClick = { showMenu = false; onSettings() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Hướng dẫn sử dụng") },
                                    leadingIcon = { Icon(Icons.Default.Info, contentDescription = null) },
                                    onClick = { showMenu = false; onGuide() }
                                )
                                DropdownMenuItem(
                                    text = { Text("Nhật ký BLE (chẩn đoán)") },
                                    leadingIcon = { Icon(Icons.Default.BugReport, contentDescription = null) },
                                    onClick = { showMenu = false; onLog() }
                                )
                            }
                        }
                    }
                )
            }
        },
        floatingActionButton = {
            if (!selecting) {
                ExtendedFloatingActionButton(
                    onClick = onNewPage,
                    icon = { Icon(Icons.Default.Edit, contentDescription = null) },
                    text = { Text("Viết mới") }
                )
            }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            statusStrip()
            BusyBar(uiState)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = filterNotebook == null,
                    onClick = { filterNotebook = null },
                    label = { Text("Tất cả (${uiState.pages.size})") }
                )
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
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, contentDescription = "Xóa tìm kiếm") }
                    }
                },
                placeholder = { Text("Tìm tên trang, chữ đã nhận dạng, thẻ") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(selected = sort == SortOrder.NEWEST, onClick = { sort = SortOrder.NEWEST }, label = { Text("Mới nhất") })
                FilterChip(selected = sort == SortOrder.OLDEST, onClick = { sort = SortOrder.OLDEST }, label = { Text("Cũ nhất") })
                FilterChip(selected = sort == SortOrder.TITLE, onClick = { sort = SortOrder.TITLE }, label = { Text("Tên A-Z") })
                FilterChip(selected = onlyStarred, onClick = { onlyStarred = !onlyStarred }, label = { Text("★ Quan trọng") })
                DateRange.entries.filter { it != DateRange.ALL }.forEach { r ->
                    FilterChip(
                        selected = range == r,
                        onClick = { range = if (range == r) DateRange.ALL else r },
                        label = { Text(r.label) }
                    )
                }
                allTags.forEach { t ->
                    FilterChip(
                        selected = tagFilter == t,
                        onClick = { tagFilter = if (tagFilter == t) null else t },
                        label = { Text("#$t") }
                    )
                }
            }
            if (filterNotebook != null && !selecting) {
                Text(
                    "Trang mới sẽ vào sổ \"$filterNotebook\". Chạm lại vào sổ để đổi tên hoặc xóa.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
            when {
                emptyLibrary -> EmptyLibrary(connected, onBluetooth, onNewPage)
                visible.isEmpty() -> Text(
                    "Không có trang nào khớp bộ lọc.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp)
                )
                timeline -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 96.dp)
                ) {
                    items(visible, key = { it.id }) { p ->
                        TimelinePage(
                            page = p,
                            selected = p.id in selected,
                            selecting = selecting,
                            onClick = { if (selecting) selected = selected.toggled(p.id) else onOpenPage(p.id) },
                            onLongClick = { selected = selected.toggled(p.id) }
                        )
                    }
                }
                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 120.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val groups: List<Pair<String?, List<NotePage>>> =
                        if (grouped) visible.groupBy { dayBucket(it.createdAt) }.map { it.key to it.value }
                        else listOf(null to visible)
                    groups.forEach { (label, pages) ->
                        if (label != null) {
                            item(key = "header_$label", span = { GridItemSpan(maxLineSpan) }) {
                                Text(
                                    label,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 6.dp)
                                )
                            }
                        }
                        items(pages, key = { it.id }) { p ->
                            PageCard(
                                page = p,
                                selected = p.id in selected,
                                selecting = selecting,
                                current = p.id == uiState.currentPage.id,
                                onClick = { if (selecting) selected = selected.toggled(p.id) else onOpenPage(p.id) },
                                onLongClick = { selected = selected.toggled(p.id) },
                                onRename = { onRename(indexOf(p.id)) },
                                onTags = { onTags(indexOf(p.id)) },
                                onMove = { onMove(setOf(p.id)) },
                                onStar = { viewModel.setImportant(indexOf(p.id), !p.important) },
                                onShare = { onShare(setOf(p.id)) },
                                onDelete = { viewModel.deletePages(setOf(p.id)) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PageCard(
    page: NotePage,
    selected: Boolean,
    selecting: Boolean,
    current: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRename: () -> Unit,
    onTags: () -> Unit,
    onMove: () -> Unit,
    onStar: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val primary = MaterialTheme.colorScheme.primary
    Column {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(PaperSpec.ASPECT)
                .clip(RoundedCornerShape(6.dp))
                .background(Color.White)
                .border(
                    width = if (selected || current) 2.dp else 1.dp,
                    color = when {
                        selected -> primary
                        current -> primary.copy(alpha = 0.45f)
                        else -> Color(0xFFD1D5DB)
                    },
                    shape = RoundedCornerShape(6.dp)
                )
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
        ) {
            PageCanvas(page, Modifier.fillMaxSize())
            if (page.important) {
                Icon(
                    Icons.Default.Star,
                    contentDescription = "Quan trọng",
                    tint = StarAmber,
                    modifier = Modifier.align(Alignment.TopStart).padding(4.dp).size(18.dp)
                )
            }
            if (selecting) {
                Icon(
                    if (selected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    contentDescription = if (selected) "Đã chọn" else "Chưa chọn",
                    tint = if (selected) primary else Color(0xFF9CA3AF),
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(24.dp)
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f).padding(top = 4.dp)) {
                Text(page.title, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    shortTime(page.createdAt) + if (page.tags.isNotEmpty()) " • #" + page.tags.joinToString(" #") else "",
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!selecting) {
                Box {
                    IconButton(onClick = { menu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "Tùy chọn ${page.title}")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Đổi tên") },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = { menu = false; onRename() }
                        )
                        DropdownMenuItem(
                            text = { Text("Gắn thẻ") },
                            leadingIcon = { Icon(Icons.Default.Tag, contentDescription = null) },
                            onClick = { menu = false; onTags() }
                        )
                        DropdownMenuItem(
                            text = { Text("Chuyển sổ") },
                            leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null) },
                            onClick = { menu = false; onMove() }
                        )
                        DropdownMenuItem(
                            text = { Text(if (page.important) "Bỏ đánh dấu quan trọng" else "Đánh dấu quan trọng") },
                            leadingIcon = { Icon(if (page.important) Icons.Default.StarBorder else Icons.Default.Star, contentDescription = null) },
                            onClick = { menu = false; onStar() }
                        )
                        DropdownMenuItem(
                            text = { Text("Chia sẻ / xuất") },
                            leadingIcon = { Icon(Icons.Default.Share, contentDescription = null) },
                            onClick = { menu = false; onShare() }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Xóa", color = DangerRed) },
                            leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = DangerRed) },
                            onClick = { menu = false; onDelete() }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TimelinePage(
    page: NotePage,
    selected: Boolean,
    selecting: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (page.important) {
                Icon(Icons.Default.Star, contentDescription = "Quan trọng", tint = StarAmber, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(
                page.title,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(formatTime(page.createdAt), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .aspectRatio(PaperSpec.ASPECT)
                .shadow(2.dp, RoundedCornerShape(6.dp))
                .clip(RoundedCornerShape(6.dp))
                .background(Color.White)
                .border(if (selected) 3.dp else 0.dp, if (selected) primary else Color.Transparent, RoundedCornerShape(6.dp))
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
        ) {
            PageCanvas(page, Modifier.fillMaxSize())
            if (selecting) {
                Icon(
                    if (selected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    contentDescription = if (selected) "Đã chọn" else "Chưa chọn",
                    tint = if (selected) primary else Color(0xFF9CA3AF),
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(28.dp)
                )
            }
        }
    }
}

@Composable
private fun EmptyLibrary(connected: Boolean, onConnect: () -> Unit, onNewPage: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(12.dp))
        Text("Chưa có ghi chú nào", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Spacer(Modifier.height(6.dp))
        Text(
            if (connected) {
                "Hãy viết trên bảng RoWrite, chữ sẽ hiện ngay trong app. Bấm nút 1 trên bảng để lấy các trang đã viết trước đó."
            } else {
                "Kết nối bảng RoWrite để viết và đồng bộ các trang đang lưu trong bảng."
            },
            textAlign = TextAlign.Center,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(16.dp))
        if (!connected) {
            Button(onClick = onConnect) {
                Icon(Icons.Default.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Kết nối bảng")
            }
        }
        TextButton(onClick = onNewPage) { Text("Viết bằng ngón tay trên màn hình") }
    }
}
