"""
تحميل مكتبة yt-dlp وتحديثها تلقائيًا.

المواقع (خصوصًا يوتيوب) تغيّر طريقتها باستمرار، فتتوقف نسخ yt-dlp القديمة عن العمل.
في نسخة exe لا يوجد pip، لذلك:
  - نرفق نسخة من yt-dlp داخل البرنامج (yt-dlp.zip).
  - عند التشغيل نستخدم الأحدث بين النسخة المرفقة والنسخة المحدّثة المحفوظة في مجلد بيانات البرنامج.
  - في الخلفية نتحقق من وجود إصدار أحدث على GitHub (مرة يوميًا) وننزّله ليُستخدم في التشغيل القادم.
"""
import json
import os
import re
import sys
import threading
import time
import urllib.request
import zipfile
from pathlib import Path

FROZEN = getattr(sys, "frozen", False)
RESOURCE_DIR = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
if FROZEN:
    DATA_DIR = Path(os.environ.get("LOCALAPPDATA") or Path.home()) / "VideoDownloader"
else:
    DATA_DIR = Path(__file__).resolve().parent
DATA_DIR.mkdir(parents=True, exist_ok=True)

UPDATED_ZIP = DATA_DIR / "yt-dlp.zip"
BUNDLED_ZIP = RESOURCE_DIR / "yt-dlp.zip"
STATE_FILE = DATA_DIR / "update_state.json"
LATEST_API = "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
DOWNLOAD_URL = "https://github.com/yt-dlp/yt-dlp/releases/download/{tag}/yt-dlp"

status = {"current": None, "latest": None, "update_ready": False, "error": None}


def _vkey(v: str | None):
    return tuple(int(x) for x in re.findall(r"\d+", v or "0"))


def zip_version(path: Path) -> str | None:
    try:
        with zipfile.ZipFile(path) as z:
            src = z.read("yt_dlp/version.py").decode("utf-8")
        m = re.search(r"__version__\s*=\s*['\"]([^'\"]+)", src)
        return m.group(1) if m else None
    except Exception:
        return None


def setup():
    """يجب استدعاؤها قبل import yt_dlp. تختار أحدث نسخة متاحة."""
    if not FROZEN:
        return  # أثناء التطوير نستخدم النسخة المثبتة عبر pip
    best, best_v = None, None
    for p in (UPDATED_ZIP, BUNDLED_ZIP):
        if p.exists():
            v = zip_version(p)
            if v and (best_v is None or _vkey(v) > _vkey(best_v)):
                best, best_v = p, v
    if best:
        sys.path.insert(0, str(best))


def _load_state() -> dict:
    try:
        return json.loads(STATE_FILE.read_text(encoding="utf-8"))
    except Exception:
        return {}


def _fetch(url: str, timeout=30) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": "VideoDownloader-updater"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def check_for_update(current: str, force: bool = False):
    status["current"] = current
    if not FROZEN:
        return
    st = _load_state()
    if not force and time.time() - st.get("last_check", 0) < 12 * 3600:
        status["latest"] = st.get("latest")
        status["update_ready"] = bool(st.get("latest")) and _vkey(zip_version(UPDATED_ZIP)) > _vkey(current)
        return
    try:
        tag = json.loads(_fetch(LATEST_API))["tag_name"]
        status["latest"] = tag
        st.update(last_check=time.time(), latest=tag)
        STATE_FILE.write_text(json.dumps(st), encoding="utf-8")
        if _vkey(tag) <= _vkey(current) or _vkey(tag) <= _vkey(zip_version(UPDATED_ZIP)):
            status["update_ready"] = _vkey(zip_version(UPDATED_ZIP)) > _vkey(current)
            return
        data = _fetch(DOWNLOAD_URL.format(tag=tag), timeout=180)
        tmp = UPDATED_ZIP.with_suffix(".tmp")
        tmp.write_bytes(data)
        if not zip_version(tmp):
            tmp.unlink(missing_ok=True)
            raise RuntimeError("الملف المنزّل غير صالح")
        os.replace(tmp, UPDATED_ZIP)
        status["update_ready"] = True
    except Exception as e:
        status["error"] = str(e)


def start_background_check(current: str):
    threading.Thread(target=check_for_update, args=(current,), daemon=True).start()
