package com.local.rowrite

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.local.rowrite.sync.LAN_TCP_PORT
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun lanTimeText(ms: Long): String {
    if (ms <= 0L) return "chưa đồng bộ"
    val now = System.currentTimeMillis()
    val sameDay = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).let { it.format(Date(ms)) == it.format(Date(now)) }
    val f = if (sameDay) "HH:mm" else "HH:mm dd/MM"
    return "lúc " + SimpleDateFormat(f, Locale.getDefault()).format(Date(ms))
}

/** Pairing and syncing with the QUYTM ROWRITE Windows app over the local Wi-Fi. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LanSyncSheet(viewModel: RoWriteViewModel, onDismiss: () -> Unit) {
    val lan by viewModel.lanState.collectAsState()
    var code by remember { mutableStateOf("") }
    var chosenHost by remember { mutableStateOf<String?>(null) }
    var chosenPort by remember { mutableStateOf(LAN_TCP_PORT) }
    var manual by remember { mutableStateOf(false) }
    var manualIp by remember { mutableStateOf("") }

    LaunchedEffect(lan.paired == null) {
        if (lan.paired == null) viewModel.lanDiscover()
    }
    LaunchedEffect(lan.found) {
        if (chosenHost == null && lan.found.size == 1) {
            chosenHost = lan.found[0].host
            chosenPort = lan.found[0].port
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text("Đồng bộ Wi-Fi với máy tính", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Ghi chú được chép thẳng giữa điện thoại và app QUYTM ROWRITE trên Windows trong cùng mạng Wi-Fi. " +
                    "Dữ liệu được mã hóa và không đi qua Internet.",
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(14.dp))

            val pc = lan.paired
            if (pc != null) {
                // ------------------------------------------------ paired
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Computer, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(pc.pcName, fontWeight = FontWeight.SemiBold)
                                Text("${pc.host}:${pc.port}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text("Lần đồng bộ gần nhất: ${lanTimeText(lan.lastSync)}", fontSize = 13.sp)
                        lan.lastResult?.let { Text(it, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
                lan.error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { viewModel.lanSyncNow(manual = true) },
                    enabled = !lan.busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    if (lan.busy) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                        Spacer(Modifier.width(10.dp))
                        Text("Đang đồng bộ...")
                    } else {
                        Icon(Icons.Default.Sync, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Đồng bộ ngay")
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    "App tự đồng bộ khi bạn mở app và sau mỗi lần lấy trang từ bảng (nếu máy tính đang mở app).",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { viewModel.lanUnpair() }, enabled = !lan.busy) {
                    Text("Bỏ ghép máy tính này")
                }
            } else {
                // ------------------------------------------------ pairing
                Text("1. Trên máy tính, mở QUYTM ROWRITE → menu Tệp → \"Đồng bộ Wi-Fi với điện thoại...\" để hiện mã 6 số.", fontSize = 13.sp)
                Text("2. Chọn máy tính bên dưới, nhập mã rồi bấm Ghép.", fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Máy tính trong mạng", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    if (lan.searching) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        TextButton(onClick = { viewModel.lanDiscover() }) { Text("Tìm lại") }
                    }
                }
                lan.found.forEach { f ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { chosenHost = f.host; chosenPort = f.port; manual = false }
                    ) {
                        RadioButton(selected = !manual && chosenHost == f.host, onClick = { chosenHost = f.host; chosenPort = f.port; manual = false })
                        Icon(Icons.Default.Computer, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(f.name)
                            Text(f.host, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (lan.searched && !lan.searching && lan.found.isEmpty()) {
                    Text(
                        "Không thấy máy tính nào. Kiểm tra: điện thoại và máy tính cùng một mạng Wi-Fi, " +
                            "app trên máy tính đang mở, tường lửa Windows đã cho phép \"Mạng riêng\". " +
                            "Mạng khách hoặc Wi-Fi công cộng thường chặn việc tìm thấy nhau, khi đó hãy nhập IP.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { manual = true }
                ) {
                    RadioButton(selected = manual, onClick = { manual = true })
                    Text("Nhập địa chỉ IP của máy tính")
                }
                if (manual) {
                    OutlinedTextField(
                        value = manualIp,
                        onValueChange = { manualIp = it.filter { c -> c.isDigit() || c == '.' }.take(15) },
                        label = { Text("Địa chỉ IP (hiện trong cửa sổ ghép trên máy tính)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.filter { c -> c.isDigit() }.take(6) },
                    label = { Text("Mã ghép 6 số") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth()
                )
                lan.error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                }
                Spacer(Modifier.height(12.dp))
                val host = if (manual) manualIp.trim() else chosenHost.orEmpty()
                val port = if (manual) LAN_TCP_PORT else chosenPort
                Button(
                    onClick = { viewModel.lanPair(host, port, code) },
                    enabled = !lan.busy && code.length == 6 && host.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    if (lan.busy) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                        Spacer(Modifier.width(10.dp))
                        Text("Đang ghép...")
                    } else {
                        Text("Ghép")
                    }
                }
            }
        }
    }
}
