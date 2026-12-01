package com.mytvcontrol.tvcontroller.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import com.mytvcontrol.tvcontroller.AppViewModel
import com.mytvcontrol.tvcontroller.Link

val Accent = Color(0xFFFF6700)
private val Colors = darkColorScheme(
    primary = Accent, onPrimary = Color.White, secondaryContainer = Color(0xFF4A2A12),
    background = Color(0xFF111418), surface = Color(0xFF111418),
    surfaceContainer = Color(0xFF1C2128), surfaceContainerHighest = Color(0xFF2A313B),
)

@Composable
fun TvControllerApp(model: AppViewModel) {
    MaterialTheme(colorScheme = Colors) {
        Surface(Modifier.fillMaxSize()) {
            if (model.showWizard) SetupScreen(model) else MainScreen(model)
        }
    }
}

@Composable
private fun MainScreen(model: AppViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Scaffold(
        topBar = { ConnectionBar(model) },
        bottomBar = {
            NavigationBar {
                listOf("🎮" to "遙控", "⚡" to "巨集").forEachIndexed { index, (icon, title) ->
                    NavigationBarItem(
                        selected = tab == index, onClick = { tab = index },
                        icon = { Text(icon) }, label = { Text(title) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize()) {
            if (tab == 0) RemoteScreen(model) else MacroScreen(model)
        }
    }
}

@Composable
private fun ConnectionBar(model: AppViewModel) {
    val status = when {
        model.running != null -> "🔵 巨集執行中"
        model.link == Link.Connected -> "🟢 已連上電視"
        model.link == Link.Connecting -> "🟡 連線中…"
        else -> "⚪ 未連線"
    }
    // 一打開（或斷線回到這裡）就自動找電視
    LaunchedEffect(model.link == Link.Disconnected) { model.autoSearch() }
    // 「已連線」和狀態重複，不用再顯示一次
    val note = model.message.takeIf { it.isNotEmpty() && it != "已連線" }
    if (model.link == Link.Connected) {
        // 連上後收成一列，把高度留給電視畫面和按鈕
        Column(Modifier.statusBarsPadding().padding(start = 16.dp, end = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(status, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(note ?: model.host, style = MaterialTheme.typography.bodySmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                TextButton(onClick = { model.disconnect() }) { Text("中斷") }
                TextButton(onClick = { model.openWizard() },
                    modifier = Modifier.semantics { contentDescription = "設定精靈" }) { Text("🧭", fontSize = 20.sp) }
            }
        }
        return
    }
    Column(Modifier.statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("tv 控制器", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { model.openWizard() }) { Text("🧭 設定精靈") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HostField(model, Modifier.weight(1f))
            OutlinedButton(onClick = { model.search() },
                enabled = model.link == Link.Disconnected && !model.scanning) {
                Text(if (model.scanning) "搜尋中…" else "🔍 搜尋")
            }
        }
        Button(onClick = { if (model.link == Link.Disconnected) model.connect() else model.disconnect() },
            modifier = Modifier.fillMaxWidth()) {
            Text(if (model.link == Link.Connecting) "取消" else "連線")
        }
        Text(if (note == null) status else "$status　$note",
            style = MaterialTheme.typography.bodySmall, maxLines = 2,
            modifier = Modifier.padding(top = 4.dp))
    }
}

/** 電視 IP：可以自己打，也可以按 ▼ 從搜尋結果選。 */
@Composable
private fun HostField(model: AppViewModel, modifier: Modifier) {
    var open by remember { mutableStateOf(false) }
    val idle = model.link == Link.Disconnected
    val name = model.found.firstOrNull { it.ip == model.host }?.name
    Box(modifier) {
        OutlinedTextField(
            value = model.host, onValueChange = model::chooseHost,
            enabled = idle, singleLine = true,
            label = { Text(if (name == null) "電視 IP" else "電視 IP・$name", maxLines = 1,
                overflow = TextOverflow.Ellipsis) },
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            trailingIcon = {
                IconButton(onClick = { open = true }, enabled = idle,
                    modifier = Modifier.semantics { contentDescription = "找到的電視" }) { Text("▼") }
            },
        )
        DropdownMenu(expanded = open && idle, onDismissRequest = { open = false }) {
            if (model.found.isEmpty()) {
                DropdownMenuItem(enabled = false, onClick = {},
                    text = { Text(if (model.scanning) "搜尋中…" else "沒找到電視") })
            }
            for (tv in model.found) {
                DropdownMenuItem(
                    onClick = { open = false; model.chooseHost(tv.ip) },
                    text = { Text("${tv.ip}　${tv.name}") },
                )
            }
        }
    }
}
