"use strict";
const $ = id => document.getElementById(id);
let state = null;
let toastTimer = null;
let busy = false;

function toast(msg) {
  const t = $("toast");
  t.textContent = msg;
  t.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.add("hidden"), 2400);
}

async function api(path, body) {
  const res = await fetch(path, body ? {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body)
  } : { cache: "no-store" });
  let data = null;
  try {
    data = await res.json();
  } catch (e) {
    throw new Error("HTTP " + res.status);
  }
  if (data && data.ok === false) {
    throw new Error(data.error || "failed");
  }
  return data;
}

function fmtTime(ms) {
  if (!ms) return "—";
  const d = new Date(ms);
  return d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
}

function esc(s) {
  return String(s == null ? "" : s).replace(/[&<>"']/g, c => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
  }[c]));
}

function copyText(text, okMsg) {
  const done = () => toast(okMsg || "copied");
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(done).catch(() => fallbackCopy(text, done));
  } else {
    fallbackCopy(text, done);
  }
}

function fallbackCopy(text, done) {
  const ta = document.createElement("textarea");
  ta.value = text;
  ta.style.position = "fixed";
  ta.style.opacity = "0";
  document.body.appendChild(ta);
  ta.select();
  try { document.execCommand("copy"); done(); } catch (e) { toast("copy failed"); }
  document.body.removeChild(ta);
}

function renderAddrList(el, list, label) {
  el.innerHTML = "";
  (list || []).forEach(url => {
    const a = document.createElement("button");
    a.type = "button";
    a.className = "addr";
    a.title = "Tap to copy";
    const text = document.createElement("span");
    text.textContent = url;
    const ico = document.createElement("span");
    ico.className = "copy-ico";
    ico.textContent = "⧉";
    a.appendChild(text);
    a.appendChild(ico);
    a.addEventListener("click", () => copyText(url, (label || "address") + " copied"));
    el.appendChild(a);
  });
  if (!list || !list.length) {
    const span = document.createElement("span");
    span.className = "muted";
    span.textContent = "—";
    el.appendChild(span);
  }
}

function appRow(a) {
  const up = !!a.reachable;
  const meta = [a.port ? ("127.0.0.1:" + a.port) : ""].filter(Boolean).join(" • ");
  const tags = [];
  if (a.self) tags.push('<span class="badge accent">This app</span>');
  if (a.app === "main") tags.push('<span class="badge accent">Hub</span>');
  const counts = up
    ? '<div class="app-count">' + Number(a.logged_in_accounts || 0) +
      ' <small>accounts</small></div>' +
      '<div class="app-meta">' + Number(a.used_accounts || 0) + " used</div>"
    : "";
  return '<div class="app-row ' + (up ? "up" : "down") + (a.self ? " self" : "") + '">' +
    '<span class="light"></span>' +
    '<div class="app-main">' +
      '<div class="app-name">' + esc(a.label || a.app) + tags.join("") + "</div>" +
      '<div class="app-meta">' + esc(meta) + "</div>" +
    "</div>" +
    '<div class="app-counts">' + counts +
      '<div class="app-state">' + (up ? "Active" : "Offline") + "</div>" +
    "</div>" +
  "</div>";
}

function render(s) {
  state = s;
  const running = !!s.server_running;
  const enabled = !!s.mcp_enabled;

  $("version").textContent = s.version || "";
  $("appTag").textContent = (s.app || "main") + (s.hub ? " · hub" : " · clone");
  $("port").textContent = String(s.port || 9010);

  const pill = $("serverPill");
  pill.classList.toggle("on", running);
  pill.classList.toggle("off", !running);
  $("headerStatus").textContent = running ? "Server online" : (enabled ? "Starting…" : "Server offline");

  if (document.activeElement !== $("mcpEnabled")) {
    $("mcpEnabled").checked = enabled;
  }

  const st = $("mcpStatus");
  if (running) {
    st.textContent = "Running";
    st.className = "badge ok";
  } else if (enabled) {
    st.textContent = s.last_error ? "Error" : "Starting…";
    st.className = "badge warn";
  } else {
    st.textContent = "Stopped";
    st.className = "badge bad";
  }

  renderAddrList($("mcpAddr"), s.mcp_addresses, "MCP endpoint");
  renderAddrList($("panelAddr"), s.panel_addresses, "panel address");

  const err = $("lastError");
  if (s.last_error) {
    err.textContent = s.last_error;
    err.classList.remove("hidden");
  } else {
    err.classList.add("hidden");
  }

  if (document.activeElement !== $("token")) {
    $("token").value = s.token || "";
  }

  if (!skillDirty) {
    $("skillText").value = s.skill_text || "";
  }
  if (document.activeElement !== $("skillEnabled")) {
    $("skillEnabled").checked = !!s.skill_enabled;
  }
  const hasSkill = !!s.skill_text;
  const skillOn = !!s.skill_enabled;
  const sb = $("skillBadge");
  if (skillOn && hasSkill) {
    sb.textContent = "Injecting (" + (s.skill_length || 0) + " chars)";
    sb.className = "badge ok";
  } else if (hasSkill) {
    sb.textContent = "Saved, injection off";
    sb.className = "badge warn";
  } else if (skillOn) {
    sb.textContent = "Injection on, no file";
    sb.className = "badge warn";
  } else {
    sb.textContent = "Disabled";
    sb.className = "badge";
  }

  const c = s.clients || {};
  $("cliCount").textContent = c.mcp_requests || 0;
  $("cliIp").textContent = c.last_client_ip || "—";
  $("cliTime").textContent = fmtTime(c.last_client_time);

  const apps = s.apps || [];
  const upCount = apps.filter(a => a.reachable).length;
  $("appsList").innerHTML = apps.map(appRow).join("");
  $("appsOnline").textContent = upCount + " / " + apps.length + " online";
  $("appsOnline").className = "badge " + (upCount === apps.length ? "ok" : "warn");
}

async function load(silent) {
  if (busy) return;
  busy = true;
  try {
    render(await api("/api/settings"));
  } catch (e) {
    if (!silent) toast("load failed: " + e.message);
    const pill = $("serverPill");
    pill.classList.remove("on");
    pill.classList.add("off");
    $("headerStatus").textContent = "Unreachable";
  } finally {
    busy = false;
  }
}

// MCP server toggle
$("mcpEnabled").addEventListener("change", async ev => {
  const on = ev.target.checked;
  ev.target.disabled = true;
  try {
    const s = await api("/api/settings/mcp", { enabled: on });
    render(s);
    toast(on ? "MCP server enabled" : "MCP server disabled");
    if (!on) {
      // The server stops itself; reload once so the page returns when it is back.
      setTimeout(() => location.reload(), 1600);
    }
  } catch (e) {
    ev.target.checked = !on;
    toast(e.message);
  } finally {
    ev.target.disabled = false;
  }
});

// Token controls
$("tokenShow").addEventListener("click", () => {
  const f = $("token");
  const show = f.type === "password";
  f.type = show ? "text" : "password";
  $("tokenShow").textContent = show ? "Hide" : "Show";
});

$("tokenCopy").addEventListener("click", () => {
  copyText($("token").value, "token copied");
});

$("tokenRegen").addEventListener("click", async () => {
  if (!confirm("Regenerate token? The old token stops working.")) return;
  try {
    const s = await api("/api/settings/mcp/regenerate", {});
    render(s);
    toast("new token generated");
  } catch (e) {
    toast(e.message);
  }
});

let skillDirty = false;
$("skillText").addEventListener("input", () => { skillDirty = true; });
$("skillChoose").addEventListener("click", () => $("skillFile").click());
$("skillFile").addEventListener("change", ev => {
  const f = ev.target.files && ev.target.files[0];
  if (!f) return;
  const reader = new FileReader();
  reader.onload = () => {
    $("skillText").value = String(reader.result || "");
    skillDirty = false;
    toast("loaded " + f.name + " — press Save & inject");
  };
  reader.onerror = () => toast("could not read file");
  reader.readAsText(f);
  ev.target.value = "";
});
$("skillEnabled").addEventListener("change", async ev => {
  const on = ev.target.checked;
  ev.target.disabled = true;
  try {
    const body = { enabled: on };
    if (skillDirty) body.text = $("skillText").value;
    const s = await api("/api/settings/mcp/skill", body);
    skillDirty = false;
    render(s);
    toast(on ? "skill injection enabled" : "skill injection disabled");
  } catch (e) {
    ev.target.checked = !on;
    toast(e.message);
  } finally {
    ev.target.disabled = false;
  }
});
$("skillSave").addEventListener("click", async () => {
  try {
    const s = await api("/api/settings/mcp/skill", {
      text: $("skillText").value,
      enabled: true
    });
    skillDirty = false;
    render(s);
    toast("skill saved and injection enabled");
  } catch (e) {
    toast(e.message);
  }
});
$("skillDelete").addEventListener("click", async () => {
  if (!confirm("Delete uploaded skill.md and turn injection off?")) return;
  try {
    const s = await api("/api/settings/mcp/skill/delete", {});
    skillDirty = false;
    $("skillText").value = "";
    render(s);
    toast("skill deleted");
  } catch (e) {
    toast(e.message);
  }
});

load(false);
setInterval(() => load(true), 5000);
