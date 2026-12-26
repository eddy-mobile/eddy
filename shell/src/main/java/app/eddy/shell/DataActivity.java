package app.eddy.shell;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Exports or imports the app's own data (WebView storage, files, preferences) as a zip, on Eddy's request.
 * Eddy picks the document and passes it with a one-time URI grant; only Eddy may call (startActivityForResult
 * gives the caller's package). Runs in its own process: the app's main process is stopped first, so the
 * WebView is not writing while the data is copied or replaced. No UI.
 */
public class DataActivity extends Activity {
    static final String EDDY = "app.eddy";
    static final String EXPORT = "app.eddy.shell.EXPORT_DATA", IMPORT = "app.eddy.shell.IMPORT_DATA";
    static final String MARKER = "eddy-data.json";
    /** Not data: rebuilt by Android or the WebView. */
    private static final Set<String> SKIP_TOP = new HashSet<>(Arrays.asList("cache", "code_cache", "lib", "no_backup"));
    private static final Set<String> SKIP_ANY = new HashSet<>(Arrays.asList("Cache", "Code Cache", "GPUCache",
            "ShaderCache", "GrShaderCache", "Crashpad", "blob_storage"));

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent in = getIntent();
        Uri uri = in.getData();
        String action = in.getAction();
        if (!EDDY.equals(getCallingPackage()) || uri == null || !(EXPORT.equals(action) || IMPORT.equals(action))) {
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        new Thread(() -> {
            Intent result = new Intent();
            int code = RESULT_OK;
            try {
                stopMainProcess();
                if (EXPORT.equals(action)) result.putExtra("files", export(uri));
                else result.putExtra("files", importData(uri));
            } catch (Exception e) {
                code = RESULT_FIRST_USER;
                result.putExtra("error", e.getMessage() != null ? e.getMessage() : e.toString());
            }
            int c = code;
            runOnUiThread(() -> {
                setResult(c, result);
                finish();
            });
        }).start();
    }

    private void stopMainProcess() {
        ActivityManager am = getSystemService(ActivityManager.class);
        if (am.getRunningAppProcesses() == null) return;
        for (ActivityManager.RunningAppProcessInfo p : am.getRunningAppProcesses()) {
            if (p.pid != Process.myPid() && p.uid == Process.myUid()) Process.killProcess(p.pid);
        }
        try {
            Thread.sleep(300);
        } catch (InterruptedException ignored) {
        }
    }

    private File root() {
        return getDataDir();
    }

    private static boolean skip(File f, int depth) {
        return depth == 0 ? SKIP_TOP.contains(f.getName()) : SKIP_ANY.contains(f.getName());
    }

    private int export(Uri uri) throws Exception {
        int[] n = {0};
        try (OutputStream os = getContentResolver().openOutputStream(uri, "wt");
             ZipOutputStream zip = new ZipOutputStream(os)) {
            JSONObject m = new JSONObject();
            m.put("package", getPackageName());
            m.put("versionCode", getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode());
            m.put("created", System.currentTimeMillis());
            zip.putNextEntry(new ZipEntry(MARKER));
            zip.write(m.toString(2).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            File[] top = root().listFiles();
            if (top != null) for (File f : top) add(zip, f, f.getName(), 0, n);
        }
        return n[0];
    }

    private void add(ZipOutputStream zip, File f, String name, int depth, int[] n) throws IOException {
        if (skip(f, depth) || name.equals(MARKER)) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) add(zip, k, name + "/" + k.getName(), depth + 1, n);
            return;
        }
        if (!f.isFile()) return;
        zip.putNextEntry(new ZipEntry(name));
        try (InputStream is = new FileInputStream(f)) {
            copy(is, zip);
        }
        zip.closeEntry();
        n[0]++;
    }

    private int importData(Uri uri) throws Exception {
        // Read the marker first, so a wrong archive changes nothing.
        try (InputStream is = getContentResolver().openInputStream(uri); ZipInputStream zip = new ZipInputStream(is)) {
            ZipEntry e = zip.getNextEntry();
            if (e == null || !MARKER.equals(e.getName())) throw new IOException("Not an Eddy data archive");
            JSONObject m = new JSONObject(readText(zip));
            if (!getPackageName().equals(m.optString("package"))) throw new IOException("This archive belongs to another app");
        }
        File base = root().getCanonicalFile();
        File[] top = base.listFiles();
        if (top != null) for (File f : top) if (!skip(f, 0)) delete(f);
        int n = 0;
        try (InputStream is = getContentResolver().openInputStream(uri); ZipInputStream zip = new ZipInputStream(is)) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                if (e.isDirectory() || MARKER.equals(e.getName())) continue;
                File out = new File(base, e.getName()).getCanonicalFile();
                if (!out.getPath().startsWith(base.getPath() + File.separator)) throw new IOException("Bad entry " + e.getName());
                String rel = out.getPath().substring(base.getPath().length() + 1);
                if (SKIP_TOP.contains(rel.split("/")[0])) continue;
                out.getParentFile().mkdirs();
                try (OutputStream os = new FileOutputStream(out)) {
                    copy(zip, os);
                }
                n++;
            }
        }
        return n;
    }

    private static void delete(File f) {
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) delete(k);
        f.delete();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        for (int r; (r = in.read(buf)) > 0; ) out.write(buf, 0, r);
    }

    private static String readText(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        copy(in, b);
        return b.toString("UTF-8");
    }
}
