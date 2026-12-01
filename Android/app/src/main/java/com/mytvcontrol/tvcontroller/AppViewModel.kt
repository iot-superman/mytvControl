package com.mytvcontrol.tvcontroller

import android.app.Application
import android.os.Build
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mytvcontrol.tvcontroller.core.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Link { Disconnected, Connecting, Connected }

enum class Pairing { Idle, Working, WaitingCode, Done }

private val HOST_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9.\\-]*")
private const val MAX_PENDING_KEYS = 3
private const val SCAN_MS = 8_000L
const val WIZARD_PAIR_STEP = 2

enum class SoundSetup { Unknown, Missing, Outdated, Ready, Verified }
/** 自動更新方式：REALTIME 是即時影像；其他是定時截圖，上一張收到後再等幾秒 */
const val REALTIME = 0f
val LIVE_INTERVALS = listOf(REALTIME, 0.5f, 1f, 1.5f, 2f, 3f, 5f, 10f, 15f, 30f, 60f)
private const val FALLBACK_INTERVAL = 1.5f

/** 剛剛按的鍵有沒有送出去，用來讓按鈕本身顯示結果。 */
class AppEntry(val label: String, val icon: ImageBitmap?)

data class KeyFeedback(val key: String, val ok: Boolean, val id: Long)

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("tv", 0)
    private val main = Handler(Looper.getMainLooper())
    private val keyThread = Dispatchers.IO.limitedParallelism(1) // 單一執行緒確保按鍵順序
    private val screenThread = Dispatchers.IO.limitedParallelism(1)
    private val discovery = Discovery(app)

    var host by mutableStateOf(prefs.getString("host", "").orEmpty())
    var link by mutableStateOf(Link.Disconnected)
        private set
    var message by mutableStateOf("")
        private set
    var showWizard by mutableStateOf(!prefs.getBoolean("wizard_done", false))
        private set
    var wizardStep by mutableStateOf(0)

    val found = mutableStateListOf<FoundTv>()
    var scanning by mutableStateOf(false)
        private set
    var pairing by mutableStateOf(Pairing.Idle)
        private set
    var pairingMessage by mutableStateOf("")
        private set

    var screen by mutableStateOf<ImageBitmap?>(null)
        private set
    var screenMessage by mutableStateOf("")
        private set
    var grabbing by mutableStateOf(false)
        private set
    var live by mutableStateOf(false)
        private set
    private var foregroundState by mutableStateOf(true)
    /** 為真時畫面由 LiveVideo 播放即時串流 */
    val streaming get() = live && liveInterval == REALTIME && link == Link.Connected && foregroundState
    /** 使用者要聽聲音（不記住：打開可能需要在電視上按同意） */
    var soundOn by mutableStateOf(false)
        private set
    var soundMessage by mutableStateOf("")
        private set
    var soundPlaying by mutableStateOf(false)
        private set
    var askSoundInstall by mutableStateOf(false)
        private set
    /** 設定精靈裡「電視聲音」那一步的狀態 */
    var soundSetup by mutableStateOf(SoundSetup.Unknown)
        private set
    var soundSetupBusy by mutableStateOf(false)
        private set
    var soundSetupMessage by mutableStateOf("")
        private set
    private var soundSetupJob: Job? = null
    @Volatile private var soundProbe: AdbScreen? = null
    private var soundSession: SoundSession? = null
    private var soundJob: Job? = null
    var feedback by mutableStateOf<KeyFeedback?>(null)
        private set
    private var feedbackJob: Job? = null
    private var refreshRequested = false
    val adbKeyDir get() = File(getApplication<Application>().filesDir, "adb")
    var liveInterval by mutableStateOf(
        prefs.getFloat("interval_mode", REALTIME).takeIf { it in LIVE_INTERVALS } ?: REALTIME)
        private set
    var screenVerified by mutableStateOf(false)
        private set
    val apps = mutableStateListOf<String>()
    /** 套件名稱 -> 顯示名稱和圖示；清單先出現，這裡逐一補上 */
    val appEntries = mutableStateMapOf<String, AppEntry>()
    var iconsPending by mutableStateOf(0)
        private set
    private var iconJob: Job? = null
    private val iconThread = Dispatchers.IO.limitedParallelism(1) // 另開 ADB 連線，不卡住畫面
    var loadingApps by mutableStateOf(false)
        private set

    val macros = mutableStateListOf<Macro>().apply { addAll(loadMacros()) }
    var running by mutableStateOf<Int?>(null)
        private set
    val log = mutableStateListOf<String>()

    private var remote: TvRemote? = null
    private var adb: AdbScreen? = null // 只在 screenThread 上使用
    private var pairingSession: TvPairing? = null
    private var identityCache: Identity? = null
    private var wantConnection = false
    private var foreground = true
    private var pendingKeys = 0
    private var connectJob: Job? = null
    private var macroJob: Job? = null
    private var liveJob: Job? = null
    private var scanJob: Job? = null
    private var pairingJob: Job? = null

    private fun addLog(text: String) {
        log.add(0, "${SimpleDateFormat("HH:mm:ss", Locale.TAIWAN).format(Date())}  $text")
        while (log.size > 40) log.removeAt(log.lastIndex)
    }

    private fun say(text: String) {
        message = text
        addLog(text)
    }

    @Synchronized
    private fun identity(): Identity =
        identityCache ?: Identity.loadOrCreate(File(getApplication<Application>().filesDir, "identity.p12"))
            .also { identityCache = it }

    private fun cleanHost(): String? {
        val value = host.trim().substringBefore(':')
        return value.takeIf { HOST_PATTERN.matches(it) }
    }

    // ---------- 連線 ----------
    fun connect() {
        val target = cleanHost() ?: return say("請輸入電視 IP，例如 192.168.31.50")
        if (link != Link.Disconnected) return
        link = Link.Connecting
        wantConnection = true
        say("連線到 $target …")
        connectJob = viewModelScope.launch {
            try {
                var address = target
                val client = try {
                    open(target)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 路由器可能換了電視的 IP；找不到同一台就照原本的錯誤處理
                    val moved = relocate(target) ?: throw e
                    address = moved.first
                    moved.second
                }
                remote = client
                if (address != target) hostChanged(address)
                link = Link.Connected
                prefs.edit().putString("host", address).putString("tv_cert", client.serverFingerprint).apply()
                say(if (address == target) "已連線" else "電視換了 IP，已改連 $address")
                // 沒有手動關掉的話，連上就開始自動更新畫面
                if (prefs.getBoolean("live", true)) setLiveEnabled(true) else grab()
            } catch (e: CancellationException) {
                throw e
            } catch (e: NeedPairingException) {
                link = Link.Disconnected
                wantConnection = false
                say("這支手機還沒和電視配對")
                openWizard(WIZARD_PAIR_STEP)
            } catch (e: Exception) {
                link = Link.Disconnected
                say(e.message ?: "連線失敗")
            }
        }
    }

    private suspend fun open(target: String, timeoutMs: Int = 8_000): TvRemote {
        var created: TvRemote? = null
        var done = false
        try {
            withContext(Dispatchers.IO) {
                lateinit var client: TvRemote
                client = TvRemote(target, identity(), onClosed = { reason -> main.post { lost(client, reason) } })
                created = client
                client.connect(timeoutMs)
            }
            done = true
            return created!!
        } finally {
            if (!done) created?.close() // 失敗或中途取消都不能留下連線
        }
    }

    /** 上次連成功的電視連不到時，掃描找同一張憑證的電視。回傳（新 IP, 連線）。 */
    private suspend fun relocate(oldHost: String): Pair<String, TvRemote>? {
        val expected = prefs.getString("tv_cert", "").orEmpty()
        if (expected.isEmpty() || !pairedBefore(oldHost)) return null
        say("連不到 $oldHost，找找看電視是不是換了 IP…")
        scan()
        val tried = mutableSetOf(oldHost)
        try {
            return withTimeoutOrNull(15_000) {
                var match: Pair<String, TvRemote>? = null
                while (match == null) {
                    val next = found.firstOrNull { it.ip !in tried }
                    if (next == null) {
                        if (!scanning) break
                        delay(300)
                        continue
                    }
                    tried.add(next.ip)
                    val client = try {
                        open(next.ip, 4_000)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        continue
                    }
                    if (client.serverFingerprint == expected) match = next.ip to client else client.close()
                }
                match
            }
        } finally {
            stopScan()
        }
    }

    private fun lost(client: TvRemote, reason: String) {
        if (remote !== client) return
        remote = null
        link = Link.Disconnected
        stopMacro()
        say("和電視的連線中斷：$reason")
    }

    fun disconnect() {
        wantConnection = false
        connectJob?.cancel()
        stopMacro()
        stopSound()
        setLiveEnabled(false)
        remote?.close()
        remote = null
        link = Link.Disconnected
        screen = null
        screenVerified = false
        clearApps()
        closeAdb()
        message = ""
    }

    private fun clearApps() {
        iconJob?.cancel()
        apps.clear()
        appEntries.clear()
    }

    fun sendKey(name: String) {
        val client = remote ?: return
        // 限制排隊數量，連按時電視才不會事後一直跑
        if (running != null || pendingKeys >= MAX_PENDING_KEYS) return
        pendingKeys++
        viewModelScope.launch {
            try {
                withContext(keyThread) { client.key(name) }
                showFeedback(name, true)
                refreshSoon()
            } catch (e: TvException) {
                showFeedback(name, false)
                say(e.message.orEmpty())
            } finally {
                pendingKeys--
            }
        }
    }

    private fun showFeedback(key: String, ok: Boolean) {
        feedbackJob?.cancel()
        feedback = KeyFeedback(key, ok, System.nanoTime())
        feedbackJob = viewModelScope.launch {
            delay(700)
            feedback = null
        }
    }

    /** 定時截圖模式：按鍵後提早抓下一張（即時模式本來就會跟著畫面更新）。 */
    private fun refreshSoon() {
        if (streaming || !screenVerified) return
        if (live) refreshRequested = true
        else viewModelScope.launch { delay(500); grabOnce() }
    }

    fun streamStarted() {
        screenVerified = true
        screenMessage = ""
    }

    fun streamFailed(reason: String) {
        if (!streaming) return
        // 只在這次改用定時截圖，不改使用者存的偏好
        liveInterval = FALLBACK_INTERVAL
        addLog("即時畫面無法使用，改用定時截圖：$reason")
        restartLive()
    }

    fun sendText(value: String, onSent: () -> Unit) {
        val client = remote ?: return
        if (running != null || value.isEmpty()) return
        viewModelScope.launch {
            try {
                withContext(keyThread) { client.text(value) }
                onSent()
            } catch (e: TvException) {
                say(e.message.orEmpty())
            }
        }
    }

    // ---------- 電視畫面（ADB） ----------
    private fun openAdb(target: String): AdbScreen =
        adb ?: AdbScreen(target, File(getApplication<Application>().filesDir, "adb")).also { adb = it }

    private fun closeAdb() {
        viewModelScope.launch(screenThread) { adb?.close(); adb = null }
    }

    private suspend fun <T> withAdb(block: (AdbScreen) -> T): T {
        val target = cleanHost() ?: throw TvException("請先輸入電視 IP")
        return withContext(screenThread) {
            try {
                block(openAdb(target))
            } catch (e: Exception) {
                adb?.close()
                adb = null // 下次重新連線
                throw e
            }
        }
    }

    private suspend fun grabOnce(): Boolean {
        if (grabbing) return true
        grabbing = true
        screenMessage = if (screen == null) "抓取畫面中…電視若跳出授權視窗，請按「一律允許」" else ""
        return try {
            val requested = host
            val image = withAdb { adbScreen ->
                val png = adbScreen.screenshot()
                BitmapFactory.decodeByteArray(png, 0, png.size)?.asImageBitmap()
                    ?: throw TvException("截圖內容無法解析")
            }
            if (requested == host) {
                screen = image
                screenVerified = true
                screenMessage = ""
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            screenMessage = e.message ?: "抓不到畫面"
            screenVerified = false
            false
        } finally {
            grabbing = false
        }
    }

    fun grab() {
        viewModelScope.launch { grabOnce() }
    }

    /** direction: -1 縮短間隔，+1 拉長間隔 */
    fun stepInterval(direction: Int) {
        val index = (LIVE_INTERVALS.indexOf(liveInterval) + direction).coerceIn(0, LIVE_INTERVALS.lastIndex)
        liveInterval = LIVE_INTERVALS[index]
        prefs.edit().putFloat("interval_mode", liveInterval).apply()
        restartLive()
    }

    /** 使用者親手切換才記住；程式因失敗自動關閉時不改偏好。 */
    fun userSetLive(enabled: Boolean) {
        prefs.edit().putBoolean("live", enabled).apply()
        setLiveEnabled(enabled)
    }

    private fun setLiveEnabled(enabled: Boolean) {
        live = enabled
        restartLive()
    }

    private fun restartLive() {
        liveJob?.cancel()
        refreshRequested = false
        if (!live || !foreground || liveInterval == REALTIME) return
        liveJob = viewModelScope.launch {
            while (isActive && live) {
                refreshRequested = false // 這張開始抓之後才按的鍵，要再補抓一張
                if (!grabOnce()) {
                    live = false // 失敗就停下來，不要一直重試
                    break
                }
                // 分小段等待，等待途中改秒數也會立刻套用
                var waited = 0L
                while (waited < (liveInterval * 1000).toLong()) {
                    // 剛按過鍵：最多再等 0.3 秒讓電視更新畫面，就抓下一張
                    if (refreshRequested && waited >= 300) break
                    delay(100)
                    waited += 100
                }
            }
        }
    }

    // ---------- 設定精靈：電視聲音 ----------
    private fun soundSetupTask(message: String, work: suspend () -> Unit) {
        if (soundSetupBusy) return
        soundSetupBusy = true
        soundSetupMessage = message
        soundSetupJob = viewModelScope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                soundSetupMessage = "⚠️ ${e.message ?: "失敗"}"
            }
            soundSetupBusy = false
        }
    }

    fun checkSoundSender() = soundSetupTask("檢查電視…（跳出「允許偵錯」時請按允許）") {
        val version = withAdb { it.audioVersion() }
        soundSetup = when {
            version == null -> SoundSetup.Missing
            version < AUDIO_REQUIRED_VERSION -> SoundSetup.Outdated
            else -> SoundSetup.Ready
        }
        soundSetupMessage = when (soundSetup) {
            SoundSetup.Missing -> "電視上還沒安裝。按「安裝到電視」。"
            SoundSetup.Outdated -> "電視上是舊版。按「更新」，更新後要重新同意。"
            else -> "✅ 電視上已安裝最新版。按「測試聲音」。"
        }
    }

    fun installSoundSender() = soundSetupTask("安裝中…電視若跳出確認，請按允許") {
        val apk = soundSenderApk()
        withAdb { it.installAudio(apk) }
        soundSetup = SoundSetup.Ready
        soundSetupMessage = "✅ 安裝完成。按「測試聲音」。"
    }

    fun testSound() = soundSetupTask("開啟聲音中…") {
        val target = cleanHost() ?: throw TvException("請先輸入電視 IP")
        val peak = coroutineScope {
            val probe = async(Dispatchers.IO) {
                // 另開一條連線，等電視同意的期間不卡住抓畫面
                AdbScreen(target, adbKeyDir).use { connection ->
                    soundProbe = connection
                    connection.probeAudio({ !isActive }) { text ->
                        main.post { if (soundSetupBusy) soundSetupMessage = text }
                    }
                }
            }
            probe.await()
        } ?: return@soundSetupTask
        soundSetup = SoundSetup.Verified
        soundSetupMessage = if (peak > 0) "✅ 成功收到電視聲音！連線後打開「即時聲音」就能聽。"
        else "⚠️ 連線正常，但收到的是靜音。請確認節目正在出聲；有些 App 不允許聲音被擷取。"
        if (peak == 0) soundSetup = SoundSetup.Ready
    }

    /** 離開這一步、換電視或關掉精靈時呼叫。 */
    fun cancelSoundSetup() {
        if (!soundSetupBusy) return
        soundSetupJob?.cancel()
        soundSetupBusy = false
        soundSetupMessage = ""
        val connection = soundProbe
        soundProbe = null
        // 關閉連線，讓卡在讀取中的執行緒立刻結束
        viewModelScope.launch(Dispatchers.IO) { runCatching { connection?.close() } }
    }

    private suspend fun soundSenderApk(): File = withContext(Dispatchers.IO) {
        File(getApplication<Application>().cacheDir, TV_AUDIO_APK).also { file ->
            getApplication<Application>().assets.open(TV_AUDIO_APK).use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
        }
    }

    // ---------- 即時聲音 ----------
    fun setSound(on: Boolean) {
        stopSound()
        if (!on || link != Link.Connected) return
        soundOn = true
        soundMessage = "準備中…"
        soundJob = viewModelScope.launch {
            try {
                if (withAdb { it.audioInstalled() }) startSoundSession() else askSoundInstall = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                soundFailed(e.message ?: "無法開啟聲音")
            }
        }
    }

    fun confirmSoundInstall(agreed: Boolean) {
        if (!askSoundInstall) return
        askSoundInstall = false
        if (!agreed) return stopSound()
        soundMessage = "安裝或更新中…電視若跳出確認，請按允許"
        soundJob = viewModelScope.launch {
            try {
                val apk = soundSenderApk()
                withAdb { it.installAudio(apk) }
                startSoundSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                soundFailed("安裝失敗：${e.message}")
            }
        }
    }

    private fun startSoundSession() {
        val target = cleanHost() ?: return stopSound()
        if (!soundOn || !foreground) return
        soundSession?.stop()
        lateinit var session: SoundSession
        // 回呼來自背景執行緒；已經換掉的舊連線一律不理會
        fun ifCurrent(action: () -> Unit) {
            main.post { if (soundSession === session) action() }
        }
        soundMessage = "連線中…"
        session = SoundSession(target, adbKeyDir,
            onStatus = { text -> ifCurrent { soundMessage = text } },
            onStarted = { ifCurrent { soundPlaying = true; soundMessage = "播放中" } },
            onError = { reason -> ifCurrent { soundFailed(reason) } })
        soundSession = session
    }

    private fun soundFailed(reason: String) {
        stopSound()
        soundMessage = reason
        addLog("即時聲音停止：$reason")
    }

    private fun stopSound() {
        soundJob?.cancel()
        soundSession?.stop()
        soundSession = null
        soundOn = false
        soundPlaying = false
        askSoundInstall = false
        soundMessage = ""
    }

    fun loadApps() {
        if (loadingApps) return
        loadingApps = true
        viewModelScope.launch {
            try {
                val list = withAdb { it.packages() }
                apps.clear()
                apps.addAll(list)
                loadIcons(list)
            } catch (e: Exception) {
                say(e.message ?: "讀不到 App 清單")
            } finally {
                loadingApps = false
            }
        }
    }

    private fun loadIcons(packages: List<String>) {
        iconJob?.cancel()
        val target = cleanHost() ?: return
        val app = getApplication<Application>()
        iconsPending = packages.size
        iconJob = viewModelScope.launch {
            var connection: AdbScreen? = null
            try {
                for (name in packages) {
                    val entry = withContext(iconThread) {
                        // 偶爾會有一次讀取失敗，重新連線再試一次
                        repeat(2) {
                            try {
                                val adbForIcons = connection ?: AdbScreen(target, adbKeyDir).also { connection = it }
                                val info = AppIconLoader(adbForIcons, File(app.cacheDir, "icons")).load(name)
                                return@withContext AppEntry(info.label, decodeIcon(info.image))
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                connection?.close()
                                connection = null
                            }
                        }
                        null
                    }
                    if (entry != null) appEntries[name] = entry
                    iconsPending--
                }
            } finally {
                iconsPending = 0
                connection?.let { c -> kotlin.concurrent.thread { c.close() } }
            }
        }
    }

    private fun decodeIcon(data: ByteArray): ImageBitmap? {
        if (data.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        var sample = 1 // 圖示顯示得很小，大圖先縮小省記憶體
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 144) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(data, 0, data.size, options)?.asImageBitmap()
    }

    /** 套件名稱優先用 ADB 開啟（比較可靠）；沒有 ADB 或是網址時用遙控協定。 */
    private suspend fun launchTarget(target: String) {
        if (screenVerified && "://" !in target) {
            withAdb { it.launch(target) }
        } else {
            val client = remote ?: throw TvException("電視未連線")
            withContext(keyThread) { client.launch(target) }
        }
    }

    fun openApp(target: String) {
        if (running != null) return
        viewModelScope.launch {
            try {
                launchTarget(target)
                say("已送出開啟 $target 的指令")
            } catch (e: Exception) {
                say(e.message ?: "開啟失敗")
            }
        }
    }

    // ---------- 巨集 ----------
    fun runSlot(index: Int) {
        val client = remote ?: return say("請先連線到電視")
        if (running != null) return
        val macro = macros[index]
        running = index
        macroJob = viewModelScope.launch {
            try {
                runMacro(
                    macro,
                    key = { name -> withContext(keyThread) { client.key(name) } },
                    launchApp = { launchTarget(it) },
                    log = ::addLog,
                )
                say("「${macro.name}」完成")
            } catch (e: CancellationException) {
                addLog("「${macro.name}」已停止")
                throw e
            } catch (e: Exception) {
                say("「${macro.name}」中止：${e.message}")
            } finally {
                running = null
            }
        }
    }

    fun stopMacro() {
        macroJob?.cancel()
    }

    /** 成功回傳 null，否則回傳錯誤訊息。 */
    fun saveMacro(index: Int, macro: Macro): String? {
        if (running != null) return "巨集執行中，請先停止"
        return try {
            macros[index] = macro.validated(index)
            val json = JSONArray()
            macros.forEach {
                json.put(JSONObject().put("name", it.name).put("steps", it.steps).put("app", it.app)
                    .put("repeat", it.repeat).put("gap", it.gap))
            }
            prefs.edit().putString("macros", json.toString()).apply()
            null
        } catch (e: TvException) {
            e.message
        }
    }

    private fun loadMacros(): List<Macro> {
        val json = runCatching { JSONArray(prefs.getString("macros", "[]")) }.getOrDefault(JSONArray())
        return List(MACRO_SLOTS) { index ->
            runCatching {
                val o = json.getJSONObject(index)
                Macro(o.getString("name"), o.optString("steps"), o.optString("app"),
                    o.optInt("repeat", 1), o.optDouble("gap", 1.0)).validated(index)
            }.getOrDefault(Macro.default(index))
        }
    }

    // ---------- 設定精靈 ----------
    fun openWizard(step: Int = 0) {
        disconnect()
        cancelPairing()
        wizardStep = step
        showWizard = true
    }

    fun closeWizard(connectNow: Boolean) {
        cancelSoundSetup()
        stopScan()
        cancelPairing()
        showWizard = false
        prefs.edit().putBoolean("wizard_done", true).apply()
        closeAdb()
        if (connectNow) connect()
    }

    /** 使用者自己打或選過 IP 之後，自動搜尋不能再蓋掉它。 */
    private var hostChosen = false

    fun chooseHost(value: String) {
        hostChosen = true
        hostChanged(value)
    }

    /** 主畫面的「搜尋」：找完自動填入。 */
    fun search() {
        hostChosen = false
        scan(autoFill = true)
    }

    /** 打開 App、回到前景或斷線後，沒連線就自己找電視。 */
    fun autoSearch() {
        if (link == Link.Disconnected && !showWizard && !scanning) scan(autoFill = true)
    }

    private fun fillFound(before: String) {
        if (link != Link.Disconnected || showWizard) return
        if (found.isEmpty()) return say("沒找到電視，請確認電視開機且在同一個 Wi-Fi")
        if (hostChosen) return
        val pick = autoPick(host, found.map { it.ip })
        when {
            pick != null -> {
                hostChanged(pick)
                say("自動找到電視 $pick，請按「連線」")
            }
            host !in found.map { it.ip } -> say("找到 ${found.size} 台電視，請按 ▼ 選擇")
            host != before -> say("自動找到電視 $host，請按「連線」")
        }
    }

    fun scan(autoFill: Boolean = false) {
        stopScan()
        val before = host
        found.clear()
        scanning = true
        discovery.start(
            onFound = { tv ->
                main.post {
                    val index = found.indexOfFirst { it.ip == tv.ip }
                    if (index < 0) found.add(tv)
                    else if (found[index].name == UNNAMED_TV) found[index] = tv // 之後查到名字就換上
                    if (host.isBlank()) host = tv.ip
                }
            },
            onError = { text -> main.post { say(text) } }, // 連接埠掃描還在進行
        )
        scanJob = viewModelScope.launch {
            delay(SCAN_MS)
            scanJob = null // 下面的 stopScan 不能把自己取消掉
            stopScan()
            if (autoFill) fillFound(before)
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        discovery.stop()
        scanning = false
    }

    /** 電視認得這支手機嗎？只開控制連線試一下，電視上不會跳出任何視窗。 */
    private suspend fun isPaired(target: String): Boolean = withContext(Dispatchers.IO) {
        val probe = TvRemote(target, identity())
        try {
            probe.connect()
            true
        } catch (e: NeedPairingException) {
            false
        } finally {
            probe.close()
        }
    }

    /** 這台電視以前連成功過。 */
    private fun pairedBefore(target: String) = prefs.getString("host", "") == target

    /** 進到配對頁時先檢查，已經配對過就不用再配一次。 */
    fun checkPaired() {
        val target = cleanHost() ?: return
        if (pairing != Pairing.Idle) return
        pairing = Pairing.Working
        pairingMessage = "檢查這支手機是否已經配對…"
        pairingJob = viewModelScope.launch {
            try {
                if (isPaired(target)) {
                    pairingDone("這支手機已經配對過，不用再配對")
                } else {
                    pairing = Pairing.Idle
                    pairingMessage = if (pairedBefore(target)) {
                        "電視已經不認得這支手機（之前的配對失效了），請重新配對一次"
                    } else {
                        "這台電視還不認得這支手機。每支手機、電腦、模擬器都要各自配對一次"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pairing = Pairing.Idle
                pairingMessage = "暫時無法檢查配對狀態：${e.message}"
            }
        }
    }

    // 舊的共用名稱配對失效時換一把名稱不重複的金鑰，免得又和別的裝置互相取代
    @Synchronized
    private fun renewIdentity() {
        File(getApplication<Application>().filesDir, "identity.p12").delete()
        identityCache = null
    }

    fun startPairing() {
        val target = cleanHost() ?: return
        cancelPairing()
        pairing = Pairing.Working
        pairingMessage = "連線到電視…"
        pairingJob = viewModelScope.launch {
            var session: TvPairing? = null
            try {
                if (isPaired(target)) {
                    pairingDone("這支手機已經配對過，不用再配對")
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    val connectedBefore = !prefs.getString("host", "").isNullOrEmpty()
                    if (connectedBefore && identity().usesSharedName) renewIdentity()
                    val s = TvPairing(target, identity())
                    session = s
                    s.start("tv 控制器 ${Build.MODEL}".take(40))
                }
                ensureActive()
                pairingSession = session
                pairing = Pairing.WaitingCode
                pairingMessage = "請看電視畫面，輸入上面顯示的 6 碼配對碼"
            } catch (e: CancellationException) {
                session?.close()
                throw e
            } catch (e: Exception) {
                pairing = Pairing.Idle
                pairingMessage = "${e.message}。請再按一次「開始配對」"
            }
        }
    }

    fun submitCode(code: String) {
        val session = pairingSession ?: return
        if (pairing != Pairing.WaitingCode) return
        pairing = Pairing.Working
        pairingMessage = "確認中…"
        pairingJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { session.finish(code) }
                pairingDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pairingSession = null
                pairing = Pairing.Idle
                pairingMessage = "${e.message}。請再按一次「開始配對」"
            }
        }
    }

    private fun pairingDone(text: String = "配對完成！") {
        pairingSession = null
        pairing = Pairing.Done
        pairingMessage = text
        // 配對好就記住這台電視，還沒按連線就離開也不用重找
        cleanHost()?.let { prefs.edit().putString("host", it).apply() }
    }

    fun cancelPairing() {
        pairingJob?.cancel()
        pairingSession?.let { s -> viewModelScope.launch(Dispatchers.IO) { s.close() } }
        pairingSession = null
        pairing = Pairing.Idle
        pairingMessage = ""
    }

    fun hostChanged(value: String) {
        if (value == host) return
        host = value
        screen = null
        screenVerified = false
        screenMessage = ""
        clearApps() // 換了電視，清單和圖示都不能沿用
        cancelPairing()
        stopSound()
        cancelSoundSetup()
        soundSetup = SoundSetup.Unknown // 換了電視要重新檢查
        soundSetupMessage = ""
        closeAdb()
    }

    // ---------- 前景／背景 ----------
    fun onForeground() {
        foreground = true
        foregroundState = true
        if (soundOn && soundSession == null && !askSoundInstall) startSoundSession()
        if (wantConnection && link == Link.Disconnected && !showWizard) connect() else autoSearch()
        restartLive()
    }

    fun onBackground() {
        foreground = false
        foregroundState = false
        liveJob?.cancel()
        soundSession?.stop() // 保留 soundOn，回到畫面再接上
        soundSession = null
        soundPlaying = false
        stopMacro() // 看不到也停不了的時候，不讓巨集繼續跑
    }

    override fun onCleared() {
        soundSession?.stop()
        discovery.stop()
        remote?.close()
        pairingSession?.close()
        adb?.close()
    }
}

private const val TV_AUDIO_APK = "tvaudio-debug.apk"
