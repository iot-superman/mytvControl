package com.mytvcontrol.tvcontroller.ui

import android.content.res.Configuration
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.ui.text.style.TextOverflow
import com.mytvcontrol.tvcontroller.AppEntry
import com.mytvcontrol.tvcontroller.LIVE_INTERVALS
import com.mytvcontrol.tvcontroller.REALTIME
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
    KeepScreenOn((model.live || model.soundOn) && model.link == Link.Connected) // 螢幕鎖定後聲音會停
    // 用螢幕方向判斷，不用可用高度：鍵盤彈出時版面才不會整個切換、害輸入框失去焦點
    if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE) {
        Row(Modifier.fillMaxSize()) {
            ScreenPanel(model, Modifier.weight(1.3f).fillMaxHeight(), fitHeight = true)
            Controls(model, Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        // 電視畫面固定在上方，只有下面的按鈕會捲動
        Column(Modifier.fillMaxSize()) {
            ScreenPanel(model, Modifier.fillMaxWidth())
            HorizontalDivider()
            Controls(model, Modifier.fillMaxWidth().weight(1f))
        }
    }
}

@Composable
private fun KeepScreenOn(enabled: Boolean) {
    val view = LocalView.current
    DisposableEffect(enabled) {
        view.keepScreenOn = enabled // 正在看畫面時手機不要自動鎖定
        onDispose { view.keepScreenOn = false }
    }
}

@Composable
private fun Controls(model: AppViewModel, modifier: Modifier) {
    val ready = model.link == Link.Connected && model.running == null
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScreenPanel(model: AppViewModel, modifier: Modifier, fitHeight: Boolean = false) {
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    val typing = WindowInsets.isImeVisible // 打字時縮小畫面，輸入框才有位置
    Column(modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val shape = RoundedCornerShape(10.dp)
        val size = when {
            typing -> Modifier.height(110.dp).aspectRatio(16f / 9f)
            // 橫向：先扣掉下面工具列的高度，畫面用剩下的空間，才不會把工具列擠出去
            fitHeight -> Modifier.weight(1f, fill = false).aspectRatio(16f / 9f, matchHeightConstraintsFirst = true)
            else -> Modifier.fillMaxWidth().aspectRatio(16f / 9f)
        }
        // 影像元件本身的說明文字傳不到無障礙系統，所以標在外框
        val description = if (model.streaming) Modifier.semantics { contentDescription = "電視即時畫面" } else Modifier
        Box(size.then(description).clip(shape).background(Color.Black)
            .clickable(enabled = model.screen != null || model.streaming, onClickLabel = "放大電視畫面") { fullscreen = true },
            contentAlignment = Alignment.Center) {
            val image = model.screen
            if (image != null && !model.streaming) {
                Image(image, contentDescription = "電視畫面", contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize())
            }
            // 放大時暫停這一條，同時只開一條串流
            if (model.streaming && !fullscreen) {
                LiveVideo(model.host.trim().substringBefore(':'), model.adbKeyDir, Modifier.fillMaxSize(),
                    onFrame = model::streamStarted, onError = model::streamFailed)
            }
            if (image != null || model.streaming) {
                if (!typing) Text("⛶ 點一下放大", color = Color.White, fontSize = 11.sp,
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                        .background(Color.Black.copy(alpha = .55f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp))
            }
            val hint = if (model.streaming) "" else model.screenMessage.ifEmpty {
                if (image == null) "按「抓畫面」查看電視畫面（需開啟網路偵錯）" else ""
            }
            if (hint.isNotEmpty()) {
                Text(hint, color = Color.LightGray, textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.background(Color.Black.copy(alpha = .7f)).padding(12.dp))
            }
        }
        if (!typing) {
            ScreenToolbar(model)
            SoundRow(model)
        }
    }
    if (fullscreen && (model.streaming || model.screen != null)) FullScreen(model) { fullscreen = false }
}

/** 抓畫面、更新秒數、自動更新放在同一列，省下高度。 */
@Composable
private fun ScreenToolbar(model: AppViewModel) {
    val connected = model.link == Link.Connected
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // 自動更新時文字和狀態固定，按鈕不會每抓一張就閃一下
        FilledTonalButton(onClick = { model.grab() }, enabled = connected && !model.live && !model.grabbing,
            contentPadding = PaddingValues(horizontal = 12.dp)) { Text("📷 抓畫面", maxLines = 1) }
        Spacer(Modifier.weight(1f))
        StepButton("−", "縮短間隔", model.liveInterval > LIVE_INTERVALS.first()) { model.stepInterval(-1) }
        Text(if (model.liveInterval == REALTIME) "即時" else "${model.liveInterval.toString().removeSuffix(".0")} 秒",
            Modifier.width(52.dp),
            textAlign = TextAlign.Center, fontSize = 14.sp, maxLines = 1)
        StepButton("＋", "拉長間隔", model.liveInterval < LIVE_INTERVALS.last()) { model.stepInterval(1) }
        Spacer(Modifier.weight(1f))
        Text("自動", fontSize = 14.sp, modifier = Modifier.padding(end = 6.dp))
        Switch(checked = model.live, onCheckedChange = model::userSetLive, enabled = connected,
            modifier = Modifier.semantics { contentDescription = "自動更新" })
    }
}

/** 即時聲音開關和目前狀態。 */
@Composable
private fun SoundRow(model: AppViewModel) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("🔊 即時聲音", fontSize = 14.sp, maxLines = 1)
        Text(model.soundMessage, Modifier.weight(1f).padding(horizontal = 8.dp),
            fontSize = 12.sp, lineHeight = 15.sp, color = Color.Gray, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Switch(checked = model.soundOn, onCheckedChange = model::setSound,
            enabled = model.link == Link.Connected,
            modifier = Modifier.semantics { contentDescription = "即時聲音" })
    }
    if (model.askSoundInstall) {
        AlertDialog(
            onDismissRequest = { model.confirmSoundInstall(false) },
            title = { Text("需要在電視安裝或更新小程式") },
            text = {
                Text("要在手機聽到電視聲音，需要在電視安裝新版「tv 聲音傳送」。它只擷取正在播放的聲音，" +
                    "不使用麥克風，聲音只透過 ADB 傳給遙控器。\n\n安裝或更新後，電視會詢問擷取同意（第一次還會問錄音權限）；正在聽的其他裝置會中斷。")
            },
            confirmButton = { TextButton(onClick = { model.confirmSoundInstall(true) }) { Text("安裝") } },
            dismissButton = { TextButton(onClick = { model.confirmSoundInstall(false) }) { Text("取消") } },
        )
    }
}

@Composable
private fun StepButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, contentPadding = PaddingValues(0.dp),
        modifier = Modifier.size(40.dp).semantics { contentDescription = description }) { Text(label, fontSize = 18.sp) }
}

/** 全螢幕看畫面；手機直拿時把 16:9 畫面轉 90 度，才能放到最大。 */
@Composable
private fun FullScreen(model: AppViewModel, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color.Black).clickable(onClickLabel = "關閉放大畫面", onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            val fit = if (maxHeight > maxWidth) Modifier.requiredSize(maxHeight, maxWidth).rotate(90f)
            else Modifier.fillMaxSize()
            if (model.streaming) {
                // 影像元件固定 16:9，轉向時比例才不會變形
                LiveVideo(model.host.trim().substringBefore(':'), model.adbKeyDir,
                    fit.aspectRatio(16f / 9f),
                    onFrame = model::streamStarted, onError = { model.streamFailed(it); onClose() })
                // 蓋一層透明的點擊區，影像元件才不會吃掉點擊
                Box(Modifier.fillMaxSize().semantics { contentDescription = "放大的電視畫面" }
                    .clickable(onClickLabel = "關閉放大畫面", onClick = onClose))
            } else {
                model.screen?.let {
                    Image(it, contentDescription = "放大的電視畫面", contentScale = ContentScale.Fit, modifier = fit)
                }
            }
            Text("點一下返回", color = Color.White, fontSize = 12.sp,
                modifier = Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(12.dp)
                    .background(Color.Black.copy(alpha = .55f), RoundedCornerShape(6.dp)).padding(8.dp))
        }
    }
}

@Composable
private fun Key(
    model: AppViewModel, label: String, key: String, description: String,
    enabled: Boolean, modifier: Modifier = Modifier, height: Int = 52,
) {
    val haptic = LocalHapticFeedback.current
    val result = model.feedback?.takeIf { it.key == key }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    FilledTonalButton(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            model.sendKey(key)
        },
        enabled = enabled, shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = when {
                result?.ok == false -> Color(0xFFB3261E)
                pressed || result != null -> Accent
                key == "enter" -> Color(0xFF3A4452)
                else -> Color(0xFF2A313B)
            },
            contentColor = Color(0xFFE8EAED),
        ),
        interactionSource = interaction,
        contentPadding = PaddingValues(2.dp),
        modifier = modifier.height(height.dp).semantics { contentDescription = description },
    ) {
        val mark = when (result?.ok) { true -> "✓ "; false -> "✗ "; null -> "" }
        Text(mark + label, fontSize = if (height > 60) 22.sp else 15.sp, maxLines = 1)
    }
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
        title = {
            Column {
                Text("選擇 App")
                if (model.iconsPending > 0) {
                    Text("圖示讀取中，還有 ${model.iconsPending} 個…", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        text = {
            when {
                model.loadingApps -> Text("讀取中…")
                model.apps.isEmpty() -> Text("讀不到清單。需要電視開啟網路偵錯。")
                else -> LazyColumn(Modifier.heightIn(max = 460.dp)) {
                    items(model.apps, key = { it }) { name -> AppRow(name, model.appEntries[name]) { onPick(name) } }
                }
            }
        },
        confirmButton = { TextButton(onClick = { model.loadApps() }) { Text("重新讀取") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("關閉") } },
    )
}

@Composable
private fun AppRow(packageName: String, entry: AppEntry?, onClick: () -> Unit) {
    val title = entry?.label?.ifBlank { null } ?: packageName
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val shape = RoundedCornerShape(10.dp)
        val icon = entry?.icon
        if (icon != null) {
            // 有些 App 只有橫幅圖，用 Fit 才不會被裁掉
            Image(icon, contentDescription = null, contentScale = ContentScale.Fit,
                modifier = Modifier.size(48.dp).clip(shape))
        } else {
            Box(Modifier.size(48.dp).clip(shape).background(Color(0xFF3A4452)), contentAlignment = Alignment.Center) {
                Text(title.substringAfterLast('.').take(1).uppercase(), color = Color.White, fontSize = 20.sp)
            }
        }
        Column(Modifier.padding(start = 12.dp)) {
            Text(title, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (title != packageName) {
                Text(packageName, style = MaterialTheme.typography.bodySmall, color = Color.Gray,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
