package com.abdelaziz.videodownloader;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final int RC_TREE = 11, RC_CREATE = 12, RC_NOTIF = 13;
    private static WeakReference<MainActivity> current = new WeakReference<>(null);

    // نتيجة نوافذ النظام (اختيار مجلد / حفظ باسم) التي ينتظرها الخادم
    private static CountDownLatch pending;
    private static Uri pendingResult;

    private WebView web;
    private FrameLayout root;
    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCallback;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = new WeakReference<>(this);
        getWindow().setStatusBarColor(Color.parseColor("#0f1115"));
        getWindow().setNavigationBarColor(Color.parseColor("#0f1115"));

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0f1115"));
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0f1115"));
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        // الشاشة الكاملة إجبارية في أندرويد 15+: نترك مسافة لشريط الحالة والتنقل
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (fullscreenView == null) {
                android.graphics.Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(b.left, b.top, b.right, b.bottom);
            } else v.setPadding(0, 0, 0, 0);
            return WindowInsets.CONSUMED;
        });

        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true); // للاختبار فقط، لا يعمل في نسخة النشر
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setSupportMultipleWindows(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);
        cm.setCookie(base(), "vd_token=" + ApiServer.TOKEN + "; path=/; SameSite=Strict");
        cm.flush();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("127.0.0.1".equals(u.getHost())) return false;
                if (!req.isForMainFrame()) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (fullscreenView != null) { callback.onCustomViewHidden(); return; }
                fullscreenView = view;
                fullscreenCallback = callback;
                root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                web.setVisibility(View.GONE);
                root.requestApplyInsets();
            }

            @Override
            public void onHideCustomView() { exitFullscreen(); }
        });
        web.setDownloadListener((url, ua, cd, mime, len) -> { /* الملفات تُحفظ تلقائيًا على الجهاز */ });

        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(0, this::handleBack);
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, RC_NOTIF);
        }

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(base() + "/" + sharedQuery(getIntent()));
    }

    private static String base() { return "http://127.0.0.1:" + App.port; }

    /** يستخرج الرابط من «مشاركة» يوتيوب/تيك توك ويعيده كـ ?url=... */
    private static String sharedQuery(Intent i) {
        if (i == null || !Intent.ACTION_SEND.equals(i.getAction())) return "";
        String text = i.getStringExtra(Intent.EXTRA_TEXT);
        if (text == null) return "";
        Matcher m = Pattern.compile("https?://\\S+").matcher(text);
        String val = m.find() ? m.group() : text.trim();
        return "?url=" + Uri.encode(val);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String q = sharedQuery(intent);
        if (!q.isEmpty() && web != null) web.loadUrl(base() + "/" + q);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    private void exitFullscreen() {
        if (fullscreenView == null) return;
        root.removeView(fullscreenView);
        fullscreenView = null;
        web.setVisibility(View.VISIBLE);
        if (fullscreenCallback != null) fullscreenCallback.onCustomViewHidden();
        root.requestApplyInsets();
    }

    private void handleBack() {
        if (fullscreenView != null) { exitFullscreen(); return; }
        // أغلق نافذة المعاينة أو لوحة التحميلات إن كانت مفتوحة، وإلا اخرج من التطبيق
        web.evaluateJavascript(
                "(function(){var d=document.querySelector('dialog[open]');if(d){d.close();return 1;}" +
                "var w=document.getElementById('drawer');if(w&&w.classList.contains('open')){w.classList.remove('open');return 1;}return 0;})()",
                r -> { if (!"1".equals(r)) moveTaskToBack(true); });
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() { handleBack(); }

    @Override
    protected void onDestroy() {
        if (current.get() == this) current = new WeakReference<>(null);
        super.onDestroy();
    }

    // ------------------------------------------------------------------ نوافذ النظام للخادم
    private static Uri waitForResult(Intent intent, int rc) throws Exception {
        MainActivity a = current.get();
        if (a == null) throw new Exception("افتح التطبيق أولًا");
        synchronized (MainActivity.class) {
            pending = new CountDownLatch(1);
            pendingResult = null;
            a.runOnUiThread(() -> {
                try { a.startActivityForResult(intent, rc); }
                catch (Exception e) { pending.countDown(); }
            });
            pending.await(10, TimeUnit.MINUTES);
            return pendingResult;
        }
    }

    @Override
    protected void onActivityResult(int rc, int result, Intent data) {
        super.onActivityResult(rc, result, data);
        if (rc != RC_TREE && rc != RC_CREATE) return;
        Uri u = result == RESULT_OK && data != null ? data.getData() : null;
        if (u != null && rc == RC_TREE) {
            try {
                getContentResolver().takePersistableUriPermission(u,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
        }
        pendingResult = u;
        if (pending != null) pending.countDown();
    }

    static Uri pickFolder() throws Exception {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        return waitForResult(i, RC_TREE);
    }

    static Uri createDocument(String name, String mime) throws Exception {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType(mime);
        i.putExtra(Intent.EXTRA_TITLE, name);
        return waitForResult(i, RC_CREATE);
    }

    static void openFile(Uri uri, String mime) {
        MainActivity a = current.get();
        if (a == null) return;
        a.runOnUiThread(() -> {
            Intent v = new Intent(Intent.ACTION_VIEW);
            v.setDataAndType(uri, mime);
            v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try { a.startActivity(Intent.createChooser(v, "فتح باستخدام")); }
            catch (Exception e) { Toast.makeText(a, "لا يوجد تطبيق لفتح هذا الملف", Toast.LENGTH_SHORT).show(); }
        });
    }

    static void openDownloads(Storage storage) {
        MainActivity a = current.get();
        if (a == null) return;
        a.runOnUiThread(() -> {
            Uri tree = storage.getTree();
            if (tree != null) {
                try {
                    Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
                    Intent v = new Intent(Intent.ACTION_VIEW);
                    v.setDataAndType(doc, DocumentsContract.Document.MIME_TYPE_DIR);
                    v.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    a.startActivity(v);
                    return;
                } catch (Exception ignored) {}
            }
            try { a.startActivity(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)); }
            catch (Exception e) { Toast.makeText(a, "افتح تطبيق «الملفات» ثم مجلد التنزيلات", Toast.LENGTH_LONG).show(); }
        });
    }

    static String readClipboard() throws Exception {
        MainActivity a = current.get();
        if (a == null) return "";
        final String[] out = {""};
        CountDownLatch l = new CountDownLatch(1);
        a.runOnUiThread(() -> {
            try {
                ClipboardManager cb = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
                ClipData cd = cb.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0) {
                    CharSequence t = cd.getItemAt(0).coerceToText(a);
                    out[0] = t == null ? "" : t.toString();
                }
            } catch (Exception ignored) {}
            l.countDown();
        });
        l.await(5, TimeUnit.SECONDS);
        return out[0];
    }
}
