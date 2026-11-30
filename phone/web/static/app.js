"use strict";
const $ = (id) => document.getElementById(id);
const STORE = "tvRemotePassword";
const LIVE_STORE = "tvRemoteLive"; // 使用者手動關掉自動更新時記住
let liveStarted = false; // 每次連上只自動啟動一次，失敗後不一直重試
let ws = null, password = "", authed = false, retryTimer = null, nextId = 1;
let agentOnline = false, state = { tv: false, running: null, macros: [] };
let editing = null;
let appList = null; // 電視上的 App，第一次編輯時向代理程式要
let shooting = false, liveTimer = null, refreshAgain = false;
const INTERVAL_STORE = "tvRemoteInterval";
const waiting = new Map(); // id -> {done, timer}

function log(message) {
  const line = document.createElement("div");
  line.textContent = `${new Date().toLocaleTimeString("zh-TW", { hour12: false })}  ${message}`;
  $("log").prepend(line);
  while ($("log").childElementCount > 30) $("log").lastChild.remove();
}

function connect() {
  clearTimeout(retryTimer);
  if (ws) { ws.onclose = null; ws.close(); }
  ws = new WebSocket(`${location.protocol === "https:" ? "wss" : "ws"}://${location.host}/ws`);
  ws.onopen = () => ws.send(JSON.stringify({ type: "auth", role: "phone", token: password }));
  ws.onmessage = (event) => handle(JSON.parse(event.data));
  ws.onclose = () => {
    authed = false;
    liveStarted = false; // 重新連上後再自動開始
    failWaiting("連線中斷");
    render();
    if (password) retryTimer = setTimeout(connect, 2000);
    else $("login").querySelector('button[type="submit"]').disabled = false;
  };
}

function handle(message) {
  if (message.type === "auth_ok") {
    authed = true;
    if ($("remember").checked) localStorage.setItem(STORE, password);
    $("login").hidden = true;
    $("app").hidden = false;
    $("password").value = "";
  } else if (message.type === "auth_failed") {
    logout(message.locked ? "錯誤次數太多，請 10 分鐘後再試" : "密碼錯誤");
  } else if (message.type === "agent") {
    agentOnline = message.online;
    if (!agentOnline) { state.tv = false; state.running = null; liveStarted = false; }
  } else if (message.type === "state") {
    agentOnline = true;
    state = message;
  } else if (message.type === "log") {
    log(message.message);
  } else if (message.type === "reply") {
    const job = waiting.get(message.id);
    if (job) {
      waiting.delete(message.id);
      clearTimeout(job.timer);
      job.done(message);
    }
  }
  render();
  autoStartLive();
}

function autoStartLive() {
  if (liveStarted || !(authed && agentOnline && state.tv) || document.hidden) return;
  liveStarted = true;
  if (localStorage.getItem(LIVE_STORE) === "off") return;
  $("live").checked = true;
  grab();
}

function failWaiting(reason) {
  for (const job of waiting.values()) {
    clearTimeout(job.timer);
    job.done({ ok: false, error: reason });
  }
  waiting.clear();
}

function command(action, extra = {}, timeout = 10000) {
  return new Promise((resolve) => {
    // 斷線時直接失敗，不排隊：晚到的按鍵可能按到錯的畫面
    if (!authed || ws.readyState !== WebSocket.OPEN) return resolve({ ok: false, error: "尚未連線" });
    const id = nextId++;
    const timer = setTimeout(() => {
      waiting.delete(id);
      resolve({ ok: false, error: "沒有回應" });
    }, timeout);
    waiting.set(id, { done: resolve, timer });
    ws.send(JSON.stringify({ type: "cmd", id, action, ...extra }));
  }).then((reply) => {
    if (!reply.ok) log(`⚠ ${reply.error}`);
    return reply;
  });
}

function render() {
  const ready = authed && agentOnline && state.tv;
  const busy = state.running !== null;
  $("status").textContent = !authed ? "連線中…（免費主機喚醒可能要一分鐘）"
    : !agentOnline ? "🔴 家裡的代理程式離線"
    : !state.tv ? "🟡 代理程式在線，電視未連線"
    : busy ? "🔵 巨集執行中" : "🟢 已連上電視";
  for (const button of $("remote").querySelectorAll("button")) button.disabled = !ready || busy;
  $("stop").disabled = !(authed && busy);
  $("grab").disabled = !(authed && agentOnline) || shooting;
  renderMacros(ready && !busy);
}

function renderMacros(canRun) {
  $("macros").replaceChildren(...state.macros.map((macro, index) => {
    const card = document.createElement("div");
    card.className = "macro" + (state.running === index ? " running" : "");
    const run = document.createElement("button");
    run.className = "run";
    run.disabled = !canRun || !(macro.steps || macro.app);
    const title = document.createElement("strong");
    title.textContent = `M${index + 1}　${macro.name}`;
    const detail = document.createElement("small");
    detail.textContent = (macro.steps || macro.app || "（尚未設定）") + (macro.repeat > 1 ? `　×${macro.repeat}` : "");
    run.append(title, detail);
    run.onclick = () => command("run", { slot: index });
    const edit = document.createElement("button");
    edit.textContent = "✎";
    edit.disabled = !(authed && agentOnline) || state.running !== null;
    edit.setAttribute("aria-label", `編輯 M${index + 1}`);
    edit.onclick = () => openEditor(index);
    card.append(run, edit);
    return card;
  }));
}

async function grab() {
  clearTimeout(liveTimer);
  if (shooting || !authed || !agentOnline) return;
  shooting = true;
  render();
  const reply = await command("shot", {}, 40000); // 第一次要連 ADB，比按鍵慢
  shooting = false;
  if (!authed) return; // 等待期間登出了
  if (reply.ok) {
    $("shot").src = `data:image/jpeg;base64,${reply.data.image}`;
    $("shot").hidden = false;
    $("shotHint").hidden = true;
    $("shotTime").textContent = new Date().toLocaleTimeString("zh-TW", { hour12: false });
    if (refreshAgain) { refreshAgain = false; liveTimer = setTimeout(grab, 100); }
    else scheduleLive();
  } else {
    refreshAgain = false;
    $("live").checked = false; // 失敗就停下來，不要一直重試
    $("shotHint").textContent = reply.error;
    $("shotHint").hidden = false;
  }
  render();
}

function scheduleLive() {
  clearTimeout(liveTimer);
  // 上一張收到後才開始計時，慢的網路不會堆積
  if ($("live").checked && !document.hidden) liveTimer = setTimeout(grab, Number($("interval").value) * 1000);
}

function clearScreen() {
  clearTimeout(liveTimer);
  $("live").checked = false;
  $("shot").removeAttribute("src");
  $("shot").hidden = true;
  $("shotHint").textContent = "按「抓畫面」查看電視目前的畫面";
  $("shotHint").hidden = false;
  $("shotTime").textContent = "";
}

$("grab").onclick = grab;
const savedInterval = localStorage.getItem(INTERVAL_STORE);
$("interval").value = [...$("interval").options].some((o) => o.value === savedInterval) ? savedInterval : "1.5";
$("interval").onchange = () => {
  localStorage.setItem(INTERVAL_STORE, $("interval").value);
  if (!shooting) scheduleLive(); // 立刻用新的秒數重新計時
};
$("live").onchange = () => {
  localStorage.setItem(LIVE_STORE, $("live").checked ? "on" : "off");
  if ($("live").checked) grab();
  else clearTimeout(liveTimer);
};

function openEditor(index) {
  const macro = state.macros[index];
  editing = index;
  $("editTitle").textContent = `編輯 M${index + 1}`;
  $("mName").value = macro.name;
  $("mSteps").value = macro.steps;
  $("mApp").value = macro.app;
  $("mRepeat").value = macro.repeat;
  $("mGap").value = macro.gap;
  $("editError").textContent = "";
  $("editor").showModal();
  loadAppList();
}

function fillAppList() {
  const select = $("openApp");
  while (select.options.length > 1) select.remove(1);
  for (const name of appList || []) select.add(new Option(name, name));
}

async function loadAppList() {
  if (appList) return fillAppList();
  $("openApp").options[0].textContent = "讀取 App 清單中…";
  const reply = await command("apps", {}, 40000);
  if (reply.ok) appList = reply.data.apps;
  $("openApp").options[0].textContent = reply.ok
    ? "＋ 選擇要開啟的 App…" : "讀不到清單（需開啟網路偵錯），可自己輸入 open:套件名稱";
  fillAppList();
}

$("openApp").onchange = () => {
  const name = $("openApp").value;
  if (name) $("mSteps").value = `${$("mSteps").value.trim()} open:${name} wait:8`.trim();
  $("openApp").value = "";
};

for (const [label, token] of [["▲", "up"], ["▼", "down"], ["◀", "left"], ["▶", "right"], ["OK", "enter"],
  ["返回", "back"], ["首頁", "home"], ["等1秒", "wait:1"], ["等5秒", "wait:5"], ["⌫", null]]) {
  const chip = document.createElement("button");
  chip.type = "button";
  chip.textContent = label;
  chip.onclick = () => {
    const parts = $("mSteps").value.trim().split(/\s+/).filter(Boolean);
    if (token) parts.push(token); else parts.pop();
    $("mSteps").value = parts.join(" ");
  };
  $("chips").append(chip);
}

$("editForm").addEventListener("submit", async (event) => {
  event.preventDefault();
  const macro = {
    name: $("mName").value, steps: $("mSteps").value.replace(/\n/g, " "), app: $("mApp").value.trim(),
    repeat: Number($("mRepeat").value || 1), gap: Number($("mGap").value || 1),
  };
  const reply = await command("save", { slot: editing, macro });
  if (reply.ok) $("editor").close();
  else $("editError").textContent = reply.error;
});
$("cancelEdit").onclick = () => $("editor").close();
$("stop").onclick = () => command("stop");

function flash(button, className) {
  clearTimeout(button.flashTimer);
  button.classList.remove("sent", "failed");
  if (className) {
    button.classList.add(className);
    button.flashTimer = setTimeout(() => button.classList.remove(className), 700);
  }
}

// 按鍵後提早抓下一張，讓人很快看到電視的反應
function refreshSoon() {
  if (shooting) { refreshAgain = true; return; } // 抓到一半才按的鍵，抓完要再補一張
  clearTimeout(liveTimer);
  if (!$("shot").hidden) liveTimer = setTimeout(grab, 300);
}

for (const button of document.querySelectorAll("[data-key]")) {
  button.addEventListener("click", async () => {
    navigator.vibrate?.(15);
    flash(button, "sent"); // 按下立刻變色；送不出去再改成紅色
    const reply = await command("key", { key: button.dataset.key });
    if (reply.ok) refreshSoon();
    else flash(button, "failed");
  });
}

$("textForm").addEventListener("submit", async (event) => {
  event.preventDefault();
  const value = $("text").value;
  if (value && (await command("text", { value })).ok) $("text").value = "";
});

function showPassword(visible) {
  $("password").type = visible ? "text" : "password";
  $("togglePassword").textContent = visible ? "🙈 隱藏" : "👁 顯示";
  $("togglePassword").setAttribute("aria-pressed", String(visible));
}
$("togglePassword").onclick = () => showPassword($("password").type === "password");

$("login").addEventListener("submit", (event) => {
  event.preventDefault();
  showPassword(false); // 送出後蓋回去，免得下次登入畫面直接露出來
  password = $("password").value;
  $("loginError").textContent = "連線中…";
  $("login").querySelector('button[type="submit"]').disabled = true;
  connect();
});

function logout(reason = "") {
  password = "";
  authed = false;
  localStorage.removeItem(STORE);
  clearTimeout(retryTimer);
  if (ws) { ws.onclose = null; ws.close(); }
  failWaiting("已登出");
  liveStarted = false;
  appList = null;
  clearScreen();
  if ($("editor").open) $("editor").close();
  $("app").hidden = true;
  $("login").hidden = false;
  showPassword(false);
  $("login").querySelector('button[type="submit"]').disabled = false;
  $("loginError").textContent = reason;
}
$("logout").onclick = () => logout();

// 手機從背景切回來時，舊連線常常已經失效
document.addEventListener("visibilitychange", () => {
  if (document.hidden) clearTimeout(liveTimer); // 螢幕關掉時不抓圖
  else scheduleLive();
  if (!document.hidden && password && (!ws || ws.readyState > WebSocket.OPEN)) connect();
});

password = localStorage.getItem(STORE) || "";
if (password) {
  $("remember").checked = true;
  $("loginError").textContent = "連線中…";
  connect();
}
