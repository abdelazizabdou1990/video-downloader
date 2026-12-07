package com.abdelaziz.videodownloader;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;

import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class App extends Application {
    private static final CountDownLatch READY = new CountDownLatch(1);
    static volatile String initError;
    static volatile boolean justUpdated;
    static int port;
    static ApiServer server;
    /** يمنع تشغيل yt-dlp أثناء استبدال ملفه بالتحديث (قراءة = تشغيل، كتابة = تحديث). */
    static final ReentrantReadWriteLock YTDLP_LOCK = new ReentrantReadWriteLock();

    @Override
    public void onCreate() {
        super.onCreate();
        setupFfmpegPath();
        startServer();
        new Thread(() -> {
            try {
                repairBrokenPackages();
                YoutubeDL.getInstance().init(this);
                FFmpeg.getInstance().init(this);
            } catch (Throwable e) {
                initError = String.valueOf(e.getMessage());
            } finally {
                READY.countDown();
            }
            if (initError == null) updateIfNeeded();
        }).start();
    }

    /**
     * yt-dlp يبحث عن برنامج اسمه «ffmpeg» في PATH (خصوصًا لقص المقاطع)، والمكتبة تضعه باسم libffmpeg.so.
     * ننشئ مجلدًا فيه روابط بالأسماء القياسية ونضيفه إلى PATH قبل تشغيل أي عملية.
     */
    private void setupFfmpegPath() {
        try {
            String nat = getApplicationInfo().nativeLibraryDir;
            java.io.File bin = new java.io.File(getFilesDir(), "ffbin");
            bin.mkdirs();
            for (String[] p : new String[][]{{"ffmpeg", "libffmpeg.so"}, {"ffprobe", "libffprobe.so"}}) {
                java.io.File link = new java.io.File(bin, p[0]);
                java.io.File target = new java.io.File(nat, p[1]);
                //noinspection ResultOfMethodCallIgnored
                link.delete(); // مسار مجلد المكتبات يتغير بعد كل تحديث للتطبيق
                if (target.exists()) android.system.Os.symlink(target.getAbsolutePath(), link.getAbsolutePath());
            }
            String path = System.getenv("PATH");
            android.system.Os.setenv("PATH", bin.getAbsolutePath() + ":" + (path == null ? "/system/bin" : path), true);
        } catch (Throwable ignored) {}
    }

    /** إذا انقطع فك ضغط python/ffmpeg في أول تشغيل (مثلًا أُغلق التطبيق) نحذفه ليُعاد فكّه بشكل سليم. */
    private void repairBrokenPackages() {
        java.io.File pk = new java.io.File(getNoBackupFilesDir(), "youtubedl-android/packages");
        for (String name : new String[]{"python", "ffmpeg"}) {
            java.io.File dir = new java.io.File(pk, name);
            if (dir.exists() && hasEmptyLibrary(dir)) Storage.deleteRecursive(dir);
        }
    }

    private static boolean hasEmptyLibrary(java.io.File f) {
        try {
            if (java.nio.file.Files.isSymbolicLink(f.toPath())) return false;
            if (f.isDirectory()) {
                java.io.File[] kids = f.listFiles();
                if (kids != null) for (java.io.File k : kids) if (hasEmptyLibrary(k)) return true;
                return false;
            }
            return f.getName().contains(".so") && f.length() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void startServer() {
        for (int p = 8765; p < 8800; p++) {
            try {
                ApiServer s = new ApiServer(this, p);
                s.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, true);
                server = s;
                port = p;
                return;
            } catch (Exception ignored) {}
        }
    }

    /** تحديث yt-dlp (مرة كل 12 ساعة) حتى يبقى التحميل يعمل مع تغييرات يوتيوب والمواقع. */
    private void updateIfNeeded() {
        SharedPreferences sp = getSharedPreferences("settings", MODE_PRIVATE);
        long last = sp.getLong("last_update_check", 0);
        if (System.currentTimeMillis() - last < 12L * 3600 * 1000) return;
        YTDLP_LOCK.writeLock().lock();
        try {
            YoutubeDL.UpdateStatus st = YoutubeDL.getInstance().updateYoutubeDL(this, YoutubeDL.UpdateChannel._STABLE);
            justUpdated = st == YoutubeDL.UpdateStatus.DONE;
            sp.edit().putLong("last_update_check", System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {
        } finally {
            YTDLP_LOCK.writeLock().unlock();
        }
    }

    static void awaitReady() throws InterruptedException {
        READY.await(5, TimeUnit.MINUTES);
    }

    static String ytdlpVersion(Context c) {
        try {
            String v = YoutubeDL.getInstance().versionName(c);
            return v == null ? "" : v;
        } catch (Throwable e) {
            return "";
        }
    }
}
