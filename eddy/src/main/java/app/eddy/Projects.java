package app.eddy;

import android.content.Context;
import android.graphics.Color;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The user's apps, stored on the phone: the phone is the workspace.
 * filesDir/projects/<app_id>/meta.json + www/ (the web sources Claude writes).
 */
public final class Projects {
    static final Pattern ID = Pattern.compile("^[a-z][a-z0-9_]{1,29}$");
    private static final int[] COLORS = {
            0xFF3949AB, 0xFF00897B, 0xFFE53935, 0xFF8E24AA, 0xFFF4511E,
            0xFF43A047, 0xFF1E88E5, 0xFF6D4C41, 0xFFD81B60, 0xFF546E7A};

    public static final class Project {
        public final File dir;
        public String id, name, packageName;
        public long versionCode;
        public int color;
        /** web (packaged on the phone) or a native kind built elsewhere: kotlin, flutter, react_native. */
        public String type = "web";
        /** Native apps: the last GitHub build started, and the one already installed. */
        public String lastBuild, installedBuild;
        /** Device features the app may ask for: camera, microphone, location, notifications. */
        public List<String> permissions = new ArrayList<>();

        Project(File dir) { this.dir = dir; }

        public File wwwDir() { return new File(dir, "www"); }

        public String versionName() { return "1." + versionCode; }

        void save() throws Exception {
            JSONObject j = new JSONObject()
                    .put("id", id).put("name", name).put("package", packageName)
                    .put("versionCode", versionCode).put("color", color)
                    .put("permissions", new org.json.JSONArray(permissions)).put("type", type)
                    .put("lastBuild", lastBuild == null ? "" : lastBuild).put("installedBuild", installedBuild == null ? "" : installedBuild);
            Files.write(new File(dir, "meta.json").toPath(), j.toString(2).getBytes(StandardCharsets.UTF_8));
        }
    }

    private Projects() {}

    static File root(Context ctx) {
        File r = new File(ctx.getFilesDir(), "projects");
        //noinspection ResultOfMethodCallIgnored
        r.mkdirs();
        return r;
    }

    public static Project get(Context ctx, String id) throws Exception {
        if (id == null || !ID.matcher(id).matches()) throw new IllegalArgumentException("Invalid app_id: " + id);
        File dir = new File(root(ctx), id);
        File meta = new File(dir, "meta.json");
        if (!meta.exists()) throw new IllegalArgumentException("No app with id " + id + " (use create_app)");
        JSONObject j = new JSONObject(new String(Files.readAllBytes(meta.toPath()), StandardCharsets.UTF_8));
        Project p = new Project(dir);
        p.id = j.getString("id");
        p.name = j.getString("name");
        p.packageName = j.getString("package");
        p.versionCode = j.getLong("versionCode");
        p.color = j.getInt("color");
        p.type = j.optString("type", "web");
        p.lastBuild = j.optString("lastBuild", "");
        p.installedBuild = j.optString("installedBuild", "");
        org.json.JSONArray perms = j.optJSONArray("permissions");
        if (perms != null) for (int i = 0; i < perms.length(); i++) p.permissions.add(perms.getString(i));
        return p;
    }

    static final List<String> TYPES = java.util.Arrays.asList("web", "kotlin", "flutter", "react_native");

    static boolean isNative(Project p) {
        return !"web".equals(p.type);
    }

    public static Project create(Context ctx, String id, String name, String userNamespace) throws Exception {
        if (id == null || !ID.matcher(id).matches())
            throw new IllegalArgumentException("app_id must be lowercase, start with a letter and use only a-z, 0-9, _ (2-30 characters)");
        File dir = new File(root(ctx), id);
        if (new File(dir, "meta.json").exists()) throw new IllegalArgumentException("An app already exists with id " + id);
        if (!new File(dir, "www").mkdirs()) throw new IllegalStateException("mkdir " + dir);
        Project p = new Project(dir);
        p.id = id;
        p.name = name == null || name.trim().isEmpty() ? id : name.trim();
        // The package lives in the USER's namespace (derived from their key), not the service's.
        p.packageName = "app." + userNamespace + "." + id;
        p.versionCode = 0;
        p.color = COLORS[Math.abs(id.hashCode()) % COLORS.length];
        p.save();
        return p;
    }

    /** Removes an app's sources from the phone for good. */
    public static void delete(Context ctx, String id) throws Exception {
        Project p = get(ctx, id);
        java.nio.file.Path root = p.dir.toPath();
        try (java.util.stream.Stream<java.nio.file.Path> walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        }
        if (p.dir.exists()) throw new IllegalStateException("Could not delete " + p.dir);
    }

    /** The features an app can declare, and the Android permissions each one needs. */
    static final java.util.LinkedHashMap<String, String[]> FEATURES = new java.util.LinkedHashMap<>();
    static {
        FEATURES.put("camera", new String[]{"android.permission.CAMERA"});
        FEATURES.put("microphone", new String[]{"android.permission.RECORD_AUDIO", "android.permission.MODIFY_AUDIO_SETTINGS"});
        FEATURES.put("location", new String[]{"android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION"});
        FEATURES.put("notifications", new String[]{"android.permission.POST_NOTIFICATIONS"});
        // powers that work while the app is closed (see the shell's Powers)
        FEATURES.put("reminders", new String[]{"android.permission.POST_NOTIFICATIONS", "android.permission.USE_EXACT_ALARM",
                "android.permission.RECEIVE_BOOT_COMPLETED"});
        FEATURES.put("background", new String[]{"android.permission.RECEIVE_BOOT_COMPLETED"});
        FEATURES.put("widget", new String[0]);
        FEATURES.put("share", new String[0]);
    }

    /** Placeholder actions in the shell manifest that a feature turns into real ones (otherwise they match nothing). */
    static final java.util.Map<String, java.util.Map<String, String>> FEATURE_ACTIONS = java.util.Map.of(
            "widget", java.util.Map.of("app.eddy.shell.SLOT_WIDGET", "android.appwidget.action.APPWIDGET_UPDATE"),
            "share", java.util.Map.of("app.eddy.shell.SLOT_SEND", "android.intent.action.SEND",
                    "app.eddy.shell.SLOT_SEND_MULTIPLE", "android.intent.action.SEND_MULTIPLE"));

    /** Checks and normalizes a list of features (unknown names are an error, duplicates dropped). */
    static List<String> features(org.json.JSONArray a) {
        List<String> out = new ArrayList<>();
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            String f = a.optString(i).trim().toLowerCase(java.util.Locale.ROOT);
            if (!FEATURES.containsKey(f)) throw new IllegalArgumentException("Unknown permission '" + f
                    + "'. Use: " + String.join(", ", FEATURES.keySet()));
            if (!out.contains(f)) out.add(f);
        }
        return out;
    }

    public static List<Project> all(Context ctx) {
        List<Project> out = new ArrayList<>();
        File[] dirs = root(ctx).listFiles();
        if (dirs == null) return out;
        for (File d : dirs) {
            try {
                out.add(get(ctx, d.getName()));
            } catch (Exception ignored) {
            }
        }
        out.sort((a, b) -> a.id.compareTo(b.id));
        return out;
    }

    /** Resolves a path inside www/, rejecting anything that escapes it. */
    public static File resolve(Project p, String rel) throws Exception {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.contains("\\") || rel.contains(".."))
            throw new IllegalArgumentException("Invalid path: " + rel);
        File f = new File(p.wwwDir(), rel).getCanonicalFile();
        if (!f.getPath().startsWith(p.wwwDir().getCanonicalPath() + File.separator))
            throw new IllegalArgumentException("Invalid path: " + rel);
        return f;
    }

    /** Relative paths of all files under dir, sorted. */
    public static List<String> listFiles(File dir) {
        List<String> out = new ArrayList<>();
        walk(dir, "", out);
        Collections.sort(out);
        return out;
    }

    private static void walk(File dir, String prefix, List<String> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) walk(f, prefix + f.getName() + "/", out);
            else out.add(prefix + f.getName());
        }
    }

    static String colorHex(int c) {
        return String.format("#%06X", c & 0xFFFFFF);
    }

    static int parseColor(String s, int fallback) {
        try {
            return Color.parseColor(s);
        } catch (Exception e) {
            return fallback;
        }
    }
}
