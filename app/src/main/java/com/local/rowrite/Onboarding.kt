package com.local.rowrite

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// First-run guide in 3 steps: welcome, permissions, turn the pad on
@Composable
internal fun OnboardingScreen(
    permissionsGranted: Boolean,
    onRequestPermissions: () -> Unit,
    onFinish: (connectNow: Boolean) -> Unit
) {
    var step by rememberSaveable { mutableStateOf(0) }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize().systemBarsPadding().padding(24.dp)) {
            Row(modifier = Modifier.fillMaxWidth().height(48.dp), horizontalArrangement = Arrangement.End) {
                if (step < 2) TextButton(onClick = { onFinish(false) }) { Text("Bỏ qua") }
            }
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                val icon = when (step) {
                    0 -> Icons.Default.Edit
                    1 -> Icons.Default.Bluetooth
                    else -> Icons.Default.TouchApp
                }
                val title = when (step) {
                    0 -> "Chào mừng đến QUYTM ROWRITE"
                    1 -> "Cho phép Bluetooth"
                    else -> "Bật bảng RoWrite"
                }
                val body = when (step) {
                    0 -> "App dành cho bảng viết Royole RoWrite. Viết trên giấy, chữ hiện ngay trên điện thoại.\n\nKhông cần tài khoản, không cần internet: mọi ghi chú chỉ lưu trên máy này."
                    1 -> "App cần quyền Bluetooth để tìm và kết nối bảng, và quyền thông báo để giữ kết nối khi tắt màn hình."
                    else -> "Giữ nút nguồn trên bảng đến khi đèn xanh nhấp nháy, đặt bảng gần điện thoại.\n\nNút 1 trên bảng: đồng bộ các trang đã viết.\nNút 2: lưu trang và sang trang mới."
                }
                Box(
                    modifier = Modifier.size(112.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Spacer(Modifier.height(24.dp))
                Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                Text(body, fontSize = 15.sp, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (step == 1) {
                    Spacer(Modifier.height(20.dp))
                    if (permissionsGranted) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF16A34A))
                            Spacer(Modifier.width(6.dp))
                            Text("Đã cấp quyền", fontWeight = FontWeight.Medium)
                        }
                    } else {
                        Button(onClick = onRequestPermissions) { Text("Cấp quyền") }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) {
                repeat(3) { i ->
                    Box(
                        modifier = Modifier
                            .padding(4.dp)
                            .size(if (i == step) 10.dp else 8.dp)
                            .clip(CircleShape)
                            .background(if (i == step) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                if (step > 0) {
                    OutlinedButton(onClick = { step-- }) { Text("Quay lại") }
                } else {
                    Spacer(Modifier.width(1.dp))
                }
                if (step < 2) {
                    Button(onClick = { step++ }) { Text("Tiếp") }
                } else {
                    Button(onClick = { onFinish(true) }) { Text("Tìm bảng ngay") }
                }
            }
            if (step == 2) {
                TextButton(onClick = { onFinish(false) }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text("Để sau, vào thư viện")
                }
            }
        }
    }
}
