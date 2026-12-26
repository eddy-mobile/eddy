package app.eddy;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Prepares an unsigned APK and signs it on the device with the user's key. */
public final class ApkSigning {

    public static final class Meta {
        public String packageName;
        public long versionCode;
        public String versionName;
        public int minSdk;
        public int targetSdk;
        public String label;

        @Override public String toString() {
            return packageName + " v" + versionName + " (versionCode " + versionCode
                    + ", minSdk " + minSdk + ", targetSdk " + targetSdk + ")";
        }
    }

    private ApkSigning() {}

    public static Meta readMeta(Context ctx, File apk) {
        PackageManager pm = ctx.getPackageManager();
        PackageInfo pi = pm.getPackageArchiveInfo(apk.getPath(), 0);
        if (pi == null) throw new IllegalArgumentException("Not a valid APK: " + apk.getName());
        Meta m = new Meta();
        m.packageName = pi.packageName;
        m.versionCode = pi.getLongVersionCode();
        m.versionName = pi.versionName;
        m.minSdk = pi.applicationInfo.minSdkVersion;
        m.targetSdk = pi.applicationInfo.targetSdkVersion;
        pi.applicationInfo.sourceDir = apk.getPath();
        pi.applicationInfo.publicSourceDir = apk.getPath();
        m.label = String.valueOf(pi.applicationInfo.loadLabel(pm));
        return m;
    }

    /**
     * Android 11+ refuses apps targeting API 30+ whose resources.arsc is compressed
     * (or not 4-byte aligned). Build tools normally get this right, but the installer
     * must not depend on it: if the entry is DEFLATED we rewrite the archive with it STORED.
     * Alignment itself is handled by apksig, which aligns STORED entries while signing.
     *
     * @return the file to sign (either the input or a normalized copy)
     */
    public static File normalize(File in, File workDir, Log log) throws Exception {
        boolean needsRewrite = false;
        try (ZipFile zf = new ZipFile(in)) {
            ZipEntry arsc = zf.getEntry("resources.arsc");
            if (arsc != null && arsc.getMethod() != ZipEntry.STORED) {
                needsRewrite = true;
                log.i("resources.arsc is compressed: rewriting the APK with it stored");
            }
        }
        if (!needsRewrite) return in;

        File out = new File(workDir, "normalized.apk");
        try (ZipFile zf = new ZipFile(in);
             ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(out)))) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry src = en.nextElement();
                String name = src.getName();
                if (isSignatureFile(name)) continue; // we sign again anyway
                byte[] data = readAll(zf.getInputStream(src));
                ZipEntry dst = new ZipEntry(name);
                dst.setTime(src.getTime());
                boolean store = name.equals("resources.arsc") || src.getMethod() == ZipEntry.STORED;
                if (store) {
                    CRC32 crc = new CRC32();
                    crc.update(data);
                    dst.setMethod(ZipEntry.STORED);
                    dst.setSize(data.length);
                    dst.setCompressedSize(data.length);
                    dst.setCrc(crc.getValue());
                } else {
                    dst.setMethod(ZipEntry.DEFLATED);
                }
                zos.putNextEntry(dst);
                zos.write(data);
                zos.closeEntry();
            }
        }
        return out;
    }

    private static boolean isSignatureFile(String name) {
        String n = name.toUpperCase(Locale.ROOT);
        if (!n.startsWith("META-INF/")) return false;
        return n.equals("META-INF/MANIFEST.MF") || n.endsWith(".SF") || n.endsWith(".RSA")
                || n.endsWith(".DSA") || n.endsWith(".EC");
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream is = new BufferedInputStream(in)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            return bos.toByteArray();
        }
    }

    /** Signs with apksig (v2 + v3, plus v1 only for minSdk < 24) using the Keystore key. */
    public static void sign(File in, File out, UserKey key, Meta meta, Log log) throws Exception {
        ApkSigner.SignerConfig signer = new ApkSigner.SignerConfig.Builder(
                "USER", key.privateKey, key.certificateChain()).build();
        boolean v1 = meta.minSdk < 24;
        new ApkSigner.Builder(Collections.singletonList(signer))
                .setInputApk(in)
                .setOutputApk(out)
                .setV1SigningEnabled(v1)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setCreatedBy("Eddy")
                .build()
                .sign();
        log.i("Signed with apksig (v1=" + v1 + ", v2=true, v3=true)");
    }

    /** Same checks as `apksigner verify`, run on the device. */
    public static ApkVerifier.Result verify(File apk) throws Exception {
        return new ApkVerifier.Builder(apk).build().verify();
    }

    public static String describe(ApkVerifier.Result r) {
        StringBuilder sb = new StringBuilder();
        sb.append("verified=").append(r.isVerified())
                .append(" v1=").append(r.isVerifiedUsingV1Scheme())
                .append(" v2=").append(r.isVerifiedUsingV2Scheme())
                .append(" v3=").append(r.isVerifiedUsingV3Scheme());
        for (ApkVerifier.IssueWithParams e : r.getAllErrors()) sb.append("\n  error: ").append(e);
        for (ApkVerifier.IssueWithParams w : r.getWarnings()) sb.append("\n  avviso: ").append(w);
        return sb.toString();
    }
}
