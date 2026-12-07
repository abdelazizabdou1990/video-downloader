const $ = (s) => document.querySelector(s);
const state = { folder: "", askEach: localStorage.getItem("askEach") === "1", isLocal: false, query: "", count: 20, current: null, polling: null };
const mine = new Set(JSON.parse(localStorage.getItem("myJobs") || "[]"));
const saved = new Set(JSON.parse(localStorage.getItem("savedJobs") || "[]"));
const persist = () => {
  localStorage.setItem("myJobs", JSON.stringify([...mine]));
  localStorage.setItem("savedJobs", JSON.stringify([...saved]));
};

// ------------------------------------------------------------ helpers
const isUrl = (s) => /^(https?:\/\/|www\.)\S+$/i.test(s.trim()) || /^(youtu\.be|vm\.tiktok\.com|vt\.tiktok\.com|(m\.)?youtube\.com|(www\.)?tiktok\.com)\//i.test(s.trim());
const fmtDur = (s) => {
  if (!s && s !== 0) return "";
  s = Math.round(s);
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), x = s % 60;
  return (h ? h + ":" + String(m).padStart(2, "0") : m) + ":" + String(x).padStart(2, "0");
};
const fmtNum = (n) => (n == null ? "" : n >= 1e6 ? (n / 1e6).toFixed(1) + " مليون" : n >= 1e3 ? Math.round(n / 1e3) + " ألف" : String(n));
const fmtSize = (b) => (!b ? "" : b > 1 << 30 ? (b / (1 << 30)).toFixed(2) + " GB" : (b / (1 << 20)).toFixed(1) + " MB");
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

function toast(msg, ms = 3000) {
  const t = $("#toast");
  t.textContent = msg;
  t.hidden = false;
  clearTimeout(t._h);
  t._h = setTimeout(() => (t.hidden = true), ms);
}

async function api(path, opts) {
  let r;
  try {
    r = await fetch(path, opts);
  } catch {
    throw new Error("البرنامج متوقف على الكمبيوتر. شغّل ملف «تشغيل البرنامج.bat» واترك نافذته السوداء مفتوحة، ثم أعد المحاولة.");
  }
  const data = await r.json().catch(() => ({}));
  if (!r.ok || data.error) throw new Error(data.error || "حدث خطأ غير متوقع");
  return data;
}

function showStatus(html, isErr = false) {
  const s = $("#status");
  s.hidden = !html;
  s.className = "status" + (isErr ? " error" : "");
  s.innerHTML = html || "";
}
const loading = (msg) => showStatus(`<div class="spinner"></div>${esc(msg)}`);

// ------------------------------------------------------------ search / link
async function go(text) {
  text = (text ?? $("#q").value).trim();
  if (!text) return $("#q").focus();
  $("#q").value = text;
  $("#btnMore").hidden = true;
  if (isUrl(text)) {
    let url = text.startsWith("www.") || !/^https?:/i.test(text) ? "https://" + text.replace(/^https?:\/\//i, "") : text;
    $("#results").innerHTML = "";
    loading("جارٍ قراءة معلومات الفيديو…");
    try {
      const info = await api("/api/info?url=" + encodeURIComponent(url));
      showStatus("");
      renderResults([info]);
      openModal(info);
    } catch (e) {
      showStatus("❌ " + esc(e.message), true);
    }
  } else {
    state.query = text;
    state.count = 20;
    await search();
  }
}

async function search() {
  loading("جارٍ البحث عن «" + state.query + "»…");
  if (state.count === 20) $("#results").innerHTML = "";
  try {
    const { results } = await api(`/api/search?q=${encodeURIComponent(state.query)}&n=${state.count}`);
    showStatus(results.length ? "" : "لم يتم العثور على نتائج.");
    renderResults(results);
    $("#btnMore").hidden = results.length < state.count || state.count >= 50;
  } catch (e) {
    showStatus("❌ " + esc(e.message), true);
  }
}

function renderResults(items) {
  const grid = $("#results");
  grid.innerHTML = "";
  for (const it of items) {
    const card = document.createElement("article");
    card.className = "card";
    const meta = [it.uploader, it.views ? fmtNum(it.views) + " مشاهدة" : "", it.site && it.site !== "Youtube" ? it.site : ""].filter(Boolean).join(" • ");
    card.innerHTML = `
      <div class="thumb">
        ${it.thumbnail ? `<img loading="lazy" src="${esc(it.thumbnail)}" alt="" referrerpolicy="no-referrer">` : ""}
        ${it.duration ? `<span class="dur">${fmtDur(it.duration)}</span>` : ""}
        <span class="play">▶</span>
      </div>
      <div class="card-body">
        <h3 title="${esc(it.title)}">${esc(it.title)}</h3>
        <div class="meta">${esc(meta)}</div>
        <div class="card-actions">
          <button class="ghost" data-a="preview">▶ معاينة</button>
          <button class="primary" data-a="video">🎬 فيديو</button>
          <button class="primary alt" data-a="audio">🎵 MP3</button>
        </div>
      </div>`;
    card.querySelector(".thumb").onclick = () => openModal(it);
    card.querySelector('[data-a="preview"]').onclick = () => openModal(it);
    card.querySelector('[data-a="video"]').onclick = () => startDownload(it, "video", "best");
    card.querySelector('[data-a="audio"]').onclick = () => startDownload(it, "audio");
    grid.appendChild(card);
  }
}

// ------------------------------------------------------------ preview modal
function openModal(it) {
  state.current = it;
  const p = $("#player");
  const vertical = it.site && /tiktok/i.test(it.site);
  p.className = "player" + (vertical ? " tall" : "");
  stopClipWatch();
  state.yt = null;
  const ytId = !state.android && it.site && /youtube/i.test(it.site) && it.id;
  if (state.android) {
    // داخل التطبيق: يوتيوب يمنع المشغّل المضمّن، فنشغّل رابطًا مباشرًا في مشغّل فيديو عادي
    p.innerHTML = `${it.thumbnail ? `<img src="${esc(it.thumbnail)}" alt="" referrerpolicy="no-referrer">` : ""}<div class="player-wait"><div class="spinner"></div>جارٍ تجهيز المعاينة…</div>`;
    api("/api/stream?url=" + encodeURIComponent(it.url)).then(({ src }) => {
      if (state.current !== it) return;
      p.innerHTML = `<video controls autoplay playsinline src="${esc(src)}"></video>`;
      const v = p.querySelector("video");
      state.yt = {
        getCurrentTime: () => v.currentTime,
        seekTo: (t) => { v.currentTime = t; },
        playVideo: () => v.play(),
        pauseVideo: () => v.pause(),
        getDuration: () => v.duration,
      };
      v.addEventListener("loadedmetadata", () => { if (!it.duration && isFinite(v.duration)) { it.duration = v.duration; setupClip(it, true); } });
      document.querySelectorAll(".yt-only").forEach((b) => (b.hidden = false));
    }).catch(() => {
      if (state.current !== it) return;
      const w = p.querySelector(".player-wait");
      if (w) w.textContent = "تعذّرت المعاينة، لكن يمكنك التحميل مباشرة.";
    });
  }
  else p.innerHTML = ytId
    ? `<div id="ytHost"></div>`
    : it.embed
    ? `<iframe src="${esc(it.embed)}" allow="autoplay; encrypted-media; picture-in-picture; fullscreen" allowfullscreen referrerpolicy="strict-origin-when-cross-origin"></iframe>`
    : it.thumbnail ? `<img src="${esc(it.thumbnail)}" alt="" referrerpolicy="no-referrer">` : "";
  $("#mTitle").textContent = it.title;
  $("#mMeta").textContent = [it.uploader, it.duration ? fmtDur(it.duration) : "", it.views ? fmtNum(it.views) + " مشاهدة" : ""].filter(Boolean).join(" • ");
  const q = $("#mQuality");
  const heights = it.heights && it.heights.length ? it.heights : [1080, 720, 480, 360];
  const opts = [["best", "أفضل جودة متاحة"]];
  for (const h of [1080, 720, 480, 360]) if (heights.some((x) => x >= h) || !it.heights) opts.push([String(h), h + "p" + (h === 720 ? " (موصى به)" : h === 360 ? " (حجم صغير)" : "")]);
  q.innerHTML = opts.map(([v, l]) => `<option value="${v}">${l}</option>`).join("");
  q.value = opts.some((o) => o[0] === "720") ? "720" : "best";
  if (ytId) loadYT().then(() => {
    if (state.current !== it) return;
    state.yt = new YT.Player("ytHost", {
      host: "https://www.youtube-nocookie.com",
      videoId: ytId,
      width: "100%", height: "100%",
      playerVars: { autoplay: 1, playsinline: 1, rel: 0 },
      events: { onReady: () => { if (!it.duration) { it.duration = state.yt.getDuration(); setupClip(it, true); } } },
    });
  }).catch(() => { p.innerHTML = `<iframe src="${esc(it.embed)}" allow="autoplay; encrypted-media; fullscreen" allowfullscreen></iframe>`; });
  document.querySelectorAll(".yt-only").forEach((b) => (b.hidden = !ytId || state.android));
  setupClip(it);
  $("#modal").showModal();
}
function closeModal() {
  stopClipWatch();
  state.yt = null;
  $("#player").innerHTML = "";
  $("#modal").close();
}
$("#btnClose").onclick = closeModal;
$("#modal").addEventListener("close", () => { stopClipWatch(); state.yt = null; $("#player").innerHTML = ""; });
$("#modal").addEventListener("click", (e) => e.target === $("#modal") && closeModal());
function modalDownload(kind) {
  const range = getClip();
  if (range === false) return;
  startDownload(state.current, kind, kind === "video" ? $("#mQuality").value : "best", range);
  closeModal();
}
$("#btnVideo").onclick = () => modalDownload("video");
$("#btnAudio").onclick = () => modalDownload("audio");

// ------------------------------------------------------------ YouTube player API (للحصول على الوقت الحالي)
let ytPromise = null;
function loadYT() {
  if (window.YT && YT.Player) return Promise.resolve();
  if (!ytPromise) ytPromise = new Promise((res, rej) => {
    window.onYouTubeIframeAPIReady = res;
    const s = document.createElement("script");
    s.src = "https://www.youtube.com/iframe_api";
    s.onerror = () => { ytPromise = null; rej(); };
    document.head.appendChild(s);
    setTimeout(rej, 8000);
  });
  return ytPromise;
}
const ytTime = () => { try { return state.yt && state.yt.getCurrentTime ? state.yt.getCurrentTime() : null; } catch { return null; } };

// ------------------------------------------------------------ اختيار مقطع
function parseTime(v) {
  v = String(v ?? "").trim().replace(/[٠-٩]/g, (d) => "٠١٢٣٤٥٦٧٨٩".indexOf(d)).replace(/[،.]/g, ":");
  if (!v) return null;
  if (!/^\d+(:\d{1,2}){0,2}$/.test(v)) return NaN;
  return v.split(":").reduce((a, x) => a * 60 + Number(x), 0);
}
const clipMode = () => document.querySelector('input[name="mode"]:checked').value === "clip";

function setupClip(it, keepValues = false) {
  const dur = Math.floor(it.duration || 0);
  $("#slider").hidden = !dur;
  for (const r of [$("#rStart"), $("#rEnd")]) r.max = dur || 0;
  if (!keepValues) {
    document.querySelector('input[name="mode"][value="full"]').checked = true;
    $("#clipBox").hidden = true;
    $("#rStart").value = 0;
    $("#rEnd").value = dur;
    $("#tStart").value = "0:00";
    $("#tEnd").value = dur ? fmtDur(dur) : "";
  } else if (dur && !$("#tEnd").value) {
    $("#rEnd").value = dur;
    $("#tEnd").value = fmtDur(dur);
  }
  updateClipUI();
}

function updateClipUI() {
  const dur = Number($("#rEnd").max) || 0;
  const s = parseTime($("#tStart").value), e = parseTime($("#tEnd").value);
  const sv = Number.isFinite(s) ? s : 0, ev = Number.isFinite(e) && e !== null ? e : dur;
  const bad = (Number.isNaN(s)) || (Number.isNaN(e)) || (e !== null && ev <= sv) || (dur && (sv > dur || ev > dur + 1));
  $("#tStart").classList.toggle("bad", Number.isNaN(s) || (dur && sv > dur));
  $("#tEnd").classList.toggle("bad", Number.isNaN(e) || (e !== null && ev <= sv) || (dur && ev > dur + 1));
  if (dur) {
    $("#selBar").style.left = (Math.min(sv, dur) / dur) * 100 + "%";
    $("#selBar").style.right = (100 - (Math.min(ev, dur) / dur) * 100) + "%";
  }
  $("#clipLen").textContent = bad ? "⚠️ تحقّق من الوقت" : ev ? "مدة المقطع: " + fmtDur(ev - sv) : "";
  $("#btnVideo").textContent = clipMode() ? "تحميل المقطع (فيديو)" : "تحميل الفيديو";
  $("#btnAudio").textContent = clipMode() ? "تحميل المقطع (صوت)" : "تحميل الصوت";
}

// يعيد {start, end} أو null (كامل) أو false (خطأ)
function getClip() {
  if (!clipMode()) return null;
  const dur = Number($("#rEnd").max) || 0;
  const s = parseTime($("#tStart").value) ?? 0;
  let e = parseTime($("#tEnd").value);
  if (Number.isNaN(s) || Number.isNaN(e)) { toast("⚠️ اكتب الوقت بشكل صحيح مثل 1:30"); return false; }
  if (dur && e !== null && e >= dur) e = null; // حتى النهاية
  if (e !== null && e <= s) { toast("⚠️ وقت النهاية يجب أن يكون بعد البداية"); return false; }
  if (dur && s >= dur) { toast("⚠️ وقت البداية أكبر من مدة الفيديو"); return false; }
  if (s === 0 && e === null) return null;
  return { start: s, end: e };
}

document.querySelectorAll('input[name="mode"]').forEach((r) => (r.onchange = () => { $("#clipBox").hidden = !clipMode(); updateClipUI(); }));
$("#rStart").oninput = () => {
  if (+$("#rStart").value >= +$("#rEnd").value) $("#rStart").value = Math.max(0, +$("#rEnd").value - 1);
  $("#tStart").value = fmtDur(+$("#rStart").value);
  updateClipUI();
  try { state.yt && state.yt.seekTo(+$("#rStart").value, true); } catch {}
};
$("#rEnd").oninput = () => {
  if (+$("#rEnd").value <= +$("#rStart").value) $("#rEnd").value = +$("#rStart").value + 1;
  $("#tEnd").value = fmtDur(+$("#rEnd").value);
  updateClipUI();
  try { state.yt && state.yt.seekTo(+$("#rEnd").value, true); } catch {}
};
for (const [t, r] of [["#tStart", "#rStart"], ["#tEnd", "#rEnd"]]) {
  $(t).oninput = () => { const v = parseTime($(t).value); if (Number.isFinite(v)) $(r).value = v; updateClipUI(); };
}
$("#btnNowStart").onclick = () => { const t = ytTime(); if (t == null) return toast("شغّل الفيديو أولًا"); $("#tStart").value = fmtDur(Math.floor(t)); $("#rStart").value = Math.floor(t); updateClipUI(); };
$("#btnNowEnd").onclick = () => { const t = ytTime(); if (t == null) return toast("شغّل الفيديو أولًا"); $("#tEnd").value = fmtDur(Math.ceil(t)); $("#rEnd").value = Math.ceil(t); updateClipUI(); };

function stopClipWatch() { clearInterval(state.clipTimer); state.clipTimer = null; }
$("#btnPlayClip").onclick = () => {
  const c = getClip();
  if (c === false || !state.yt) return;
  const s = c ? c.start : 0, e = c && c.end;
  stopClipWatch();
  state.yt.seekTo(s, true);
  state.yt.playVideo();
  if (e) state.clipTimer = setInterval(() => { const t = ytTime(); if (t != null && t >= e) { state.yt.pauseVideo(); stopClipWatch(); } }, 200);
};

// ------------------------------------------------------------ downloads
const askFor = new Set();
async function saveAs(id, move) {
  if (!state.android) toast("📁 اختر المكان من النافذة التي ظهرت (قد تكون خلف المتصفح)…", 6000);
  try {
    const r = await api("/api/save-as", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ id, move }) });
    if (r.cancelled) toast(move ? "بقي الملف في مكانه: " + state.folder : "تم الإلغاء");
    else toast("✅ " + (move ? "تم النقل إلى: " : "تم الحفظ في: ") + r.path, 6000);
    poll();
  } catch (e) { toast("❌ " + e.message, 5000); }
}

async function chooseFolder() {
  if (!state.android) toast("📁 اختر المجلد من النافذة التي ظهرت (قد تكون خلف المتصفح)…", 6000);
  try {
    const r = await api("/api/choose-folder", { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" });
    setFolder(r.folder);
    if (!r.cancelled) toast("✅ سيتم الحفظ من الآن في: " + r.folder, 5000);
    else $("#toast").hidden = true;
  } catch (e) { toast("❌ " + e.message, 5000); }
}
function setFolder(f) {
  state.folder = f;
  $("#savePath").textContent = state.isLocal ? f : "مجلد التنزيلات في الموبايل";
  $("#savePath").title = f;
  $("#btnFolder").title = "افتح مجلد التحميلات: " + f;
}
$("#btnChooseDir").onclick = chooseFolder;
$("#askEach").checked = state.askEach;
$("#askEach").onchange = () => { state.askEach = $("#askEach").checked; localStorage.setItem("askEach", state.askEach ? "1" : "0"); };

async function startDownload(it, kind, quality = "best", range = null) {
  try {
    const { id } = await api("/api/download", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ url: it.url, kind, quality, title: it.title, thumbnail: it.thumbnail, start: range?.start ?? null, end: range?.end ?? null, ask: state.isLocal && state.askEach }),
    });
    mine.add(id);
    persist();
    toast((range ? "✂️ بدأ تحميل المقطع " : kind === "audio" ? "🎵 بدأ تحميل الصوت" : "🎬 بدأ تحميل الفيديو") + "…");
    openDrawer();
    poll();
  } catch (e) {
    toast("❌ " + e.message, 5000);
  }
}

function saveToDevice(id) {
  const a = document.createElement("a");
  a.href = "/api/file/" + id;
  a.download = "";
  document.body.appendChild(a);
  a.click();
  a.remove();
}

async function openFolder(id) {
  try { await api("/api/open-folder", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ id }) }); }
  catch (e) { toast("❌ " + e.message); }
}

const STATUS_TEXT = { queued: "في الانتظار…", downloading: "جارٍ التحميل", processing: "جارٍ التجهيز (دمج/تحويل)…", done: "تم التحميل ✅", error: "فشل" };

function renderJobs(jobs) {
  const box = $("#jobs");
  const active = jobs.filter((j) => !["done", "error"].includes(j.status)).length;
  $("#dlBadge").hidden = !active;
  $("#dlBadge").textContent = active;
  if (!jobs.length) { box.innerHTML = '<p class="empty">لا توجد تحميلات بعد.</p>'; return; }
  box.innerHTML = "";
  for (const j of jobs) {
    const el = document.createElement("div");
    el.className = "job";
    const isClip = j.start != null || j.end != null;
    const clipLabel = isClip ? ` ✂️ ${fmtDur(j.start || 0)} – ${j.end != null ? fmtDur(j.end) : "النهاية"}` : "";
    let st = STATUS_TEXT[j.status] || j.status;
    if (isClip && (j.status === "queued" || (j.status === "downloading" && !j.percent))) st = "جارٍ قص وتحميل المقطع…";
    else if (j.status === "downloading") {
      st += ` ${j.percent}%`;
      if (j.speed) st += ` • ${(j.speed / 1048576).toFixed(1)} MB/s`;
      if (j.eta) st += ` • متبقٍ ${fmtDur(j.eta)}`;
    }
    if (j.status === "done" && j.size) st += " • " + fmtSize(j.size);
    if (j.status === "error") st = "❌ " + (j.error || "فشل التحميل");
    el.innerHTML = `
      ${j.thumbnail ? `<img src="${esc(j.thumbnail)}" alt="" referrerpolicy="no-referrer">` : ""}
      <div class="job-info">
        <div class="job-title" title="${esc(j.title)}">${j.kind === "audio" ? "🎵" : "🎬"} ${esc(j.title)}</div>
        ${isClip ? `<div class="job-state">${esc(clipLabel)}</div>` : ""}
        ${j.status !== "error" && j.status !== "done" ? `<div class="bar${!j.percent || j.status === "processing" ? " indeterminate" : ""}"><div style="width:${j.percent}%"></div></div>` : ""}
        <div class="job-state ${j.status === "error" ? "err" : ""}">${esc(st)}</div>
        <div class="job-actions"></div>
      </div>`;
    const acts = el.querySelector(".job-actions");
    if (j.status === "done") {
      if (state.isLocal) {
        const b = document.createElement("button");
        b.textContent = state.android ? "▶ فتح" : "📂 إظهار في المجلد";
        b.onclick = () => openFolder(j.id);
        acts.appendChild(b);
      }
      if (state.isLocal) {
        const b2 = document.createElement("button");
        b2.textContent = "💾 حفظ في مكان آخر…";
        b2.title = "اختر أي مجلد واسم للملف";
        b2.onclick = () => saveAs(j.id, false);
        acts.appendChild(b2);
        const b3 = document.createElement("button");
        b3.textContent = "📦 نقل إلى…";
        b3.title = "انقل الملف إلى مكان آخر بدل نسخه";
        b3.onclick = () => saveAs(j.id, true);
        acts.appendChild(b3);
      } else {
        const a = document.createElement("a");
        a.href = "/api/file/" + j.id;
        a.textContent = "💾 حفظ على الموبايل";
        a.setAttribute("download", "");
        acts.appendChild(a);
      }
    }
    if (j.status === "error") {
      const b = document.createElement("button");
      b.textContent = "🔁 إعادة المحاولة";
      b.onclick = () => startDownload({ url: j.url, title: j.title, thumbnail: j.thumbnail }, j.kind, j.quality, isClip ? { start: j.start, end: j.end } : null);
      acts.appendChild(b);
    }
    box.appendChild(el);

    // على الموبايل: احفظ الملف تلقائيًا على الجهاز عند الانتهاء
    if (j.status === "done" && !state.isLocal && mine.has(j.id) && !saved.has(j.id)) {
      saved.add(j.id);
      persist();
      saveToDevice(j.id);
      toast("✅ اكتمل: " + j.title);
    } else if (j.status === "done" && state.isLocal && mine.has(j.id) && !saved.has(j.id)) {
      saved.add(j.id);
      persist();
      if (j.ask) saveAs(j.id, true);
      else toast("✅ تم الحفظ في: " + (j.folder || state.folder) + " — " + j.filename, 5000);
    }
  }
}

async function poll() {
  clearTimeout(state.polling);
  try {
    const { jobs } = await api("/api/jobs");
    renderJobs(jobs);
    const busy = jobs.some((j) => !["done", "error"].includes(j.status));
    state.polling = setTimeout(poll, busy ? 1000 : 5000);
  } catch {
    state.polling = setTimeout(poll, 4000);
  }
}

const openDrawer = () => $("#drawer").classList.add("open");
$("#btnDownloads").onclick = () => $("#drawer").classList.toggle("open");
$("#btnDrawerClose").onclick = () => $("#drawer").classList.remove("open");

// ------------------------------------------------------------ wiring
$("#searchForm").onsubmit = (e) => { e.preventDefault(); go(); };
$("#q").addEventListener("input", () => ($("#btnGo").textContent = isUrl($("#q").value) ? "عرض الفيديو" : "بحث"));
$("#q").addEventListener("paste", () => setTimeout(() => { if (isUrl($("#q").value)) go(); }, 50));
$("#chips").onclick = (e) => { const q = e.target.dataset.q; if (q) go(q); };
$("#btnMore").onclick = () => { state.count = Math.min(50, state.count + 15); search(); };

async function readClipboard() {
  if (state.android) return (await api("/api/clipboard")).text || "";
  return navigator.clipboard.readText();
}
$("#btnPaste").onclick = async () => {
  try {
    const t = (await readClipboard()).trim();
    if (!t) return toast("الحافظة فارغة. انسخ رابط الفيديو أولًا.");
    $("#q").value = t;
    go(t);
  } catch { toast("اضغط داخل المربع ثم الصق (Ctrl+V)"); }
};
if (!(navigator.clipboard && navigator.clipboard.readText)) $("#btnPaste").hidden = true;

document.querySelectorAll("[data-close]").forEach((b) => (b.onclick = () => b.closest("dialog").close()));

$("#btnFolder").onclick = () => openFolder();
$("#btnPhone").onclick = async () => {
  $("#qrImg").src = "/api/qr?t=" + Date.now();
  $("#phoneModal").showModal();
};

(async function init() {
  try {
    const s = await api("/api/status");
    state.isLocal = s.local;
    state.android = s.platform === "android";
    $("#btnFolder").hidden = !s.local;
    $("#btnPhone").hidden = !s.local || state.android;
    if (state.android) {
      document.body.classList.add("android");
      $("#btnPaste").hidden = false;
      $("#btnFolder").textContent = "📂 ملفاتي";
      $(".hint").textContent = "نصيحة: من يوتيوب أو تيك توك اضغط «مشاركة» ثم اختر «محمّل الفيديوهات».";
    }
    if (s.updated) toast("🔄 تم تحديث محرك التحميل لأحدث إصدار.", 5000);
    $("#phoneUrl").textContent = s.phone_url;
    document.querySelectorAll(".pc-only").forEach((e) => (e.hidden = !s.local));
    setFolder(s.folder);
    if (s.update_ready) toast("🔄 تم تنزيل تحديث لمحرك التحميل. أغلق البرنامج وافتحه مرة أخرى لتفعيله.", 8000);
  } catch {}
  // يمكن مشاركة رابط إلى البرنامج: /?url=... أو /?q=...
  const p = new URLSearchParams(location.search);
  const pre = p.get("url") || p.get("text") || p.get("q");
  if (pre) go(pre);
  else $("#q").focus();
  poll();
})();
