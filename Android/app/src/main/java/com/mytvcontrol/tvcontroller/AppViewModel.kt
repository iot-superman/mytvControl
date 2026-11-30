package com.mytvcontrol.tvcontroller

import android.app.Application
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
private const val LIVE_PAUSE_MS = 1_500L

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
    var screenVerified by mutableStateOf(false)
        private set
    val apps = mutableStateListOf<String>()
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
                grab()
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
        apps.clear()
        closeAdb()
        message = ""
    }

    fun sendKey(name: String) {
        val client = remote ?: return
        // 限制排隊數量，連按時電視才不會事後一直跑
        if (running != null || pendingKeys >= MAX_PENDING_KEYS) return
        pendingKeys++
        viewModelScope.launch {
            try {
                withContext(keyThread) { client.key(name) }
            } catch (e: TvException) {
                say(e.message.orEmpty())
            } finally {
                pendingKeys--
            }
        }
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

    fun setLiveEnabled(enabled: Boolean) {
        live = enabled
        restartLive()
    }

    private fun restartLive() {
        liveJob?.cancel()
        if (!live || !foreground) return
        liveJob = viewModelScope.launch {
            while (isActive && live) {
                if (!grabOnce()) {
                    live = false // 失敗就停下來，不要一直重試
                    break
                }
                delay(LIVE_PAUSE_MS)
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
            } catch (e: Exception) {
                say(e.message ?: "讀不到 App 清單")
            } finally {
                loadingApps = false
            }
        }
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
        cancelPairing()
        closeAdb()
    }

    // ---------- 前景／背景 ----------
    fun onForeground() {
        foreground = true
        if (wantConnection && link == Link.Disconnected && !showWizard) connect()
        restartLive()
    }

    fun onBackground() {
        foreground = false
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
