package com.abdelaziz.videodownloader;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import androidx.documentfile.provider.DocumentFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/** حفظ الملفات النهائية: في «التنزيلات/محمل الفيديوهات» أو في مجلد يختاره المستخدم. */
public class Storage {
    public static final String SUBFOLDER = "محمل الفيديوهات";
    private final Context ctx;
    private final SharedPreferences prefs;

    public static class Saved {
        Uri uri;
        String name, mime, folder;
        long size;
    }

    public Storage(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    public Uri getTree() {
        String t = prefs.getString("tree", null);
        if (t == null) return null;
        Uri u = Uri.parse(t);
        for (UriPermission p : ctx.getContentResolver().getPersistedUriPermissions())
            if (p.getUri().equals(u) && p.isWritePermission()) return u;
        return null; // فقدنا الصلاحية: نرجع للمجلد الافتراضي
    }

    public void setTree(Uri tree) {
        if (tree == null) prefs.edit().remove("tree").apply();
        else prefs.edit().putString("tree", tree.toString()).apply();
    }

    public String folderLabel() {
        Uri t = getTree();
        if (t == null) return Environment.DIRECTORY_DOWNLOADS + "/" + SUBFOLDER;
        return treeLabel(t);
    }

    static String treeLabel(Uri tree) {
        try {
            String id = DocumentsContract.getTreeDocumentId(tree);
            return prettyDocId(id);
        } catch (Exception e) {
            return tree.getLastPathSegment();
        }
    }

    private static String prettyDocId(String id) {
        int i = id.indexOf(':');
        String vol = i >= 0 ? id.substring(0, i) : "";
        String path = i >= 0 ? id.substring(i + 1) : id;
        String prefix = "primary".equals(vol) ? "" : (vol.isEmpty() ? "" : "[" + vol + "] ");
        return prefix + (path.isEmpty() ? "الذاكرة الداخلية" : path);
    }

    static String labelOf(Context ctx, Uri doc) {
        try {
            if (DocumentsContract.isDocumentUri(ctx, doc)) return prettyDocId(DocumentsContract.getDocumentId(doc));
        } catch (Exception ignored) {}
        String n = displayName(ctx, doc);
        return n != null ? n : doc.toString();
    }

    static String displayName(Context ctx, Uri uri) {
        try (Cursor c = ctx.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        return null;
    }

    static String mimeOf(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a")) return "audio/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".opus") || n.endsWith(".ogg")) return "audio/ogg";
        return "application/octet-stream";
    }

    public Saved save(File f) throws Exception {
        Saved s = new Saved();
        s.name = f.getName();
        s.mime = mimeOf(s.name);
        s.size = f.length();
        ContentResolver cr = ctx.getContentResolver();
        Uri tree = getTree();
        if (tree != null) {
            DocumentFile dir = DocumentFile.fromTreeUri(ctx, tree);
            DocumentFile out = dir == null ? null : dir.createFile(s.mime, s.name);
            if (out == null) throw new Exception("تعذّر الحفظ في المجلد المختار. اختر مجلدًا آخر.");
            try (InputStream in = new FileInputStream(f); OutputStream os = cr.openOutputStream(out.getUri())) {
                copyStream(in, os);
            }
            s.uri = out.getUri();
            String real = out.getName();
            if (real != null) s.name = real;
            s.folder = treeLabel(tree);
            return s;
        }
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, s.name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, s.mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + SUBFOLDER);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("تعذّر الحفظ في مجلد التنزيلات");
        try (InputStream in = new FileInputStream(f); OutputStream os = cr.openOutputStream(uri)) {
            copyStream(in, os);
        }
        v.clear();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(uri, v, null, null);
        String real = displayName(ctx, uri);
        if (real != null) s.name = real;
        s.uri = uri;
        s.folder = Environment.DIRECTORY_DOWNLOADS + "/" + SUBFOLDER;
        return s;
    }

    public void copy(Uri src, Uri dst) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        try (InputStream in = cr.openInputStream(src); OutputStream os = cr.openOutputStream(dst, "wt")) {
            copyStream(in, os);
        }
    }

    public void delete(Uri uri) {
        try {
            if (DocumentsContract.isDocumentUri(ctx, uri)) DocumentsContract.deleteDocument(ctx.getContentResolver(), uri);
            else ctx.getContentResolver().delete(uri, null, null);
        } catch (Exception ignored) {}
    }

    static void copyStream(InputStream in, OutputStream os) throws Exception {
        if (in == null || os == null) throw new Exception("تعذّر فتح الملف");
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
    }

    static void deleteRecursive(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
