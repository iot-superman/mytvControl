package com.mytvcontrol.tvcontroller.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mytvcontrol.tvcontroller.AppViewModel
import com.mytvcontrol.tvcontroller.Pairing

private val TITLES = listOf("歡迎使用", "找到電視", "和電視配對", "開啟網路偵錯", "確認電視畫面")

private val GUIDE_ANDROID_TV = listOf(
    "開啟「設定」" to "按遙控器的設定鍵，或首頁右上角的齒輪。",
    "進入「關於」" to "設定 → 裝置偏好設定 → 關於（部分版本：設定 → 系統 → 關於）",
    "開啟開發人員模式" to "在「版本號碼 / Android TV OS 版本」上連按 OK 7 次。",
    "開啟網路偵錯" to "回上一層 → 開發人員選項 → 開啟「網路偵錯」。沒有這一項就開「USB 偵錯」。",
)
private val GUIDE_CHINA = listOf(
    "打开「设置」" to "用遥控器进入电视的设置画面。",
    "找到「账号与安全」" to "设置 → 账号与安全",
    "允许 ADB 调试" to "把「ADB 调试」改成「允许」。部分机型要先到「关于」连按版本号 7 次。",
)

@Composable
fun SetupScreen(model: AppViewModel) {
    val step = model.wizardStep.coerceIn(0, TITLES.lastIndex)
    fun go(target: Int) {
        model.stopScan()
        if (step == 2) { if (model.pairing != Pairing.Done) model.cancelPairing() }
        model.wizardStep = target
    }
    BackHandler { if (step > 0) go(step - 1) else model.closeWizard(false) }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(TITLES[step], style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { model.closeWizard(false) }) { Text("稍後再說") }
        }
        LinearProgressIndicator(progress = { (step + 1f) / TITLES.size }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (step) {
                0 -> Welcome()
                1 -> FindStep(model)
                2 -> PairStep(model)
                3 -> GuideStep()
                else -> ScreenStep(model)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            OutlinedButton(onClick = { go(step - 1) }, enabled = step > 0) { Text("◀ 上一步") }
            val last = step == TITLES.lastIndex
            val canNext = when (step) {
                1 -> model.host.isNotBlank()
                else -> true
            }
            Button(onClick = { if (last) model.closeWizard(true) else go(step + 1) }, enabled = canNext) {
                Text(when {
                    last -> "完成並連線"
                    step == 2 && model.pairing != Pairing.Done -> "略過配對 ▶"
                    else -> "下一步 ▶"
                })
            }
        }
    }
}

@Composable
private fun StepCard(number: Int, title: String, detail: String, checkable: Boolean = false) {
    var done by rememberSaveable(title) { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(Accent), contentAlignment = Alignment.Center) {
                Text("$number", color = Color.White, fontWeight = FontWeight.Bold)
            }
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Bold)
                Text(detail, style = MaterialTheme.typography.bodyMedium)
            }
            if (checkable) Checkbox(done, { done = it })
        }
    }
}

@Composable
private fun Welcome() {
    Text("花幾分鐘完成設定，之後直接按「連線」即可。")
    StepCard(1, "電視開機", "停在首頁最方便。")
    StepCard(2, "連同一個 Wi-Fi", "手機和電視要在同一台路由器上，不要用訪客網路或行動網路。")
    StepCard(3, "拿好電視遙控器", "設定時需要在電視上操作。")
}

@Composable
private fun FindStep(model: AppViewModel) {
    LaunchedEffect(Unit) { model.scan() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (model.scanning) "搜尋中…" else "找到 ${model.found.size} 台電視", Modifier.weight(1f))
        FilledTonalButton(onClick = { model.scan() }, enabled = !model.scanning) { Text("🔍 重新搜尋") }
    }
    for (tv in model.found) {
        Card(onClick = { model.hostChanged(tv.ip) }, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = model.host == tv.ip, onClick = { model.hostChanged(tv.ip) })
                Column { Text(tv.name, fontWeight = FontWeight.Bold); Text(tv.ip) }
            }
        }
    }
    OutlinedTextField(model.host, model::hostChanged, label = { Text("電視 IP（找不到時自己輸入）") },
        singleLine = true, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    Text("電視 IP 可在電視的「設定 → 網路」或路由器管理頁面查到。", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun PairStep(model: AppViewModel) {
    var code by rememberSaveable { mutableStateOf("") }
    Text("電視 ${model.host}。按「開始配對」，電視會顯示 6 碼配對碼。配對一次即可。")
    Button(onClick = { code = ""; model.startPairing() },
        enabled = model.pairing == Pairing.Idle) { Text("開始配對") }
    OutlinedTextField(
        code, { value -> code = value.uppercase().filter { it in "0123456789ABCDEF" }.take(6) },
        enabled = model.pairing == Pairing.WaitingCode, singleLine = true, label = { Text("配對碼（0–9、A–F）") },
        textStyle = LocalTextStyle.current.copy(fontSize = 28.sp, letterSpacing = 8.sp),
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters,
            keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
    )
    Button(onClick = { model.submitCode(code) },
        enabled = model.pairing == Pairing.WaitingCode && code.length == 6) { Text("確認配對碼") }
    if (model.pairing == Pairing.Working) CircularProgressIndicator()
    if (model.pairingMessage.isNotEmpty()) {
        Text((if (model.pairing == Pairing.Done) "✅ " else "") + model.pairingMessage)
    }
}

@Composable
private fun GuideStep() {
    var china by rememberSaveable { mutableStateOf(false) }
    Text("看電視畫面需要這個功能；只用按鍵可以直接按下一步。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(!china, { china = false }, label = { Text("Android TV / Google TV") })
        FilterChip(china, { china = true }, label = { Text("中国版系统") })
    }
    (if (china) GUIDE_CHINA else GUIDE_ANDROID_TV).forEachIndexed { index, (title, detail) ->
        StepCard(index + 1, title, detail, checkable = true)
    }
    Text("⚠️ 網路偵錯開著時，同網路的其他裝置可以要求控制電視。只在信任的家用網路開啟，看到不認識的授權視窗請按拒絕。",
        color = Color(0xFFFFB74D), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ScreenStep(model: AppViewModel) {
    Text("按「測試抓畫面」。電視跳出「允許偵錯」視窗時，勾「一律允許」再按允許。這一步可以略過。")
    Button(onClick = { model.grab() }, enabled = !model.grabbing) {
        Text(if (model.grabbing) "測試中…" else "📷 測試抓畫面")
    }
    model.screen?.let {
        Image(it, contentDescription = "電視畫面", modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f))
    }
    if (model.screenVerified) Text("✅ 成功抓到電視畫面！")
    else if (model.screenMessage.isNotEmpty()) Text(model.screenMessage)
}
