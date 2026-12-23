const invoke = window.__TAURI__ ? window.__TAURI__.core.invoke : null;
const listen = window.__TAURI__ ? window.__TAURI__.event.listen : null;

const $ = (id) => document.getElementById(id);
const esc = (v) => String(v).replace(/[&<>"']/g, (c) => (
  { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]
));

let payload = "";
let pendingUnpair = null;

const ROUTES = {
  typed: ["已打进窗口", "typed"],
  clipboard: ["白名单拦截 · 已放剪贴板", "clipboard"],
  disabled: ["注入已关闭", "disabled"],
};

function setConn(online, text) {
  const el = $("conn");
  el.classList.toggle("on", online === true);
  el.classList.toggle("off", online === false);
  $("conn-text").textContent = text;
}

function renderDevices(devices, online) {
  const list = $("devices");
  const live = new Set((online || []).map((d) => d.device_id));
  if (!devices.length) {
    pendingUnpair = null;
    list.innerHTML = '<li class="empty">还没有配对设备</li>';
    return;
  }
  list.innerHTML = devices.map((d) => {
    const on = live.has(d.device_id);
    const id = esc(d.device_id);
    const action = pendingUnpair === d.device_id
      ? `<button class="unpair yes" data-id="${id}">确认解绑</button><button class="unpair no" data-id="${id}">取消</button>`
      : `<button class="unpair ask" data-id="${id}">解绑</button>`;
    return `<li class="${on ? "live" : ""}"><span class="pdot"></span>`
      + `<span class="dev-name">${esc(d.name || d.device_id)}</span>`
      + `<span class="dev-age">${on ? "刚刚活跃" : ""}</span>${action}</li>`;
  }).join("");
}

function renderLast(last, delivery) {
  $("last-code").textContent = last ? last.code : "—";
  const route = $("route");
  const table = $("fields");
  if (!delivery) {
    route.innerHTML = "";
    table.hidden = true;
    table.innerHTML = "";
    return;
  }
  const [label, cls] = ROUTES[delivery.route] || [delivery.route, "disabled"];
  const typed = delivery.typed_text || "";
  route.innerHTML = `<span class="tag ${cls}">${esc(label)}</span>`
    + (typed && typed !== last.code ? `打进「${esc(typed)}」` : "");
  const rows = delivery.fields || [];
  if (!rows.length) {
    table.hidden = true;
    table.innerHTML = "";
    return;
  }
  table.hidden = false;
  table.innerHTML = "<tbody>" + rows.map((r) =>
    `<tr class="${r.key === "?" ? "fallback" : ""}"><th>${esc(r.label)}</th><td>${
      esc(r.value) || "—"}</td></tr>`).join("") + "</tbody>";
}

async function refresh() {
  if (!invoke) return;
  try {
    const st = await invoke("status");
    const online = st.online || [];
    setConn(online.length > 0, online.length ? `${online.length} 台在线` : "等待手机连接");
    $("pcname").textContent = st.name;
    $("pcaddr").textContent = `${st.ip}:${st.port}`;
    renderDevices(st.device_list || [], online);
    renderLast(st.last, st.delivery);
    $("f-typing").checked = !!st.typing_enabled;
    $("f-enter").checked = !!st.enter_suffix;
    if (document.activeElement !== $("f-autostart")) $("f-autostart").checked = !!st.autostart;
    if (document.activeElement !== $("f-wl")) $("f-wl").value = (st.focus_whitelist || []).join(", ");
  } catch (err) {
    setConn(false, "桌面服务异常");
  }
}

async function loadPair() {
  if (!invoke) return;
  try {
    const data = await invoke("pair_payload");
    payload = data.payload;
    $("qr").innerHTML = data.svg || '<div class="qr-empty">生成失败</div>';
  } catch (err) {
    $("qr").innerHTML = '<div class="qr-empty">生成失败</div>';
  }
}

async function pushFlags() {
  if (!invoke) return;
  await invoke("set_flags", { typing: $("f-typing").checked, enter: $("f-enter").checked });
  refresh();
}

async function saveWhitelist() {
  if (!invoke) return;
  const rules = $("f-wl").value.split(/[,，\n]/).map((s) => s.trim()).filter(Boolean);
  await invoke("set_whitelist", { rules });
  refresh();
}

async function toggleAutostart() {
  if (!invoke) return;
  await invoke("set_autostart", { enabled: $("f-autostart").checked });
  refresh();
}

async function unpairDevice(deviceId) {
  if (!invoke) return;
  await invoke("unpair", { deviceId });
  pendingUnpair = null;
  refresh();
}

function bind() {
  $("f-typing").addEventListener("change", pushFlags);
  $("f-enter").addEventListener("change", pushFlags);
  $("f-autostart").addEventListener("change", toggleAutostart);
  $("f-wl").addEventListener("change", saveWhitelist);
  $("f-wl").addEventListener("keydown", (e) => { if (e.key === "Enter") $("f-wl").blur(); });
  $("to-tray").addEventListener("click", () => invoke && invoke("hide_to_tray"));
  $("copy-payload").addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(payload);
      $("copy-payload").textContent = "已复制";
      setTimeout(() => ($("copy-payload").textContent = "复制配对码"), 1400);
    } catch (err) {
      $("copy-payload").textContent = "复制失败";
    }
  });
  $("devices").addEventListener("click", (event) => {
    const button = event.target.closest("button.unpair");
    if (!button) return;
    if (button.classList.contains("ask")) pendingUnpair = button.dataset.id;
    else if (button.classList.contains("yes")) { unpairDevice(button.dataset.id); return; }
    else pendingUnpair = null;
    refresh();
  });
}

if (listen) listen("scan", () => refresh());

bind();
loadPair();
refresh();
setInterval(refresh, 2000);
