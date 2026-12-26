package app.eddy;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;

import com.android.apksig.ApkVerifier;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** receive → sign on device → verify → install. */
public final class Pipeline {
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    private Pipeline() {}

    public static void runAsync(Context ctx, Uri source) {
        Context app = ctx.getApplicationContext();
        EXEC.execute(() -> run(app, source));
    }

    private static void run(Context ctx, Uri source) {
        Log log = Log.get(ctx);
        long t0 = System.currentTimeMillis();
        try {
            File work = new File(ctx.getCacheDir(), "work-" + t0);
            if (!work.mkdirs()) throw new IllegalStateException("mkdir " + work);

            // 1. Receive
            File unsigned = new File(work, "unsigned.apk");
            fetch(ctx, source, unsigned);
            long t1 = System.currentTimeMillis();
            log.i("Received " + source + " (" + unsigned.length() / 1024 + " KiB) in " + (t1 - t0) + " ms");

            ApkSigning.Meta meta = ApkSigning.readMeta(ctx, unsigned);
            log.i("APK: " + meta + " «" + meta.label + "»");
            ApkVerifier.Result pre = ApkSigning.verify(unsigned);
            if (pre.isVerified()) log.i("Note: the APK was already signed; re-signing it with the user key");

            // 2. Key
            UserKey key = UserKey.loadOrCreate(ctx, log);

            // 3. Prepare + sign
            File toSign = ApkSigning.normalize(unsigned, work, log);
            File signed = new File(work, "signed.apk");
            ApkSigning.sign(toSign, signed, key, meta, log);
            long t2 = System.currentTimeMillis();
            log.i("Signed in " + (t2 - t1) + " ms");

            // 4. Verify (same checks as `apksigner verify`)
            ApkVerifier.Result res = ApkSigning.verify(signed);
            log.i("apksig verification: " + ApkSigning.describe(res));
            if (!res.isVerified()) throw new IllegalStateException("Signed APK is not valid");

            // Keep a copy for inspection from the dev machine (adb run-as … cat).
            File keep = new File(ctx.getFilesDir(), "signed/" + meta.packageName + "-" + meta.versionCode + ".apk");
            keep.getParentFile().mkdirs();
            Files.copy(signed.toPath(), keep.toPath(), StandardCopyOption.REPLACE_EXISTING);

            describeExisting(ctx, meta, key, log);

            // 5. Install
            SessionInstaller.install(ctx, signed, meta, log);
            log.i("Total time to commit: " + (System.currentTimeMillis() - t0) + " ms");
            deleteRecursive(work);
        } catch (Throwable t) {
            log.e("Pipeline failed for " + source, t);
        }
    }

    /** Signs an unsigned APK with the user's key and starts the install. Returns the session id. */
    public static int signAndInstall(Context ctx, File unsigned, File work) throws Exception {
        return signAndInstall(ctx, unsigned, work, false, false);
    }

    /**
     * askUser: Android asks the user to confirm even an update (APKs from elsewhere).
     * byAssistant: started by an assistant, so a silent update is announced with a notification.
     */
    public static int signAndInstall(Context ctx, File unsigned, File work, boolean askUser, boolean byAssistant)
            throws Exception {
        Log log = Log.get(ctx);
        ApkSigning.Meta meta = ApkSigning.readMeta(ctx, unsigned);
        UserKey key = UserKey.loadOrCreate(ctx, log);
        File toSign = ApkSigning.normalize(unsigned, work, log);
        File signed = new File(work, "signed.apk");
        ApkSigning.sign(toSign, signed, key, meta, log);
        ApkVerifier.Result res = ApkSigning.verify(signed);
        if (!res.isVerified()) throw new IllegalStateException("Signed APK is not valid: " + ApkSigning.describe(res));
        log.i("Signed and verified " + meta);
        return SessionInstaller.install(ctx, signed, meta, log, askUser, byAssistant);
    }

    private static void describeExisting(Context ctx, ApkSigning.Meta meta, UserKey key, Log log) {
        PackageManager pm = ctx.getPackageManager();
        try {
            PackageInfo cur = pm.getPackageInfo(meta.packageName, 0);
            boolean same = pm.hasSigningCertificate(meta.packageName, key.certificate.getEncoded(),
                    PackageManager.CERT_INPUT_RAW_X509);
            log.i("Installed versionCode " + cur.getLongVersionCode() + " → update"
                    + (same ? " (same user key)" : " — WARNING: signed with another key, the update will fail"));
        } catch (PackageManager.NameNotFoundException e) {
            log.i("First install of " + meta.packageName);
        } catch (Exception e) {
            log.e("Checking the installed version failed", e);
        }
    }

    private static void fetch(Context ctx, Uri src, File dst) throws Exception {
        String scheme = src.getScheme();
        if ("http".equals(scheme) || "https".equals(scheme)) {
            HttpURLConnection c = (HttpURLConnection) new URL(src.toString()).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            if (c.getResponseCode() != 200) throw new IllegalStateException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                copy(in, dst);
            } finally {
                c.disconnect();
            }
        } else if ("file".equals(scheme)) {
            try (InputStream in = new FileInputStream(src.getPath())) {
                copy(in, dst);
            }
        } else {
            try (InputStream in = ctx.getContentResolver().openInputStream(src)) {
                if (in == null) throw new IllegalStateException("Cannot open " + src);
                copy(in, dst);
            }
        }
    }

    private static void copy(InputStream in, File dst) throws Exception {
        try (OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[256 * 1024];
            int r;
            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
        }
    }

    private static void deleteRecursive(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursive(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
