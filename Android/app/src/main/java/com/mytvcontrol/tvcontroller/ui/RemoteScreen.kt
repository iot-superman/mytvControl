package com.mytvcontrol.tvcontroller.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mytvcontrol.tvcontroller.AppViewModel
import com.mytvcontrol.tvcontroller.Link

/** (顯示文字, 按鍵名稱, 無障礙說明) */
private val KEY_ROWS = listOf(
    listOf(Triple("↩ 返回", "back", "返回"), Triple("⌂ 首頁", "home", "首頁"), Triple("☰ 選單", "menu", "選單")),
    listOf(Triple("音量 −", "voldown", "音量減"), Triple("靜音", "mute", "靜音"), Triple("音量 +", "volup", "音量加")),
    listOf(Triple("⏪", "rewind", "倒轉"), Triple("⏯", "play", "播放暫停"), Triple("⏩", "forward", "快轉")),
    listOf(Triple("頻道 −", "chdown", "上一頻道"), Triple("⌫ 刪除", "del", "刪除"), Triple("頻道 +", "chup", "下一頻道")),
)

@Composable
fun RemoteScreen(model: AppViewModel) {
    val ready = model.link == Link.Connected && model.running == null
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ScreenPanel(model)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Key(model, "🔴 電源", "power", "電源", ready, Modifier.weight(1f))
            Key(model, "☀ 喚醒", "wake", "喚醒", ready, Modifier.weight(1f))
        }
        DPad(model, ready)
        for (row in KEY_ROWS) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, key, description) in row) Key(model, label, key, description, ready, Modifier.weight(1f))
            }
        }
        var text by rememberSaveable { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(text, { text = it.take(200) }, label = { Text("輸入文字到電視") },
                singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = { model.sendText(text) { text = "" } }, enabled = ready && text.isNotEmpty()) { Text("送出") }
        }
        AppsButton(model, ready)
    }
}

@Composable
private fun ScreenPanel(model: AppViewModel) {
    val shape = RoundedCornerShape(12.dp)
    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(shape).background(Color.Black),
        contentAlignment = Alignment.Center) {
        val image = model.screen
        if (image != null) {
            Image(image, contentDescription = "電視畫面", contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize())
        }
        val hint = model.screenMessage.ifEmpty { if (image == null) "按「抓畫面」查看電視畫面（需開啟網路偵錯）" else "" }
        if (hint.isNotEmpty()) {
            Text(hint, color = Color.LightGray, textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.background(Color.Black.copy(alpha = .7f)).padding(12.dp))
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledTonalButton(onClick = { model.grab() }, enabled = model.link == Link.Connected && !model.grabbing) {
            Text(if (model.grabbing) "抓取中…" else "📷 抓畫面")
        }
        Text("自動更新", Modifier.weight(1f), textAlign = TextAlign.End)
        Switch(checked = model.live, onCheckedChange = model::setLiveEnabled,
            enabled = model.link == Link.Connected)
    }
}

@Composable
private fun Key(
    model: AppViewModel, label: String, key: String, description: String,
    enabled: Boolean, modifier: Modifier = Modifier, height: Int = 52,
) {
    val haptic = LocalHapticFeedback.current
    FilledTonalButton(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            model.sendKey(key)
        },
        enabled = enabled, shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = if (key == "enter") Color(0xFF3A4452) else Color(0xFF2A313B),
            contentColor = Color(0xFFE8EAED),
        ),
        contentPadding = PaddingValues(2.dp),
        modifier = modifier.height(height.dp).semantics { contentDescription = description },
    ) { Text(label, fontSize = if (height > 60) 22.sp else 15.sp, maxLines = 1) }
}

@Composable
private fun DPad(model: AppViewModel, ready: Boolean) {
    @Composable
    fun RowScope.Cell(label: String?, key: String = "", description: String = "") {
        if (label == null) Spacer(Modifier.weight(1f))
        else Key(model, label, key, description, ready, Modifier.weight(1f), height = 68)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Cell(null); Cell("▲", "up", "上"); Cell(null) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Cell("◀", "left", "左"); Cell("OK", "enter", "確定"); Cell("▶", "right", "右")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Cell(null); Cell("▼", "down", "下"); Cell(null) }
    }
}

@Composable
private fun AppsButton(model: AppViewModel, ready: Boolean) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true; if (model.apps.isEmpty()) model.loadApps() },
        enabled = ready, modifier = Modifier.fillMaxWidth()) { Text("📺 開啟 App") }
    if (open) AppPicker(model, onDismiss = { open = false }) { model.openApp(it); open = false }
}

@Composable
fun AppPicker(model: AppViewModel, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("選擇 App") },
        text = {
            when {
                model.loadingApps -> Text("讀取中…")
                model.apps.isEmpty() -> Text("讀不到清單。需要電視開啟網路偵錯。")
                else -> LazyColumn {
                    items(model.apps) { name ->
                        Text(name, Modifier.fillMaxWidth().clickable { onPick(name) }.padding(vertical = 12.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { model.loadApps() }) { Text("重新讀取") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("關閉") } },
    )
}
