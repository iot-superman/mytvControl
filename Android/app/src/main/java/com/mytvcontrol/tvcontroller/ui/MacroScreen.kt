package com.mytvcontrol.tvcontroller.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mytvcontrol.tvcontroller.AppViewModel
import com.mytvcontrol.tvcontroller.Link
import com.mytvcontrol.tvcontroller.core.Macro

private val CHIPS = listOf("▲" to "up", "▼" to "down", "◀" to "left", "▶" to "right", "OK" to "enter",
    "返回" to "back", "首頁" to "home", "等1秒" to "wait:1", "等5秒" to "wait:5")

@Composable
fun MacroScreen(model: AppViewModel) {
    var editing by rememberSaveable { mutableStateOf<Int?>(null) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Button(
            onClick = { model.stopMacro() }, enabled = model.running != null, modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer),
        ) { Text("■ 停止巨集") }
        model.macros.forEachIndexed { index, macro ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("M${index + 1}　${macro.name}", fontWeight = FontWeight.Bold)
                        val detail = macro.steps.ifEmpty { macro.app.ifEmpty { "（尚未設定）" } }
                        Text(detail + if (macro.repeat > 1) "　×${macro.repeat}" else "", maxLines = 1,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { editing = index }, enabled = model.running == null) { Text("✎ 編輯") }
                    Button(onClick = { model.runSlot(index) },
                        enabled = model.link == Link.Connected && model.running == null && !macro.isEmpty) {
                        Text(if (model.running == index) "…" else "▶")
                    }
                }
            }
        }
        Text("切到其他 App 或鎖螢幕時，執行中的巨集會停止。", style = MaterialTheme.typography.bodySmall)
        for (line in model.log) Text(line, style = MaterialTheme.typography.bodySmall)
    }
    editing?.let { index -> MacroEditor(model, index) { editing = null } }
}

@Composable
private fun MacroEditor(model: AppViewModel, index: Int, onDone: () -> Unit) {
    val original: Macro = model.macros[index]
    var name by rememberSaveable { mutableStateOf(original.name) }
    var steps by rememberSaveable { mutableStateOf(original.steps) }
    var app by rememberSaveable { mutableStateOf(original.app) }
    var repeat by rememberSaveable { mutableStateOf(original.repeat.toString()) }
    var gap by rememberSaveable { mutableStateOf(original.gap.toString()) }
    var error by rememberSaveable { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    var inserting by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("編輯 M${index + 1}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it.take(30) }, label = { Text("名稱") }, singleLine = true)
                OutlinedTextField(steps, { steps = it.take(1000) }, label = { Text("按鍵順序") },
                    placeholder = { Text("open:com.example.tv wait:8 enter") }, minLines = 2)
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((label, token) in CHIPS) {
                        AssistChip(onClick = { steps = "$steps $token".trim() }, label = { Text(label) })
                    }
                    AssistChip(onClick = { inserting = true; if (model.apps.isEmpty()) model.loadApps() },
                        label = { Text("＋開啟 App") })
                    AssistChip(onClick = { steps = steps.trim().substringBeforeLast(' ', "") }, label = { Text("⌫") })
                }
                OutlinedTextField(app, { app = it.take(300) }, label = { Text("App 套件名稱或網址（選填）") }, singleLine = true)
                TextButton(onClick = { picking = true; if (model.apps.isEmpty()) model.loadApps() }) { Text("從電視的 App 清單選") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(repeat, { repeat = it.take(2) }, label = { Text("重複次數") }, singleLine = true,
                        modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(gap, { gap = it.take(4) }, label = { Text("間隔（秒）") }, singleLine = true,
                        modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(onClick = {
                val times = repeat.toIntOrNull()
                val seconds = gap.toDoubleOrNull()
                val problem = if (times == null || seconds == null) "次數和間隔要是數字"
                else model.saveMacro(index, Macro(name, steps.replace('\n', ' '), app, times, seconds))
                if (problem == null) onDone() else error = problem
            }) { Text("儲存") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("取消") } },
    )
    if (inserting) AppPicker(model, onDismiss = { inserting = false }) {
        steps = "$steps open:$it wait:8".trim()
        inserting = false
    }
    if (picking) AppPicker(model, onDismiss = { picking = false }) { app = it; picking = false }
}
