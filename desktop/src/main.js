const invoke = window.__TAURI__ ? window.__TAURI__.core.invoke : null;
const listen = window.__TAURI__ ? window.__TAURI__.event.listen : null;

const $ = (id) => document.getElementById(id);

let payload = "";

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
    list.innerHTML = '<li class="empty">还没有设备</li>';
    return;
  }
  list.innerHTML = devices
    .map((d) => {
      const on = live.has(d.device_id);
      const who = on ? (live.size ? "刚刚活跃" : "") : "";
      return `<li class="${on ? "live" : ""}"><span class="pdot"></span>` +
        `<span class="dev-name">${escapeHtml(d.name || d.device_id)}</span>` +
        `<span class="dev-age">${who}</span></li>`;
    })
    .join("");
}

function escapeHtml(value) {
  return String(value).replace(/[&<>"']/g, (c) => (
    { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]
  ));
}

function renderFields(delivery) {
  const table = $("fields");
  const rows = (delivery && delivery.fields) || [];
  if (!rows.length) {
    table.hidden = true;
    table.innerHTML = "";
    $("typed-hint") && $("typed-hint").remove();
    return;
  }
  table.hidden = false;
  table.innerHTML = "<tbody>" + rows
    .map((r) => `<tr class="${r.key === "?" ? "fallback" : ""}"><th>${escapeHtml(r.label)}</th><td>${
      escapeHtml(r.value) || "—"}</td></tr>`)
    .join("") + "</tbody>";
  let hint = document.getElementById("typed-hint");
  if (!hint) {
    hint = document.createElement("div");
    hint.id = "typed-hint";
    hint.className = "typed-hint";
    table.after(hint);
  }
  hint.innerHTML = `实际打进窗口：<b>${escapeHtml(delivery.typed_text || "")}</b>`;
}

function renderLast(last, delivery) {
  $("last-code").textContent = last ? last.code : "—";
  $("last-src").textContent = last
    ? `原文 ${last.code}`
    : "";
  const route = $("route");
  if (!delivery) {
    route.innerHTML = "";
    renderFields(null);
    return;
  }
  const labels = { typed: "已打进焦点窗口", clipboard: "白名单拦截 · 已放剪贴板", disabled: "注入已关闭" };
  route.innerHTML = `<span class="tag ${delivery.route}">${labels[delivery.route] || delivery.route}</span>`
    + (delivery.focused ? ` <span class="src">前台 ${escapeHtml(delivery.focused)}</span>` : "");
  renderFields(delivery);
}

async function refresh() {
  if (!invoke) return;
  try {
    const st = await invoke("status");
    const online = st.online || [];
    setConn(online.length > 0, online.length ? `已就绪 · ${online.length} 台在线` : "等待手机连接");
    $("pcname").textContent = st.name;
    $("pcaddr").textContent = `${st.ip}:${st.port}`;
    renderDevices(st.device_list || [], online);
    renderLast(st.last, st.delivery);
    setMode(st.label_mode || "raw");
    if (document.activeElement !== $("f-key")) $("f-key").value = st.label_key || "";
    if (document.activeElement !== $("f-field")) $("f-field").value = st.label_field || "S";
    $("f-typing").checked = !!st.typing_enabled;
    $("f-enter").checked = !!st.enter_suffix;
    if (document.activeElement !== $("f-autostart")) {
      $("f-autostart").checked = !!st.autostart;
    }
    if (document.activeElement !== $("f-wl")) {
      $("f-wl").value = (st.focus_whitelist || []).join(", ");
    }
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
  await invoke("set_flags", {
    typing: $("f-typing").checked,
    enter: $("f-enter").checked,
  });
  refresh();
}

async function saveWhitelist() {
  if (!invoke) return;
  const rules = $("f-wl").value.split(/[,，\n]/).map((s) => s.trim()).filter(Boolean);
  await invoke("set_whitelist", { rules });
  const note = $("notice");
  note.textContent = rules.length
    ? `只在 ${rules.join(" / ")} 在前台时注入，其余进剪贴板。`
    : "白名单为空：任何前台窗口都会被打字。";
  note.classList.add("ok");
  refresh();
}

async function toggleAutostart() {
  if (!invoke) return;
  const want = $("f-autostart").checked;
  const res = await invoke("set_autostart", { enabled: want });
  const note = $("notice");
  note.classList.add("ok");
  note.textContent = res.ok
    ? (want ? "已写入开机启动（以 --tray 启动，只占托盘不弹窗）。" : "已取消开机启动。")
    : "写入开机启动失败。";
  refresh();
}

let mode = "raw";

function setMode(next) {
  mode = next;
  document.querySelectorAll("#mode-seg button").forEach((b) => {
    b.classList.toggle("on", b.dataset.mode === next);
  });
  $("field-row").hidden = next !== "field";
}

async function saveLabel() {
  if (!invoke) return;
  const res = await invoke("set_label", {
    mode,
    key: $("f-key").value,
    field: $("f-field").value,
  });
  setMode(res.label_mode);
  const note = $("label-note");
  note.textContent = res.label_mode === "raw"
    ? "当前「原样上报」：把扫到的原始内容打进窗口。"
    : res.label_mode === "plain"
      ? "当前「解出全文」：解密后的完整字段串打进窗口。"
      : `当前「只取字段」：只把 ${res.label_field} 的值打进窗口。`;
  refresh();
}

function bind() {
  document.querySelectorAll("#mode-seg button").forEach((b) => {
    b.addEventListener("click", () => setMode(b.dataset.mode));
  });
  $("save-label").addEventListener("click", saveLabel);
  $("f-typing").addEventListener("change", pushFlags);
  $("f-autostart").addEventListener("change", toggleAutostart);
  $("to-tray").addEventListener("click", () => invoke && invoke("hide_to_tray"));
  $("f-enter").addEventListener("change", pushFlags);
  $("save-wl").addEventListener("click", saveWhitelist);
  $("copy-payload").addEventListener("click", async () => {
    try {
      await navigator.clipboard.writeText(payload);
      $("copy-payload").textContent = "已复制";
      setTimeout(() => ($("copy-payload").textContent = "复制配对码"), 1500);
    } catch (err) {
      $("copy-payload").textContent = "复制失败，请用下方命令";
    }
  });
}

if (listen) {
  listen("scan", () => refresh());
}

bind();
loadPair();
refresh();
setInterval(refresh, 2000);
