package app.eddy;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Turns the precompiled "shell" APK (assets/shell.apk) into a user app, on the phone,
 * without any compiler: rewrites package / label / version in the binary manifest,
 * replaces the launcher icon and adds the app's web files under assets/www/.
 * The result is UNSIGNED; it then goes through the normal sign + install pipeline.
 */
public final class ShellPackager {
    static final String PLACEHOLDER_PACKAGE = "app.placeholder.eddyshell";
    static final String PLACEHOLDER_LABEL = "EddyShellPlaceholderLabel";
    static final String PLACEHOLDER_VERSION_NAME = "0.0.0-placeholder";
    static final String PERMISSION_SLOT = "app.eddy.shell.SLOT_PERMISSION_";
    static final int PERMISSION_SLOTS = 10;
    static final byte[] ICON_MARKER = "eddy-icon-placeholder".getBytes(StandardCharsets.US_ASCII);

    private ShellPackager() {}

    public static File build(Context ctx, Projects.Project p, File out) throws Exception {
        File shell = new File(ctx.getCacheDir(), "shell.apk");
        try (InputStream in = ctx.getAssets().open("shell.apk")) {
            java.nio.file.Files.copy(in, shell.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        File www = p.wwwDir();
        try (ZipFile zf = new ZipFile(shell);
             ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(out))) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry src = en.nextElement();
                String name = src.getName();
                if (name.startsWith("assets/www/")) continue; // replaced by the user's files
                byte[] data = readAll(zf.getInputStream(src));
                if (name.equals("AndroidManifest.xml")) {
                    java.util.HashMap<String, String> rewrite = new java.util.HashMap<>(Map.of(
                            PLACEHOLDER_PACKAGE, p.packageName,
                            PLACEHOLDER_LABEL, p.name,
                            PLACEHOLDER_VERSION_NAME, p.versionName()));
                    // the permission slots become the Android permissions of the declared features
                    java.util.LinkedHashSet<String> perms = new java.util.LinkedHashSet<>();
                    for (String f : p.permissions) {
                        perms.addAll(java.util.Arrays.asList(Projects.FEATURES.get(f)));
                        rewrite.putAll(Projects.FEATURE_ACTIONS.getOrDefault(f, Map.of()));
                    }
                    int slot = 1;
                    for (String perm : perms) {
                        if (slot > PERMISSION_SLOTS) throw new IllegalStateException("Too many permissions");
                        rewrite.put(PERMISSION_SLOT + slot++, perm);
                    }
                    data = patchManifest(data, rewrite, p.versionCode);
                } else if (name.startsWith("res/") && name.endsWith(".png") && contains(data, ICON_MARKER)) {
                    data = icon(p, www);
                }
                put(zos, name, data, src.getMethod() == ZipEntry.STORED);
            }
            // what the shell needs to know about the app: the declared features
            put(zos, "assets/eddy-app.json", new org.json.JSONObject()
                    .put("features", new org.json.JSONArray(p.permissions)).toString().getBytes(StandardCharsets.UTF_8), false);
            for (String rel : Projects.listFiles(www)) {
                put(zos, "assets/www/" + rel, java.nio.file.Files.readAllBytes(new File(www, rel).toPath()), false);
            }
        }
        return out;
    }

    private static void put(ZipOutputStream zos, String name, byte[] data, boolean stored) throws Exception {
        ZipEntry e = new ZipEntry(name);
        e.setTime(0);
        if (stored) {
            CRC32 crc = new CRC32();
            crc.update(data);
            e.setMethod(ZipEntry.STORED);
            e.setSize(data.length);
            e.setCompressedSize(data.length);
            e.setCrc(crc.getValue());
        } else {
            e.setMethod(ZipEntry.DEFLATED);
        }
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
    }

    // ------------------------------------------------------------------ icon

    /** The launcher icon: the app's own www/icon.png (scaled to 192 px) if it has one, else its initial. */
    static byte[] icon(Projects.Project p, File www) {
        File own = new File(www, "icon.png");
        Bitmap src = own.isFile() ? android.graphics.BitmapFactory.decodeFile(own.getPath()) : null;
        if (src == null) return icon(p.name, p.color);
        Bitmap bmp = Bitmap.createScaledBitmap(src, 192, 192, true);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
        return bos.toByteArray();
    }

    static byte[] icon(String name, int color) {
        int size = 192;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(color);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        p.setTextSize(size * 0.5f);
        String letter = name.trim().isEmpty() ? "?" : name.trim().substring(0, 1).toUpperCase();
        Paint.FontMetrics fm = p.getFontMetrics();
        c.drawText(letter, size / 2f, size / 2f - (fm.ascent + fm.descent) / 2f, p);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
        return bos.toByteArray();
    }

    // ------------------------------------------------------------------ binary XML (AXML)

    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
    private static final int UTF8_FLAG = 1 << 8;
    private static final int SORTED_FLAG = 1;

    /**
     * Replaces whole strings in the manifest string pool and sets versionCode.
     * String indices are preserved, so every chunk that references them stays valid.
     */
    static byte[] patchManifest(byte[] axml, Map<String, String> replace, long versionCode) {
        ByteBuffer in = ByteBuffer.wrap(axml).order(ByteOrder.LITTLE_ENDIAN);
        if (in.getShort(0) != 0x0003) throw new IllegalArgumentException("not a binary XML");
        int poolStart = 8;
        if (in.getShort(poolStart) != RES_STRING_POOL_TYPE) throw new IllegalArgumentException("no string pool");
        int headerSize = in.getShort(poolStart + 2) & 0xffff;
        int poolSize = in.getInt(poolStart + 4);
        int count = in.getInt(poolStart + 8);
        int styleCount = in.getInt(poolStart + 12);
        int flags = in.getInt(poolStart + 16);
        int stringsStart = in.getInt(poolStart + 20);
        if (styleCount != 0) throw new IllegalArgumentException("styled strings not supported");
        boolean utf8 = (flags & UTF8_FLAG) != 0;

        List<String> strings = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int off = poolStart + stringsStart + in.getInt(poolStart + headerSize + i * 4);
            strings.add(utf8 ? readUtf8(in, off) : readUtf16(in, off));
        }
        int replaced = 0;
        for (int i = 0; i < count; i++) {
            String r = replace.get(strings.get(i));
            if (r != null) { strings.set(i, r); replaced++; }
        }
        if (replaced < replace.size()) throw new IllegalStateException("placeholders not found in manifest");

        // Re-encode the pool.
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int[] offsets = new int[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = data.size();
            byte[] enc = utf8 ? encUtf8(strings.get(i)) : encUtf16(strings.get(i));
            data.write(enc, 0, enc.length);
        }
        while (data.size() % 4 != 0) data.write(0);
        int newHeader = 28;
        int newStringsStart = newHeader + count * 4;
        int newPoolSize = newStringsStart + data.size();
        ByteBuffer pool = ByteBuffer.allocate(newPoolSize).order(ByteOrder.LITTLE_ENDIAN);
        pool.putShort((short) RES_STRING_POOL_TYPE).putShort((short) newHeader).putInt(newPoolSize)
                .putInt(count).putInt(0).putInt(flags & ~SORTED_FLAG).putInt(newStringsStart).putInt(0);
        for (int o : offsets) pool.putInt(o);
        pool.put(data.toByteArray());

        int restStart = poolStart + poolSize;
        byte[] rest = new byte[axml.length - restStart];
        System.arraycopy(axml, restStart, rest, 0, rest.length);

        ByteBuffer out = ByteBuffer.allocate(8 + newPoolSize + rest.length).order(ByteOrder.LITTLE_ENDIAN);
        out.putShort((short) 0x0003).putShort((short) 8).putInt(8 + newPoolSize + rest.length);
        out.put(pool.array());
        out.put(rest);
        byte[] result = out.array();

        setVersionCode(result, 8 + newPoolSize, strings, versionCode);
        return result;
    }

    private static void setVersionCode(byte[] axml, int from, List<String> strings, long versionCode) {
        ByteBuffer b = ByteBuffer.wrap(axml).order(ByteOrder.LITTLE_ENDIAN);
        int pos = from;
        while (pos + 8 <= axml.length) {
            int type = b.getShort(pos) & 0xffff;
            int headerSize = b.getShort(pos + 2) & 0xffff;
            int size = b.getInt(pos + 4);
            if (type == RES_XML_START_ELEMENT_TYPE) {
                int ext = pos + headerSize;
                int nameIdx = b.getInt(ext + 4);
                if ("manifest".equals(str(strings, nameIdx))) {
                    int attrStart = b.getShort(ext + 8) & 0xffff;
                    int attrSize = b.getShort(ext + 10) & 0xffff;
                    int attrCount = b.getShort(ext + 12) & 0xffff;
                    for (int i = 0; i < attrCount; i++) {
                        int a = ext + attrStart + i * attrSize;
                        if ("versionCode".equals(str(strings, b.getInt(a + 4)))) {
                            b.putInt(a + 16, (int) versionCode);
                            return;
                        }
                    }
                }
            }
            if (size <= 0) break;
            pos += size;
        }
        throw new IllegalStateException("versionCode attribute not found");
    }

    private static String str(List<String> s, int i) {
        return i >= 0 && i < s.size() ? s.get(i) : null;
    }

    private static String readUtf16(ByteBuffer b, int off) {
        int len = b.getShort(off) & 0xffff;
        int pos = off + 2;
        if ((len & 0x8000) != 0) {
            len = ((len & 0x7fff) << 16) | (b.getShort(off + 2) & 0xffff);
            pos += 2;
        }
        char[] c = new char[len];
        for (int i = 0; i < len; i++) c[i] = (char) b.getShort(pos + i * 2);
        return new String(c);
    }

    private static String readUtf8(ByteBuffer b, int off) {
        int pos = off;
        int charLen = b.get(pos++) & 0xff;
        if ((charLen & 0x80) != 0) pos++;
        int byteLen = b.get(pos++) & 0xff;
        if ((byteLen & 0x80) != 0) byteLen = ((byteLen & 0x7f) << 8) | (b.get(pos++) & 0xff);
        byte[] bytes = new byte[byteLen];
        for (int i = 0; i < byteLen; i++) bytes[i] = b.get(pos + i);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] encUtf16(String s) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int len = s.length();
        if (len > 0x7fff) {
            writeShort(o, 0x8000 | (len >> 16));
            writeShort(o, len & 0xffff);
        } else {
            writeShort(o, len);
        }
        for (int i = 0; i < len; i++) writeShort(o, s.charAt(i));
        writeShort(o, 0);
        return o.toByteArray();
    }

    private static byte[] encUtf8(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        writeLen8(o, s.length());
        writeLen8(o, bytes.length);
        o.write(bytes, 0, bytes.length);
        o.write(0);
        return o.toByteArray();
    }

    private static void writeLen8(ByteArrayOutputStream o, int len) {
        if (len > 0x7f) {
            o.write(0x80 | (len >> 8));
            o.write(len & 0xff);
        } else {
            o.write(len);
        }
    }

    private static void writeShort(ByteArrayOutputStream o, int v) {
        o.write(v & 0xff);
        o.write((v >> 8) & 0xff);
    }

    private static boolean contains(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return true;
        }
        return false;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (InputStream is = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            return bos.toByteArray();
        }
    }
}
