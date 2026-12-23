package com.local.rowrite

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.local.rowrite.model.NotePage

enum class ExportFormat(val label: String) {
    PDF("PDF"), PNG("Ảnh PNG"), SVG("SVG"), TEXT("Văn bản .txt"), VIDEO("Video MP4")
}

private enum class ShareScope { SELECTED, CURRENT, NOTEBOOK, ALL }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShareSheet(
    uiState: RoWriteUiState,
    preselected: Set<Int>,
    onDismiss: () -> Unit,
    onExport: (List<NotePage>, ExportFormat) -> Unit
) {
    val current = uiState.currentPage
    val multi = preselected.size > 1 || (preselected.size == 1 && preselected.first() != current.id)
    var scope by remember { mutableStateOf(if (multi) ShareScope.SELECTED else ShareScope.CURRENT) }
    var format by remember { mutableStateOf(ExportFormat.PDF) }
    val notebook = current.notebook

    fun pagesFor(s: ShareScope): List<NotePage> = when (s) {
        ShareScope.SELECTED -> uiState.pages.filter { it.id in preselected }
        ShareScope.CURRENT -> listOf(current)
        ShareScope.NOTEBOOK -> uiState.pages.filter { it.notebook == notebook && it.strokes.isNotEmpty() }
        ShareScope.ALL -> uiState.pages.filter { it.strokes.isNotEmpty() }
    }

    val chosen = pagesFor(scope)
    val effectiveFormat = if (format == ExportFormat.VIDEO && chosen.size != 1) ExportFormat.PDF else format

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
            Text("Chia sẻ / xuất", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Spacer(Modifier.height(10.dp))
            Text("Phạm vi", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val scopes = if (multi) ShareScope.entries else ShareScope.entries.filter { it != ShareScope.SELECTED }
            scopes.forEach { s ->
                val label = when (s) {
                    ShareScope.SELECTED -> "Các trang đã chọn (${pagesFor(s).size})"
                    ShareScope.CURRENT -> "Trang này: ${current.title}"
                    ShareScope.NOTEBOOK -> "Cả sổ \"$notebook\" (${pagesFor(s).size} trang)"
                    ShareScope.ALL -> "Tất cả (${pagesFor(s).size} trang)"
                }
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { scope = s },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = scope == s, onClick = { scope = s })
                    Text(label, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("Định dạng", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ExportFormat.entries.forEach { f ->
                    FilterChip(
                        selected = effectiveFormat == f,
                        onClick = { format = f },
                        enabled = f != ExportFormat.VIDEO || chosen.size == 1,
                        label = { Text(f.label) }
                    )
                }
            }
            val hint = when (effectiveFormat) {
                ExportFormat.PDF -> "Một file PDF, các trang xếp theo thời gian viết."
                ExportFormat.PNG -> "Mỗi trang một ảnh PNG, lưu vào Pictures/QUYTM_ROWRITE."
                ExportFormat.SVG -> "Ảnh vector, phóng to không vỡ nét."
                ExportFormat.TEXT -> "Chữ đã nhận dạng của các trang. Trang chưa nhận dạng sẽ được ghi chú."
                ExportFormat.VIDEO -> "Video quá trình viết của trang này."
            }
            Text(
                hint,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 6.dp)
            )
            Button(
                onClick = {
                    onExport(chosen, effectiveFormat)
                    onDismiss()
                },
                enabled = chosen.isNotEmpty(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (chosen.size == 1) "Xuất và chia sẻ" else "Xuất ${chosen.size} trang và chia sẻ")
            }
        }
    }
}
