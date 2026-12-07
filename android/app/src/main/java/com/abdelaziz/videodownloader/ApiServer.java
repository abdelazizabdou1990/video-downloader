package com.abdelaziz.videodownloader;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.Uri;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import fi.iki.elonen.NanoHTTPD;

/**
 * خادم محلي داخل التطبيق يقدّم نفس واجهة نسخة الكمبيوتر (مجلد static) ونفس الـ API،
 * لكنه يعمل على الموبايل نفسه باستخدام yt-dlp المدمج (youtubedl-android).
 * متاح فقط على 127.0.0.1 ومحمي بكوكي سرّية حتى لا تستخدمه تطبيقات أخرى على الجهاز.
 */
public class ApiServer extends NanoHTTPD {
    public static final String TOKEN = UUID.randomUUID().toString().replace("-", "");
    private static final String JSON = "application/json; charset=utf-8";

    private final Context ctx;
    private final Storage storage;
    final Map<String, Job> jobs = new ConcurrentHashMap<>();

    static class Job {
        String id, url, kind, quality, title, thumbnail, status = "queued", error, filename, mime, folder;
        Double start, end, speed;
        Long eta, size;
        double percent;
        int part, parts = 1;
        boolean ask;
        long created = System.currentTimeMillis();
        Uri uri;

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id).put("url", url).put("kind", kind).put("quality", quality)
                        .put("title", title).put("thumbnail", thumbnail).put("status", status)
                        .put("percent", percent).put("ask", ask).put("created", created)
                        .put("start", start == null ? JSONObject.NULL : start)
                        .put("end", end == null ? JSONObject.NULL : end)
                        .put("speed", speed == null ? JSONObject.NULL : speed)
                        .put("eta", eta == null ? JSONObject.NULL : eta)
                        .put("size", size == null ? JSONObject.NULL : size)
                        .put("filename", filename == null ? JSONObject.NULL : filename)
                        .put("folder", folder == null ? JSONObject.NULL : folder)
                        .put("error", error == null ? JSONObject.NULL : error);
            } catch (Exception ignored) {}
            return o;
        }
    }

    public ApiServer(Context ctx, int port) {
        super("127.0.0.1", port);
        this.ctx = ctx.getApplicationContext();
        this.storage = new Storage(this.ctx);
    }

    // ------------------------------------------------------------------ routing
    @Override
    public Response serve(IHTTPSession s) {
        String uri = s.getUri();
        try {
            if (!uri.startsWith("/api/")) return serveAsset(uri);
            if (!authorized(s)) return json(Response.Status.FORBIDDEN, err("غير مسموح"));
            App.awaitReady();
            if (App.initError != null) return json(Response.Status.INTERNAL_ERROR, err("تعذّر تجهيز محرك التحميل: " + App.initError));
            switch (uri) {
                case "/api/status": return json(Response.Status.OK, status());
                case "/api/search": return search(param(s, "q"), param(s, "n"));
                case "/api/info": return info(param(s, "url"));
                case "/api/stream": return stream(param(s, "url"));
                case "/api/download": return download(body(s));
                case "/api/jobs": return jobsList();
                case "/api/open-folder": return openFolder(body(s));
                case "/api/choose-folder": return chooseFolder(body(s));
                case "/api/save-as": return saveAs(body(s));
                case "/api/clipboard": return json(Response.Status.OK, new JSONObject().put("text", MainActivity.readClipboard()));
            }
            if (uri.startsWith("/api/file/")) return serveFile(uri.substring("/api/file/".length()));
            return json(Response.Status.NOT_FOUND, err("غير موجود"));
        } catch (Exception e) {
            return json(Response.Status.INTERNAL_ERROR, err(friendlyError(e)));
        }
    }

    private boolean authorized(IHTTPSession s) {
        String cookie = s.getHeaders().get("cookie");
        return cookie != null && cookie.contains("vd_token=" + TOKEN);
    }

    private Response serveAsset(String uri) throws Exception {
        String path = uri.equals("/") ? "index.html" : uri.replaceFirst("^/static/", "").replaceFirst("^/", "");
        if (path.contains("..")) return json(Response.Status.FORBIDDEN, err("غير مسموح"));
        AssetManager am = ctx.getAssets();
        InputStream in;
        try { in = am.open(path); } catch (Exception e) { return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "404"); }
        String mime = path.endsWith(".html") ? "text/html; charset=utf-8"
                : path.endsWith(".js") ? "application/javascript; charset=utf-8"
                : path.endsWith(".css") ? "text/css; charset=utf-8"
                : path.endsWith(".svg") ? "image/svg+xml"
                : path.endsWith(".json") ? "application/json; charset=utf-8" : "application/octet-stream";
        Response r = newChunkedResponse(Response.Status.OK, mime, in);
        r.addHeader("Cache-Control", "no-cache");
        return r;
    }

    // ------------------------------------------------------------------ helpers
    private static String param(IHTTPSession s, String k) {
        List<String> v = s.getParameters().get(k);
        return v == null || v.isEmpty() ? "" : v.get(0).trim();
    }

    /** نقرأ جسم الطلب بأنفسنا كـ UTF-8 (NanoHTTPD يفترض ASCII افتراضيًا فيُفسد العربية). */
    private static JSONObject body(IHTTPSession s) throws Exception {
        String len = s.getHeaders().get("content-length");
        int n = len == null ? 0 : Integer.parseInt(len.trim());
        if (n <= 0) return new JSONObject();
        byte[] buf = new byte[n];
        InputStream in = s.getInputStream();
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) break;
            off += r;
        }
        String txt = new String(buf, 0, off, StandardCharsets.UTF_8).trim();
        return txt.isEmpty() ? new JSONObject() : new JSONObject(txt);
    }

    private static Response json(Response.IStatus st, JSONObject o) {
        return newFixedLengthResponse(st, JSON, o.toString());
    }

    private static JSONObject err(String m) {
        try { return new JSONObject().put("error", m); } catch (Exception e) { return new JSONObject(); }
    }

    static String friendlyError(Throwable e) {
        String msg = String.valueOf(e.getMessage());
        String low = msg.toLowerCase();
        if (low.contains("unsupported url")) return "هذا الرابط غير مدعوم. تأكد أنه رابط فيديو صحيح.";
        if (low.contains("private")) return "هذا الفيديو خاص ولا يمكن تحميله.";
        if (low.contains("sign in") || low.contains("login") || low.contains("age-restricted"))
            return "هذا الفيديو يتطلب تسجيل دخول أو مقيّد بالعمر.";
        if (low.contains("unavailable") || low.contains("not available"))
            return "الفيديو غير متاح (ربما حُذف أو محجوب في بلدك).";
        if (low.contains("timed out") || low.contains("unable to resolve") || low.contains("network") || low.contains("connection"))
            return "مشكلة في الاتصال بالإنترنت. حاول مرة أخرى.";
        // آخر سطر ERROR من yt-dlp
        if (msg.contains("Traceback")) {
            String[] lines = msg.trim().split("\n");
            return "حدث خطأ في محرك التحميل، أعد المحاولة بعد قليل. (" + lines[lines.length - 1].trim() + ")";
        }
        Matcher m = Pattern.compile("ERROR: ([^\\n]+)").matcher(msg);
        String last = null;
        while (m.find()) last = m.group(1);
        String out = last != null ? last : msg;
        return "حدث خطأ: " + (out.length() > 300 ? out.substring(0, 300) : out);
    }

    /** تشغيل yt-dlp مع منع التعارض مع التحديث. */
    private static YoutubeDLResponse run(YoutubeDLRequest r, String id,
                                         kotlin.jvm.functions.Function3<Float, Long, String, kotlin.Unit> cb) throws Exception {
        App.YTDLP_LOCK.readLock().lock();
        try {
            return YoutubeDL.getInstance().execute(r, id, cb);
        } finally {
            App.YTDLP_LOCK.readLock().unlock();
        }
    }

    private static YoutubeDLRequest baseRequest(String target) {
        YoutubeDLRequest r = new YoutubeDLRequest(target);
        r.addOption("--no-playlist");
        r.addOption("--no-warnings");
        r.addOption("--socket-timeout", 30);
        r.addOption("--retries", 5);
        r.addOption("--fragment-retries", 5);
        return r;
    }

    private static String pickThumb(JSONObject e) {
        String t = e.optString("thumbnail", "");
        if (!t.isEmpty()) return t;
        JSONArray th = e.optJSONArray("thumbnails");
        if (th != null && th.length() > 0) return th.optJSONObject(th.length() - 1).optString("url", null);
        return null;
    }

    private static String embedUrl(String site, String id) {
        if (id == null || id.isEmpty() || site == null) return null;
        String s = site.toLowerCase();
        if (s.contains("youtube")) return "https://www.youtube-nocookie.com/embed/" + id + "?autoplay=1";
        if (s.contains("tiktok")) return "https://www.tiktok.com/embed/v2/" + id;
        if (s.contains("dailymotion")) return "https://www.dailymotion.com/embed/video/" + id;
        if (s.contains("vimeo")) return "https://player.vimeo.com/video/" + id;
        return null;
    }

    private static JSONObject simplify(JSONObject e) throws Exception {
        String site = e.optString("extractor_key", e.optString("ie_key", e.optString("extractor", "")));
        String id = e.optString("id", null);
        String url = e.optString("webpage_url", e.optString("url", ""));
        if (!url.startsWith("http") && id != null) url = "https://www.youtube.com/watch?v=" + id;
        JSONObject o = new JSONObject();
        o.put("id", id).put("title", e.optString("title", "بدون عنوان")).put("url", url)
                .put("thumbnail", pickThumb(e)).put("site", site).put("embed", embedUrl(site, id));
        if (e.has("duration") && !e.isNull("duration")) o.put("duration", e.optDouble("duration"));
        String up = e.optString("uploader", e.optString("channel", ""));
        if (!up.isEmpty()) o.put("uploader", up);
        if (e.has("view_count") && !e.isNull("view_count")) o.put("views", e.optLong("view_count"));
        return o;
    }

    // ------------------------------------------------------------------ endpoints
    private JSONObject status() throws Exception {
        return new JSONObject()
                .put("local", true)
                .put("platform", "android")
                .put("phone_url", "")
                .put("folder", storage.folderLabel())
                .put("ffmpeg", true)
                .put("version", App.ytdlpVersion(ctx))
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("update_ready", false)
                .put("updated", App.justUpdated);
    }

    private Response search(String q, String nStr) throws Exception {
        if (q.isEmpty()) return json(Response.Status.BAD_REQUEST, err("اكتب شيئًا للبحث عنه"));
        int n = 20;
        try { n = Math.max(1, Math.min(50, Integer.parseInt(nStr))); } catch (Exception ignored) {}
        YoutubeDLRequest r = baseRequest("ytsearch" + n + ":" + q);
        r.addOption("--flat-playlist");
        r.addOption("-J");
        YoutubeDLResponse res = run(r, null, null);
        JSONObject root = new JSONObject(res.getOut());
        JSONArray entries = root.optJSONArray("entries");
        JSONArray out = new JSONArray();
        if (entries != null) for (int i = 0; i < entries.length(); i++) {
            JSONObject e = entries.optJSONObject(i);
            if (e == null) continue;
            JSONObject it = simplify(e);
            it.put("site", "Youtube");
            String id = e.optString("id", "");
            it.put("embed", "https://www.youtube-nocookie.com/embed/" + id + "?autoplay=1");
            if (it.isNull("thumbnail") || it.optString("thumbnail").isEmpty())
                it.put("thumbnail", "https://i.ytimg.com/vi/" + id + "/hqdefault.jpg");
            out.put(it);
        }
        return json(Response.Status.OK, new JSONObject().put("results", out));
    }

    private Response info(String url) throws Exception {
        if (url.isEmpty()) return json(Response.Status.BAD_REQUEST, err("ضع رابط الفيديو"));
        YoutubeDLRequest r = baseRequest(url);
        r.addOption("-J");
        YoutubeDLResponse res = run(r, null, null);
        JSONObject info = new JSONObject(res.getOut());
        if ("playlist".equals(info.optString("_type")) && info.optJSONArray("entries") != null
                && info.optJSONArray("entries").length() > 0) info = info.optJSONArray("entries").getJSONObject(0);
        TreeSet<Integer> hs = new TreeSet<>(Collections.reverseOrder());
        JSONArray fs = info.optJSONArray("formats");
        if (fs != null) for (int i = 0; i < fs.length(); i++) {
            JSONObject f = fs.optJSONObject(i);
            if (f != null && f.optInt("height", 0) > 0) hs.add(f.optInt("height"));
        }
        JSONObject o = simplify(info);
        o.put("heights", new JSONArray(new ArrayList<>(hs)));
        o.put("url", info.optString("webpage_url", url));
        return json(Response.Status.OK, o);
    }

    /** رابط مباشر قابل للتشغيل (فيديو + صوت في ملف واحد) لمعاينة الفيديو داخل التطبيق. */
    private Response stream(String url) throws Exception {
        if (url.isEmpty()) return json(Response.Status.BAD_REQUEST, err("ضع رابط الفيديو"));
        YoutubeDLRequest r = baseRequest(url);
        r.addOption("-f", "b[ext=mp4][vcodec!=none][acodec!=none][height<=720]/b[vcodec!=none][acodec!=none]/b");
        r.addOption("-g");
        String out = run(r, null, null).getOut().trim();
        String src = out.isEmpty() ? "" : out.split("\n")[0].trim();
        if (!src.startsWith("http")) return json(Response.Status.INTERNAL_ERROR, err("تعذّرت المعاينة"));
        return json(Response.Status.OK, new JSONObject().put("src", src));
    }

    private static Double parseTime(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        if (v instanceof Number) return Math.max(0, ((Number) v).doubleValue());
        String s = v.toString().trim().replace("،", ":");
        if (s.isEmpty()) return null;
        double total = 0;
        for (String p : s.split(":")) total = total * 60 + (p.isEmpty() ? 0 : Double.parseDouble(p));
        return Math.max(0, total);
    }

    private Response download(JSONObject b) throws Exception {
        String url = b.optString("url", "").trim();
        if (url.isEmpty()) return json(Response.Status.BAD_REQUEST, err("لا يوجد رابط"));
        Double start, end;
        try { start = parseTime(b.opt("start")); end = parseTime(b.opt("end")); }
        catch (Exception e) { return json(Response.Status.BAD_REQUEST, err("صيغة الوقت غير صحيحة. اكتبها مثل 1:30")); }
        if (start != null && start == 0) start = end == null ? null : 0.0;
        if (start != null && end != null && end <= start)
            return json(Response.Status.BAD_REQUEST, err("وقت النهاية يجب أن يكون بعد وقت البداية"));
        Job j = new Job();
        j.id = UUID.randomUUID().toString().substring(0, 10);
        j.url = url;
        j.kind = "audio".equals(b.optString("kind")) ? "audio" : "video";
        j.quality = b.optString("quality", "best");
        j.title = b.optString("title", url);
        j.thumbnail = b.isNull("thumbnail") ? null : b.optString("thumbnail", null);
        j.start = start;
        j.end = end;
        j.ask = b.optBoolean("ask", false);
        jobs.put(j.id, j);
        DownloadService.jobStarted(ctx);
        new Thread(() -> { try { runJob(j); } finally { DownloadService.jobFinished(ctx); } }).start();
        return json(Response.Status.OK, new JSONObject().put("id", j.id));
    }

    private static final Map<String, String> FORMATS = Map.of(
            "best", "bv*[vcodec^=avc1]+ba[ext=m4a]/bv*+ba/b",
            "1080", "bv*[vcodec^=avc1][height<=1080]+ba[ext=m4a]/bv*[height<=1080]+ba/b[height<=1080]/b",
            "720", "bv*[vcodec^=avc1][height<=720]+ba[ext=m4a]/bv*[height<=720]+ba/b[height<=720]/b",
            "480", "bv*[vcodec^=avc1][height<=480]+ba[ext=m4a]/bv*[height<=480]+ba/b[height<=480]/b",
            "360", "bv*[vcodec^=avc1][height<=360]+ba[ext=m4a]/bv*[height<=360]+ba/b[height<=360]/b");

    private static String fmtTime(double sec) {
        long s = Math.round(sec);
        long h = s / 3600, m = s % 3600 / 60, x = s % 60;
        return h > 0 ? String.format("%d-%02d-%02d", h, m, x) : String.format("%d-%02d", m, x);
    }

    private static final Pattern SPEED = Pattern.compile("at\\s+([\\d.]+)\\s*([KMG]?i?B)/s");

    private void runJob(Job j) {
        File dir = new File(ctx.getCacheDir(), "dl/" + j.id);
        dir.mkdirs();
        try {
            String suffix = "";
            if (j.start != null || j.end != null)
                suffix = " (مقطع " + fmtTime(j.start == null ? 0 : j.start) + "-" + (j.end != null ? fmtTime(j.end) : "النهاية") + ")";
            YoutubeDLRequest r = baseRequest(j.url);
            r.addOption("-o", new File(dir, "%(title).80B [%(id)s]" + suffix + ".%(ext)s").getAbsolutePath());
            r.addOption("--no-mtime");
            r.addOption("--newline");
            if ("audio".equals(j.kind)) {
                r.addOption("-f", "ba[ext=m4a]/ba/b");
                r.addOption("-x");
                r.addOption("--audio-format", "mp3");
                r.addOption("--audio-quality", "192K");
                j.parts = 1;
            } else {
                String f = FORMATS.get(j.quality);
                r.addOption("-f", f == null ? FORMATS.get("best") : f);
                r.addOption("--merge-output-format", "mp4");
                j.parts = 2;
            }
            if (j.start != null || j.end != null) {
                r.addOption("--download-sections", "*" + (j.start == null ? 0 : j.start) + "-" + (j.end == null ? "inf" : String.valueOf(j.end)));
                r.addOption("--force-keyframes-at-cuts");
                j.parts = 1;
            }
            final double[] lastPct = {0};
            run(r, j.id, (progress, eta, line) -> {
                if (line != null) {
                    if (line.contains("[download] Destination:") && lastPct[0] > 0) { j.part++; lastPct[0] = 0; }
                    if (line.startsWith("[Merger]") || line.startsWith("[ExtractAudio]") || line.startsWith("[VideoConvertor]")) j.status = "processing";
                    Matcher m = SPEED.matcher(line);
                    if (m.find()) {
                        double v = Double.parseDouble(m.group(1));
                        String u = m.group(2);
                        double mult = u.startsWith("G") ? 1 << 30 : u.startsWith("M") ? 1 << 20 : u.startsWith("K") ? 1 << 10 : 1;
                        j.speed = v * mult;
                    }
                }
                if (progress != null && progress > 0 && !"processing".equals(j.status)) {
                    lastPct[0] = progress;
                    j.status = "downloading";
                    j.percent = Math.round(Math.min(99, (Math.min(j.part, j.parts - 1) * 100 + progress) / j.parts) * 10) / 10.0;
                    j.eta = eta != null && eta > 0 ? eta : null;
                }
                return kotlin.Unit.INSTANCE;
            });
            File[] files = dir.listFiles((d, name) -> !name.endsWith(".part") && !name.endsWith(".ytdl"));
            File result = null;
            if (files != null) for (File f : files) if (result == null || f.length() > result.length()) result = f;
            if (result == null) throw new Exception("لم يتم العثور على الملف بعد التحميل");
            j.status = "processing";
            Storage.Saved saved = storage.save(result);
            j.uri = saved.uri;
            j.filename = saved.name;
            j.mime = saved.mime;
            j.size = saved.size;
            j.folder = saved.folder;
            j.percent = 100;
            j.status = "done";
        } catch (Throwable e) {
            j.status = "error";
            j.error = friendlyError(e);
        } finally {
            Storage.deleteRecursive(dir);
        }
    }

    private Response jobsList() throws Exception {
        List<Job> list = new ArrayList<>(jobs.values());
        list.sort((a, b) -> Long.compare(b.created, a.created));
        JSONArray arr = new JSONArray();
        for (Job j : list) arr.put(j.toJson());
        return json(Response.Status.OK, new JSONObject().put("jobs", arr));
    }

    private Response serveFile(String id) throws Exception {
        Job j = jobs.get(id);
        if (j == null || j.uri == null) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "404");
        InputStream in = ctx.getContentResolver().openInputStream(j.uri);
        Response r = newChunkedResponse(Response.Status.OK, j.mime, in);
        r.addHeader("Content-Disposition", "attachment; filename*=UTF-8''" + Uri.encode(j.filename));
        return r;
    }

    private Response openFolder(JSONObject b) throws Exception {
        Job j = jobs.get(b.optString("id", ""));
        if (j != null && j.uri != null) MainActivity.openFile(j.uri, j.mime);
        else MainActivity.openDownloads(storage);
        return json(Response.Status.OK, new JSONObject().put("ok", true));
    }

    private Response chooseFolder(JSONObject b) throws Exception {
        if (b.optBoolean("reset")) {
            storage.setTree(null);
            return json(Response.Status.OK, new JSONObject().put("folder", storage.folderLabel()));
        }
        Uri tree = MainActivity.pickFolder();
        if (tree == null)
            return json(Response.Status.OK, new JSONObject().put("folder", storage.folderLabel()).put("cancelled", true));
        storage.setTree(tree);
        return json(Response.Status.OK, new JSONObject().put("folder", storage.folderLabel()));
    }

    private Response saveAs(JSONObject b) throws Exception {
        Job j = jobs.get(b.optString("id", ""));
        if (j == null || j.uri == null) return json(Response.Status.NOT_FOUND, err("الملف غير موجود"));
        Uri dest = MainActivity.createDocument(j.filename, j.mime);
        if (dest == null) return json(Response.Status.OK, new JSONObject().put("cancelled", true));
        storage.copy(j.uri, dest);
        String label = Storage.labelOf(ctx, dest);
        if (b.optBoolean("move")) {
            storage.delete(j.uri);
            j.uri = dest;
            j.folder = label;
        }
        return json(Response.Status.OK, new JSONObject().put("path", label));
    }

    /** للتجربة من الأدوات: بايتات من جسم الطلب */
    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int r;
        while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
        return bo.toByteArray();
    }
}
