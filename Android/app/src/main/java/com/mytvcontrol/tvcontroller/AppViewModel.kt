package com.mytvcontrol.tvcontroller

import android.app.Application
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
const val WIZARD_PAIR_STEP = 2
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
            var created: TvRemote? = null
            try {
                withContext(Dispatchers.IO) {
                    lateinit var client: TvRemote
                    client = TvRemote(target, identity(), onClosed = { reason ->
                        main.post { lost(client, reason) }
                    })
                    created = client
                    client.connect()
                }
                ensureActive()
                remote = created
                link = Link.Connected
                prefs.edit().putString("host", target).apply()
                say("已連線")
                // 沒有手動關掉的話，連上就開始自動更新畫面
                if (prefs.getBoolean("live", true)) setLiveEnabled(true) else grab()
            } catch (e: CancellationException) {
                created?.close()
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
        stopScan()
        cancelPairing()
        showWizard = false
        prefs.edit().putBoolean("wizard_done", true).apply()
        closeAdb()
        if (connectNow) connect()
    }

    fun scan() {
        stopScan()
        found.clear()
        scanning = true
        discovery.start(
            onFound = { tv ->
                main.post {
                    if (found.none { it.ip == tv.ip }) found.add(tv)
                    if (host.isBlank()) host = tv.ip
                }
            },
            onError = { text -> main.post { scanning = false; say(text) } },
        )
        scanJob = viewModelScope.launch {
            delay(10_000)
            stopScan()
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        discovery.stop()
        scanning = false
    }

    fun startPairing() {
        val target = cleanHost() ?: return
        cancelPairing()
        pairing = Pairing.Working
        pairingMessage = "連線到電視…"
        pairingJob = viewModelScope.launch {
            var session: TvPairing? = null
            try {
                val alreadyPaired = withContext(Dispatchers.IO) {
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
                if (alreadyPaired) {
                    pairingDone()
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    val s = TvPairing(target, identity())
                    session = s
                    s.start()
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

    private fun pairingDone() {
        pairingSession = null
        pairing = Pairing.Done
        pairingMessage = "配對完成！"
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
        closeAdb()
    }

    // ---------- 前景／背景 ----------
    fun onForeground() {
        foreground = true
        foregroundState = true
        if (wantConnection && link == Link.Disconnected && !showWizard) connect()
        restartLive()
    }

    fun onBackground() {
        foreground = false
        foregroundState = false
        liveJob?.cancel()
        stopMacro() // 看不到也停不了的時候，不讓巨集繼續跑
    }

    override fun onCleared() {
        discovery.stop()
        remote?.close()
        pairingSession?.close()
        adb?.close()
    }
}
