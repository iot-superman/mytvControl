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
    Column(Modifier.statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("tv 控制器", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { model.openWizard() }) { Text("🧭 設定精靈") }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = model.host, onValueChange = model::hostChanged,
                enabled = model.link == Link.Disconnected, singleLine = true,
                label = { Text("電視 IP") }, modifier = Modifier.weight(1f),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            Button(onClick = { if (model.link == Link.Disconnected) model.connect() else model.disconnect() }) {
                Text(when (model.link) {
                    Link.Disconnected -> "連線"
                    Link.Connecting -> "取消"
                    Link.Connected -> "中斷"
                })
            }
        }
        val status = when {
            model.running != null -> "🔵 巨集執行中"
            model.link == Link.Connected -> "🟢 已連上電視"
            model.link == Link.Connecting -> "🟡 連線中…"
            else -> "⚪ 未連線"
        }
        Text(if (model.message.isEmpty()) status else "$status　${model.message}",
            style = MaterialTheme.typography.bodySmall, maxLines = 2,
            modifier = Modifier.padding(top = 4.dp))
    }
}
