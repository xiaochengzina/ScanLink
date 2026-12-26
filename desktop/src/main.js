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
    + (typed && typed !== last.code ? `打进「${esc(typed)}」` : "")
    + (delivery.parse_rule ? ` · ${esc(delivery.parse_rule)}` : "");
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

function renderParse(st) {
  const off = !st.parse_enabled;
  if (document.activeElement !== $("f-parse")) $("f-parse").checked = !!st.parse_enabled;
  // 缺省视为开:和 Rust 侧 defaults() 的 parse_uppercase = true 对齐
  if (document.activeElement !== $("f-upper")) $("f-upper").checked = st.parse_uppercase !== false;
  // 总开关关着,页面上其余控件一律禁用:改了也不生效,摆在那里只会误导
  $("f-upper").disabled = off;
  $("p-code").disabled = off;
  if (off) $("p-out").textContent = "";
  const rules = st.parse_rules || [];
  const state = st.parse_rule_state || {};
  $("rule-count").textContent = rules.length;
  $("rule-list").innerHTML = rules.length
    ? rules
        .map((r) => {
          // 缺省视为开:规则名没进过配置时就是开着的
          const on = state[r.name] !== false;
          return (
            `<li><span class="r-name">${esc(r.name)}</span>`
            + `<span class="r-pat"><code>${esc(r.pattern)}</code> → <code>${esc(r.replacement)}</code></span>`
            + `<span class="sw mini"><input type="checkbox" data-rule="${esc(r.name)}"${
              on ? " checked" : ""
            }${off ? " disabled" : ""} /><i></i></span></li>`
          );
        })
        .join("")
    : '<li class="none">还没有内置规则</li>';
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
    renderParse(st);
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

/// 主开关和每条规则的小开关一次全送:服务端只认规则表里存在的名字。
async function pushParse() {
  if (!invoke) return;
  const rules = [...document.querySelectorAll("#rule-list input[data-rule]")].map((el) => ({
    name: el.dataset.rule,
    enabled: el.checked,
  }));
  await invoke("set_parse", {
    enabled: $("f-parse").checked,
    rules,
    uppercase: $("f-upper").checked,
  });
  refresh();
}

/// 试算框走 parse_preview:它不看开关,也不投递任何东西,所以开关关着也能验规则。
async function preview() {
  const out = $("p-out");
  const code = $("p-code").value;
  if (!code) {
    out.textContent = "";
    return;
  }
  if (!invoke) return;
  try {
    const r = await invoke("parse_preview", { code });
    const head = r.rule ? r.rule : "没有规则命中";
    out.textContent = r.changed ? `${head} · 打进「${r.output}」` : `${head} · 原样打出`;
  } catch (err) {
    out.textContent = "试算失败";
  }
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

/// 一次只显示一页;三块都在 DOM 里,refresh 不用知道当前在哪页
function showPage(name) {
  for (const b of document.querySelectorAll(".tab")) b.classList.toggle("active", b.dataset.page === name);
  for (const p of document.querySelectorAll(".page")) p.classList.toggle("hidden", p.id !== "page-" + name);
}

function bind() {
  $("tabs").addEventListener("click", (event) => {
    const button = event.target.closest(".tab");
    if (button) showPage(button.dataset.page);
  });
  $("f-typing").addEventListener("change", pushFlags);
  $("f-enter").addEventListener("change", pushFlags);
  $("f-parse").addEventListener("change", pushParse);
  $("f-upper").addEventListener("change", pushParse);
  $("rule-list").addEventListener("change", (event) => {
    if (event.target.closest("input[data-rule]")) pushParse();
  });
  $("p-code").addEventListener("input", preview);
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
