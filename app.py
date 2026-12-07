"""
محمّل الفيديوهات - خادم محلي يعمل على الكمبيوتر ويمكن فتحه من الموبايل على نفس شبكة الواي فاي.
يعتمد على yt-dlp (يدعم يوتيوب، تيك توك، فيسبوك، إنستغرام، تويتر/X وأكثر من 1000 موقع).
"""
import io
import os
import shutil
import socket
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path

for _s in (sys.stdout, sys.stderr):
    try:
        _s.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

import ytdlp_loader
ytdlp_loader.setup()  # يجب قبل import yt_dlp لاختيار أحدث نسخة

from flask import Flask, jsonify, request, send_file, send_from_directory, abort
import yt_dlp

APP_VERSION = "1.0.0"
RESOURCE_DIR = ytdlp_loader.RESOURCE_DIR  # ملفات البرنامج (الواجهة)
DATA_DIR = ytdlp_loader.DATA_DIR          # الإعدادات و ffmpeg والتحديثات

def find_ffmpeg() -> str | None:
    """yt-dlp يحتاج ملفًا باسم ffmpeg.exe بالضبط (خصوصًا لقص المقاطع)، فننسخ النسخة المرفقة باسم قياسي."""
    if shutil.which("ffmpeg"):
        return shutil.which("ffmpeg")
    try:
        import imageio_ffmpeg
        src = Path(imageio_ffmpeg.get_ffmpeg_exe())
    except Exception:
        return None
    dst_dir = DATA_DIR / "bin"
    dst = dst_dir / ("ffmpeg.exe" if os.name == "nt" else "ffmpeg")
    try:
        if not dst.exists() or dst.stat().st_size != src.stat().st_size:
            dst_dir.mkdir(exist_ok=True)
            shutil.copy2(src, dst)
        return str(dst)
    except Exception:
        return str(src)


FFMPEG = find_ffmpeg()
if FFMPEG:
    # بعض فحوصات yt-dlp (مثل قص المقاطع) تبحث عن ffmpeg في PATH فقط
    os.environ["PATH"] = os.path.dirname(FFMPEG) + os.pathsep + os.environ.get("PATH", "")

PORT = int(os.environ.get("PORT", 8765))
BASE_DIR = RESOURCE_DIR
DEFAULT_DIR = Path.home() / "Downloads" / "محمل الفيديوهات"
SETTINGS_FILE = DATA_DIR / "settings.json"


def load_settings() -> dict:
    try:
        import json
        return json.loads(SETTINGS_FILE.read_text(encoding="utf-8"))
    except Exception:
        return {}


def save_settings(data: dict):
    import json
    SETTINGS_FILE.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def get_download_dir() -> Path:
    d = load_settings().get("download_dir")
    path = Path(d) if d else DEFAULT_DIR
    try:
        path.mkdir(parents=True, exist_ok=True)
        return path
    except Exception:
        DEFAULT_DIR.mkdir(parents=True, exist_ok=True)
        return DEFAULT_DIR


DIALOG_LOCK = threading.Lock()


def native_dialog(kind: str, **kw):
    """يفتح نافذة اختيار مجلد/حفظ ملف من ويندوز على الكمبيوتر نفسه."""
    import tkinter as tk
    from tkinter import filedialog
    with DIALOG_LOCK:
        root = tk.Tk()
        root.withdraw()
        root.attributes("-topmost", True)
        root.update()
        try:
            if kind == "folder":
                return filedialog.askdirectory(parent=root, mustexist=False, **kw)
            return filedialog.asksaveasfilename(parent=root, **kw)
        finally:
            root.destroy()

app = Flask(__name__, static_folder=str(BASE_DIR / "static"), static_url_path="/static")
app.json.ensure_ascii = False

JOBS: dict[str, dict] = {}
JOBS_LOCK = threading.Lock()


# ---------------------------------------------------------------- yt-dlp helpers
def base_opts() -> dict:
    opts = {
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "noplaylist": True,
        "windowsfilenames": True,
        "socket_timeout": 30,
        "retries": 5,
        "fragment_retries": 5,
    }
    # يوتيوب يحتاج محرك جافاسكربت لفك التشفير؛ نستخدم ما هو متاح على الجهاز
    runtimes = {}
    if shutil.which("deno"):
        runtimes["deno"] = {}
    if shutil.which("node"):
        runtimes["node"] = {}
    if runtimes:
        opts["js_runtimes"] = runtimes
    if FFMPEG:
        opts["ffmpeg_location"] = FFMPEG
    return opts


def pick_thumb(entry: dict) -> str | None:
    if entry.get("thumbnail"):
        return entry["thumbnail"]
    thumbs = entry.get("thumbnails") or []
    if thumbs:
        return thumbs[-1].get("url")
    if entry.get("id") and "youtube" in (entry.get("ie_key") or entry.get("extractor") or "").lower():
        return f"https://i.ytimg.com/vi/{entry['id']}/hqdefault.jpg"
    return None


def embed_url(info: dict) -> str | None:
    ext = (info.get("extractor_key") or info.get("ie_key") or info.get("extractor") or "").lower()
    vid = info.get("id")
    if not vid:
        return None
    if "youtube" in ext:
        return f"https://www.youtube-nocookie.com/embed/{vid}?autoplay=1"
    if "tiktok" in ext:
        return f"https://www.tiktok.com/embed/v2/{vid}"
    if "dailymotion" in ext:
        return f"https://www.dailymotion.com/embed/video/{vid}"
    if "vimeo" in ext:
        return f"https://player.vimeo.com/video/{vid}"
    return None


def simplify(entry: dict) -> dict:
    url = entry.get("webpage_url") or entry.get("url")
    if url and not url.startswith("http") and entry.get("id"):
        url = f"https://www.youtube.com/watch?v={entry['id']}"
    return {
        "id": entry.get("id"),
        "title": entry.get("title") or "بدون عنوان",
        "url": url,
        "thumbnail": pick_thumb(entry),
        "duration": entry.get("duration"),
        "uploader": entry.get("uploader") or entry.get("channel"),
        "views": entry.get("view_count"),
        "site": entry.get("extractor_key") or entry.get("ie_key") or entry.get("extractor"),
        "embed": embed_url(entry),
    }


def friendly_error(e: Exception) -> str:
    msg = str(e)
    low = msg.lower()
    if "unsupported url" in low:
        return "هذا الرابط غير مدعوم. تأكد أنه رابط فيديو صحيح."
    if "private" in low:
        return "هذا الفيديو خاص ولا يمكن تحميله."
    if "sign in" in low or "login" in low or "age" in low:
        return "هذا الفيديو يتطلب تسجيل دخول أو مقيّد بالعمر."
    if "unavailable" in low or "not available" in low:
        return "الفيديو غير متاح (ربما حُذف أو محجوب في بلدك)."
    if "timed out" in low or "getaddrinfo" in low or "connection" in low:
        return "مشكلة في الاتصال بالإنترنت. حاول مرة أخرى."
    return "حدث خطأ: " + msg.replace("ERROR: ", "")[:300]


# ---------------------------------------------------------------- download jobs
def fmt_time(sec) -> str:
    sec = int(round(float(sec)))
    h, m, x = sec // 3600, sec % 3600 // 60, sec % 60
    return f"{h}:{m:02d}:{x:02d}" if h else f"{m}:{x:02d}"


def parse_time(v):
    """يقبل 90 أو 1:30 أو 01:02:03 ويعيد عدد الثواني، أو None إذا كان فارغًا."""
    if v is None or v == "":
        return None
    if isinstance(v, (int, float)):
        return max(0.0, float(v))
    parts = str(v).strip().replace("،", ":").split(":")
    total = 0.0
    for p in parts:
        total = total * 60 + float(p or 0)
    return max(0.0, total)

FORMATS = {
    # mp4 بترميز H.264 حتى يعمل على كل الأجهزة والموبايلات
    "best": "bv*[vcodec^=avc1]+ba[ext=m4a]/bv*+ba/b",
    "1080": "bv*[vcodec^=avc1][height<=1080]+ba[ext=m4a]/bv*[height<=1080]+ba/b[height<=1080]/b",
    "720": "bv*[vcodec^=avc1][height<=720]+ba[ext=m4a]/bv*[height<=720]+ba/b[height<=720]/b",
    "480": "bv*[vcodec^=avc1][height<=480]+ba[ext=m4a]/bv*[height<=480]+ba/b[height<=480]/b",
    "360": "bv*[vcodec^=avc1][height<=360]+ba[ext=m4a]/bv*[height<=360]+ba/b[height<=360]/b",
}


def run_job(job_id: str):
    job = JOBS[job_id]
    url, kind, quality = job["url"], job["kind"], job["quality"]

    def hook(d):
        if d["status"] == "downloading":
            total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            done = d.get("downloaded_bytes") or 0
            # الفيديو والصوت يُحمّلان كملفين منفصلين؛ نجمع التقدم بشكل تقريبي
            part = job.get("_part", 0)
            parts = job.get("_parts", 1)
            pct = (done / total * 100) if total else 0
            job["percent"] = round(min(99, (part * 100 + pct) / parts), 1)
            job["speed"] = d.get("speed")
            job["eta"] = d.get("eta")
            job["status"] = "downloading"
        elif d["status"] == "finished":
            job["_part"] = job.get("_part", 0) + 1

    def pp_hook(d):
        if d["status"] == "started":
            job["status"] = "processing"

    start, end = job.get("start"), job.get("end")
    suffix = ""
    if start is not None or end is not None:
        suffix = f" (مقطع {fmt_time(start or 0)}-{fmt_time(end) if end else 'النهاية'})".replace(":", "-")

    opts = base_opts()
    opts.update({
        "outtmpl": str(Path(job["dir"]) / f"%(title).80B [%(id)s]{suffix}.%(ext)s"),
        "progress_hooks": [hook],
        "postprocessor_hooks": [pp_hook],
        "overwrites": False,
    })
    if kind == "audio":
        opts["format"] = "ba[ext=m4a]/ba/b"
        opts["postprocessors"] = [{"key": "FFmpegExtractAudio", "preferredcodec": "mp3", "preferredquality": "192"},
                                  {"key": "FFmpegMetadata"}]
        job["_parts"] = 1
    else:
        opts["format"] = FORMATS.get(quality, FORMATS["best"])
        opts["merge_output_format"] = "mp4"
        job["_parts"] = 2

    if suffix:
        # تحميل الجزء المطلوب فقط من الخادم، والقص بدقة عند الثانية المحددة
        from yt_dlp.utils import download_range_func
        opts["download_ranges"] = download_range_func(None, [(start or 0, end if end else float("inf"))])
        opts["force_keyframes_at_cuts"] = True

    try:
        with yt_dlp.YoutubeDL(opts) as ydl:
            info = ydl.extract_info(url, download=True)
            job["title"] = info.get("title")
            job["thumbnail"] = pick_thumb(info)
            reqs = info.get("requested_downloads") or []
            path = reqs[0].get("filepath") if reqs else None
            if not path or not os.path.exists(path):
                path = ydl.prepare_filename(info)
                if kind == "audio":
                    path = os.path.splitext(path)[0] + ".mp3"
            job["filepath"] = path
            job["filename"] = os.path.basename(path)
            job["size"] = os.path.getsize(path) if os.path.exists(path) else None
            job["percent"] = 100
            job["status"] = "done"
    except Exception as e:
        job["status"] = "error"
        job["error"] = friendly_error(e)


# ---------------------------------------------------------------- routes
@app.get("/")
def index():
    return send_from_directory(BASE_DIR / "static", "index.html")


@app.get("/api/search")
def api_search():
    q = (request.args.get("q") or "").strip()
    if not q:
        return jsonify(error="اكتب شيئًا للبحث عنه"), 400
    n = max(1, min(int(request.args.get("n", 20)), 50))
    opts = base_opts()
    opts.update({"extract_flat": "in_playlist", "skip_download": True})
    try:
        with yt_dlp.YoutubeDL(opts) as ydl:
            res = ydl.extract_info(f"ytsearch{n}:{q}", download=False)
        items = [simplify(e) for e in (res.get("entries") or []) if e]
        for it in items:
            it["site"] = "Youtube"
            if not it["embed"] and it["id"]:
                it["embed"] = f"https://www.youtube-nocookie.com/embed/{it['id']}?autoplay=1"
        return jsonify(results=items)
    except Exception as e:
        return jsonify(error=friendly_error(e)), 500


@app.get("/api/info")
def api_info():
    url = (request.args.get("url") or "").strip()
    if not url:
        return jsonify(error="ضع رابط الفيديو"), 400
    opts = base_opts()
    opts["skip_download"] = True
    try:
        with yt_dlp.YoutubeDL(opts) as ydl:
            info = ydl.extract_info(url, download=False)
        if info.get("_type") == "playlist" and info.get("entries"):
            info = next(iter(info["entries"]))
        heights = sorted({f.get("height") for f in info.get("formats") or [] if f.get("height")}, reverse=True)
        data = simplify(info)
        data["heights"] = heights
        data["url"] = info.get("webpage_url") or url
        return jsonify(data)
    except Exception as e:
        return jsonify(error=friendly_error(e)), 500


@app.post("/api/download")
def api_download():
    body = request.get_json(silent=True) or {}
    url = (body.get("url") or "").strip()
    if not url:
        return jsonify(error="لا يوجد رابط"), 400
    kind = "audio" if body.get("kind") == "audio" else "video"
    try:
        start, end = parse_time(body.get("start")), parse_time(body.get("end"))
    except ValueError:
        return jsonify(error="صيغة الوقت غير صحيحة. اكتبها مثل 1:30"), 400
    if start == 0:
        start = None if end is None else 0.0
    if start is not None and end is not None and end <= start:
        return jsonify(error="وقت النهاية يجب أن يكون بعد وقت البداية"), 400
    job_id = uuid.uuid4().hex[:10]
    with JOBS_LOCK:
        JOBS[job_id] = {
            "id": job_id, "url": url, "kind": kind, "quality": str(body.get("quality") or "best"),
            "title": body.get("title") or url, "thumbnail": body.get("thumbnail"),
            "start": start, "end": end, "dir": str(get_download_dir()), "ask": bool(body.get("ask")),
            "status": "queued", "percent": 0, "speed": None, "eta": None,
            "created": time.time(),
        }
    threading.Thread(target=run_job, args=(job_id,), daemon=True).start()
    return jsonify(id=job_id)


def public_job(j: dict) -> dict:
    out = {k: v for k, v in j.items() if not k.startswith("_") and k != "filepath"}
    if j.get("filepath"):
        out["folder"] = os.path.dirname(j["filepath"])
    return out


@app.get("/api/jobs")
def api_jobs():
    with JOBS_LOCK:
        jobs = sorted(JOBS.values(), key=lambda j: j["created"], reverse=True)
    return jsonify(jobs=[public_job(j) for j in jobs])


@app.get("/api/file/<job_id>")
def api_file(job_id):
    job = JOBS.get(job_id)
    if not job or job.get("status") != "done" or not os.path.exists(job.get("filepath", "")):
        abort(404)
    return send_file(job["filepath"], as_attachment=True, download_name=job["filename"])


def is_local_request() -> bool:
    return request.remote_addr in ("127.0.0.1", "::1")


@app.post("/api/open-folder")
def api_open_folder():
    if not is_local_request():
        return jsonify(error="متاح فقط من الكمبيوتر نفسه"), 403
    job_id = (request.get_json(silent=True) or {}).get("id")
    job = JOBS.get(job_id) if job_id else None
    try:
        if sys.platform.startswith("win"):
            if job and job.get("filepath") and os.path.exists(job["filepath"]):
                subprocess.Popen(["explorer", "/select,", os.path.normpath(job["filepath"])])
            else:
                os.startfile(get_download_dir())
        elif sys.platform == "darwin":
            subprocess.Popen(["open", str(get_download_dir())])
        else:
            subprocess.Popen(["xdg-open", str(get_download_dir())])
    except Exception as e:
        return jsonify(error=str(e)), 500
    return jsonify(ok=True)


@app.post("/api/choose-folder")
def api_choose_folder():
    """تغيير مكان حفظ التحميلات (يُحفظ ويُستخدم في كل التحميلات القادمة)."""
    if not is_local_request():
        return jsonify(error="تغيير مكان الحفظ متاح من الكمبيوتر فقط"), 403
    body = request.get_json(silent=True) or {}
    if body.get("reset"):
        st = load_settings(); st.pop("download_dir", None); save_settings(st)
        return jsonify(folder=str(get_download_dir()))
    try:
        chosen = native_dialog("folder", title="اختر مكان حفظ التحميلات", initialdir=str(get_download_dir()))
    except Exception as e:
        return jsonify(error="تعذّر فتح نافذة اختيار المجلد: " + str(e)), 500
    if not chosen:
        return jsonify(folder=str(get_download_dir()), cancelled=True)
    try:
        Path(chosen).mkdir(parents=True, exist_ok=True)
        test = Path(chosen) / ".write_test"
        test.write_text("ok"); test.unlink()
    except Exception:
        return jsonify(error="لا يمكن الحفظ في هذا المجلد (لا توجد صلاحية كتابة). اختر مجلدًا آخر."), 400
    st = load_settings(); st["download_dir"] = os.path.normpath(chosen); save_settings(st)
    return jsonify(folder=str(get_download_dir()))


@app.post("/api/save-as")
def api_save_as():
    """حفظ نسخة من ملف تم تحميله في أي مكان وباسم يختاره المستخدم."""
    if not is_local_request():
        return jsonify(error="متاح من الكمبيوتر فقط"), 403
    body = request.get_json(silent=True) or {}
    job = JOBS.get(body.get("id"))
    if not job or job.get("status") != "done" or not os.path.exists(job.get("filepath", "")):
        return jsonify(error="الملف غير موجود"), 404
    src = job["filepath"]
    ext = os.path.splitext(src)[1]
    try:
        dest = native_dialog("save", title="حفظ الملف باسم", initialdir=os.path.dirname(src),
                             initialfile=os.path.basename(src), defaultextension=ext,
                             filetypes=[(ext.lstrip(".").upper(), "*" + ext), ("كل الملفات", "*.*")])
    except Exception as e:
        return jsonify(error="تعذّر فتح نافذة الحفظ: " + str(e)), 500
    if not dest:
        return jsonify(cancelled=True)
    dest = os.path.normpath(dest)
    if os.path.normcase(dest) == os.path.normcase(os.path.normpath(src)):
        return jsonify(path=dest)
    move = bool(body.get("move"))
    try:
        (shutil.move if move else shutil.copy2)(src, dest)
    except Exception as e:
        return jsonify(error="تعذّر الحفظ: " + str(e)), 500
    if move:
        job["filepath"] = dest
        job["filename"] = os.path.basename(dest)
    return jsonify(path=dest)


def lan_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


@app.get("/api/status")
def api_status():
    return jsonify(
        local=is_local_request(),
        phone_url=f"http://{lan_ip()}:{PORT}",
        folder=str(get_download_dir()),
        ffmpeg=bool(FFMPEG),
        version=yt_dlp.version.__version__,
        app_version=APP_VERSION,
        update_ready=ytdlp_loader.status["update_ready"],
    )


@app.get("/api/qr")
def api_qr():
    import qrcode
    import qrcode.image.svg
    img = qrcode.make(f"http://{lan_ip()}:{PORT}", image_factory=qrcode.image.svg.SvgPathImage, box_size=12)
    buf = io.BytesIO()
    img.save(buf)
    buf.seek(0)
    return send_file(buf, mimetype="image/svg+xml")


def port_in_use(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.settimeout(0.5)
        return s.connect_ex(("127.0.0.1", port)) == 0


if __name__ == "__main__":
    import webbrowser
    if port_in_use(PORT):
        # البرنامج يعمل بالفعل: افتح الواجهة فقط
        webbrowser.open(f"http://localhost:{PORT}")
        sys.exit(0)
    ytdlp_loader.start_background_check(yt_dlp.version.__version__)
    print("=" * 56)
    print("  محمّل الفيديوهات يعمل الآن")
    print(f"  على الكمبيوتر:  http://localhost:{PORT}")
    print(f"  على الموبايل:    http://{lan_ip()}:{PORT}  (نفس شبكة الواي فاي)")
    print(f"  مجلد التحميلات: {get_download_dir()}")
    print("  لا تغلق هذه النافذة طالما تستخدم البرنامج")
    print(f"  Video Downloader v{APP_VERSION} is running - keep this window open.")
    print("=" * 56)
    if os.environ.get("OPEN_BROWSER") == "1" or ytdlp_loader.FROZEN:
        threading.Timer(1.5, lambda: webbrowser.open(f"http://localhost:{PORT}")).start()
    try:
        from waitress import serve
        serve(app, host="0.0.0.0", port=PORT, threads=16)
    except ImportError:
        app.run(host="0.0.0.0", port=PORT, threaded=True)
