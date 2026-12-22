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

function renderLast(last, delivery) {
  $("last-code").textContent = last ? last.code : "—";
  $("last-src").textContent = last
    ? `来源 ${last.src} · 设备 ${last.device}${delivery && delivery.focused ? " · 前台 " + delivery.focused : ""}`
    : "";
  const route = $("route");
  if (!delivery) {
    route.innerHTML = "";
    return;
  }
  const labels = { typed: "已打进焦点窗口", clipboard: "白名单拦截 · 已放剪贴板", disabled: "注入已关闭" };
  route.innerHTML = `<span class="tag ${delivery.route}">${labels[delivery.route] || delivery.route}</span>`;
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
    $("f-typing").checked = !!st.typing_enabled;
    $("f-enter").checked = !!st.enter_suffix;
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

function bind() {
  $("f-typing").addEventListener("change", pushFlags);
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
