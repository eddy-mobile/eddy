package app.eddy;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Native builds on the user's GitHub: the GitHub App "Eddy Builds" (eddy-mobile), installed by the user on one
 * repository of theirs. Eddy signs in with the device flow (a code entered on github.com), pushes the app's
 * sources to apps/<app_id>/, runs .github/workflows/eddy-build.yml, downloads the APK it produces, signs it
 * with the user's key and installs it. The token can reach only the repositories the app is installed on.
 */
final class Github {
    static final String CLIENT_ID = "Iv23liMZXsSE9VLEdoKP";
    static final String APP_SLUG = "eddy-builds";
    static final long APP_ID = 6087306;
    static final String WORKFLOW = "eddy-build.yml";
    private static final String API = "https://api.github.com";
    static final String PREF_TOKEN = "gh_token", PREF_REPO = "gh_repo", PREF_BRANCH = "gh_branch";

    private Github() {}

    static SharedPreferences prefs(Context ctx) {
        return SessionInstaller.prefs(ctx);
    }

    static boolean ready(Context ctx) {
        return !prefs(ctx).getString(PREF_TOKEN, "").isEmpty() && !prefs(ctx).getString(PREF_REPO, "").isEmpty();
    }

    static String repo(Context ctx) {
        return prefs(ctx).getString(PREF_REPO, "");
    }

    // ---------------------------------------------------------------- HTTP

    static final class Resp {
        int code;
        String body;
        String location;

        JSONObject json() throws Exception {
            return new JSONObject(body);
        }
    }

    private static Resp call(String method, String url, String token, String body, String contentType) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url.startsWith("http") ? url : API + url).openConnection();
        c.setRequestMethod(method);
        c.setInstanceFollowRedirects(false);
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setRequestProperty("Accept", url.contains("github.com/login") ? "application/json" : "application/vnd.github+json");
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        c.setRequestProperty("User-Agent", "Eddy");
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", contentType != null ? contentType : "application/json");
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        Resp r = new Resp();
        r.code = c.getResponseCode();
        r.location = c.getHeaderField("Location");
        InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
        r.body = in == null ? "" : readAll(in);
        c.disconnect();
        return r;
    }

    private static Resp api(Context ctx, String method, String path, JSONObject body) throws Exception {
        Resp r = call(method, path, prefs(ctx).getString(PREF_TOKEN, ""), body == null ? null : body.toString(), null);
        if (r.code == 401) {
            prefs(ctx).edit().remove(PREF_TOKEN).apply();
            throw new IllegalStateException("GitHub sign-in expired or was revoked: call setup_native_builds again");
        }
        return r;
    }

    private static String readAll(InputStream in) throws Exception {
        try (InputStream is = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int r; (r = is.read(buf)) > 0; ) b.write(buf, 0, r);
            return b.toString("UTF-8");
        }
    }

    // ---------------------------------------------------------------- sign-in (device flow)

    private static volatile String pendingUserCode;
    private static volatile String deviceError;

    /** Starts the device flow; the phone polls in the background. Returns {user_code, verification_uri}. */
    static synchronized JSONObject startSignIn(Context ctx) throws Exception {
        Resp r = call("POST", "https://github.com/login/device/code", null, "client_id=" + CLIENT_ID,
                "application/x-www-form-urlencoded");
        JSONObject j = r.json();
        if (!j.has("device_code")) throw new IllegalStateException("GitHub refused the sign-in: " + r.body);
        String device = j.getString("device_code");
        int interval = Math.max(5, j.optInt("interval", 5));
        long until = System.currentTimeMillis() + j.optInt("expires_in", 900) * 1000L;
        pendingUserCode = j.getString("user_code");
        deviceError = null;
        Context app = ctx.getApplicationContext();
        new Thread(() -> pollToken(app, device, interval, until), "github-signin").start();
        return j;
    }

    private static void pollToken(Context ctx, String device, int interval, long until) {
        Log log = Log.get(ctx);
        int wait = interval;
        while (System.currentTimeMillis() < until) {
            try {
                Thread.sleep(wait * 1000L);
                Resp r = call("POST", "https://github.com/login/oauth/access_token", null,
                        "client_id=" + CLIENT_ID + "&device_code=" + device
                                + "&grant_type=urn:ietf:params:oauth:grant-type:device_code",
                        "application/x-www-form-urlencoded");
                JSONObject j = r.json();
                if (j.has("access_token")) {
                    prefs(ctx).edit().putString(PREF_TOKEN, j.getString("access_token")).apply();
                    pendingUserCode = null;
                    log.i("GitHub: signed in");
                    return;
                }
                String err = j.optString("error");
                if ("slow_down".equals(err)) wait += 5;
                else if (!"authorization_pending".equals(err)) {
                    deviceError = err;
                    log.i("GitHub: sign-in failed (" + err + ")");
                    return;
                }
            } catch (Exception e) {
                // network hiccup: keep trying until the code expires
            }
        }
        deviceError = "expired_token";
        pendingUserCode = null;
    }

    /** The sign-in code as a notification: tapping it copies nothing, it opens GitHub's page where the code goes. */
    private static void showCode(Context ctx, String code, String uri) {
        android.app.NotificationManager nm = ctx.getSystemService(android.app.NotificationManager.class);
        nm.createNotificationChannel(new android.app.NotificationChannel("github", ctx.getString(R.string.channel_github),
                android.app.NotificationManager.IMPORTANCE_HIGH));
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(ctx, 0x617,
                new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(uri)),
                android.app.PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification n = new android.app.Notification.Builder(ctx, "github")
                .setSmallIcon(R.drawable.ic_stat_eddy)
                .setContentTitle(ctx.getString(R.string.github_code_title, code))
                .setContentText(ctx.getString(R.string.github_code_text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(0x617, n);
        } catch (SecurityException ignored) {
        }
    }

    // ---------------------------------------------------------------- setup

    /**
     * Where the setup stands, as text for the assistant: what the user must do next, or that it is ready.
     * Advances on its own as far as it can (finds the repository, writes the workflow).
     */
    static synchronized String setup(Context ctx, boolean start) throws Exception {
        String token = prefs(ctx).getString(PREF_TOKEN, "");
        if (token.isEmpty()) {
            if (pendingUserCode != null) {
                return "Waiting for the user to sign in on GitHub: open https://github.com/login/device and enter the code "
                        + pendingUserCode + ", then 'Authorize'. Call setup_native_builds again afterwards.";
            }
            if (!start) {
                return "Native builds are not set up" + (deviceError != null ? " (last sign-in: " + deviceError + ")" : "")
                        + ". Call setup_native_builds to start.";
            }
            JSONObject d = startSignIn(ctx);
            showCode(ctx, d.getString("user_code"), d.optString("verification_uri", "https://github.com/login/device"));
            return "Step 1 of 3, sign in. Tell the user: open " + d.optString("verification_uri", "https://github.com/login/device")
                    + " and enter the code " + d.getString("user_code") + " (it is also in a notification on the phone), "
                    + "then 'Authorize Eddy Builds'. They need a GitHub account: if they have none, they create one first "
                    + "(free). Then call setup_native_builds again.";
        }
        // signed in: is the app installed on a repository?
        Resp inst = api(ctx, "GET", "/user/installations", null);
        JSONObject installation = null;
        JSONArray list = inst.json().optJSONArray("installations");
        for (int i = 0; list != null && i < list.length(); i++) {
            if (list.getJSONObject(i).optLong("app_id") == APP_ID) installation = list.getJSONObject(i);
        }
        if (installation == null) {
            prefs(ctx).edit().remove(PREF_REPO).apply();
            return "Step 2 of 3, a repository for the builds. Tell the user: 1) create a private repository, e.g. "
                    + "'eddy-builds': https://github.com/new?name=eddy-builds&visibility=private (just press 'Create "
                    + "repository'); 2) install the Eddy Builds app on it only: https://github.com/apps/" + APP_SLUG
                    + "/installations/new → choose their account → 'Only select repositories' → that repository → "
                    + "'Install'. Then call setup_native_builds again.";
        }
        Resp repos = api(ctx, "GET", "/user/installations/" + installation.getLong("id") + "/repositories?per_page=100", null);
        JSONArray rs = repos.json().optJSONArray("repositories");
        if (rs == null || rs.length() == 0) {
            return "The Eddy Builds app is installed but on no repository. Tell the user to open https://github.com/settings/installations, "
                    + "configure Eddy Builds and select one repository (e.g. a new private 'eddy-builds'). Then call setup_native_builds again.";
        }
        JSONObject repo = rs.getJSONObject(0);
        for (int i = 0; i < rs.length(); i++) {
            if (rs.getJSONObject(i).optString("name").equals("eddy-builds")) repo = rs.getJSONObject(i);
        }
        String full = repo.getString("full_name");
        String branch = repo.optString("default_branch", "main");
        if (rs.length() > 1 && !repo.optString("name").equals("eddy-builds")) {
            return "Eddy Builds can see several repositories; Eddy needs exactly one. Tell the user to keep only one selected "
                    + "at https://github.com/settings/installations (or name it 'eddy-builds'). Then call setup_native_builds again.";
        }
        // step 3: the workflow file, written (or updated) by Eddy
        ensureWorkflow(ctx, full, branch);
        boolean was = full.equals(prefs(ctx).getString(PREF_REPO, ""));
        prefs(ctx).edit().putString(PREF_REPO, full).putString(PREF_BRANCH, branch).apply();
        if (!was) Log.get(ctx).i("GitHub: native builds ready on " + full);
        return "Native builds are ready, on the user's repository " + full + " (private: " + repo.optBoolean("private")
                + "). Build a native app with build_and_install; it takes a few minutes, then get_build_status.";
    }

    static void remove(Context ctx) {
        prefs(ctx).edit().remove(PREF_TOKEN).remove(PREF_REPO).remove(PREF_BRANCH).apply();
        Log.get(ctx).i("GitHub: native builds removed");
    }

    private static String workflowText(Context ctx) throws Exception {
        try (InputStream in = ctx.getAssets().open("native/" + WORKFLOW)) {
            return readAll(in);
        }
    }

    private static void ensureWorkflow(Context ctx, String repo, String branch) throws Exception {
        String path = ".github/workflows/" + WORKFLOW;
        String want = workflowText(ctx);
        Resp cur = api(ctx, "GET", "/repos/" + repo + "/contents/" + path + "?ref=" + branch, null);
        String sha = null;
        if (cur.code == 200) {
            JSONObject j = cur.json();
            String have = new String(Base64.decode(j.optString("content"), Base64.DEFAULT), StandardCharsets.UTF_8);
            if (have.equals(want)) return;
            sha = j.optString("sha");
        }
        JSONObject body = new JSONObject().put("message", "Eddy: build workflow")
                .put("content", Base64.encodeToString(want.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP))
                .put("branch", branch);
        if (sha != null) body.put("sha", sha);
        Resp r = api(ctx, "PUT", "/repos/" + repo + "/contents/" + path, body);
        if (r.code == 404 || r.code == 409) {
            // empty repository: the contents API cannot pick a branch yet, create it without one
            body.remove("branch");
            r = api(ctx, "PUT", "/repos/" + repo + "/contents/" + path, body);
        }
        if (r.code != 200 && r.code != 201) throw new IllegalStateException("Could not write the workflow (HTTP " + r.code + "): " + r.body);
    }

    // ---------------------------------------------------------------- builds

    /** Pushes apps/<id>/ (exactly the app's files) in one commit and starts the workflow. Returns the build id. */
    static String startBuild(Context ctx, Projects.Project p) throws Exception {
        String repo = repo(ctx), branch = prefs(ctx).getString(PREF_BRANCH, "main");
        ensureWorkflow(ctx, repo, branch);
        JSONObject ref = api(ctx, "GET", "/repos/" + repo + "/git/ref/heads/" + branch, null).json();
        String head = ref.getJSONObject("object").getString("sha");
        JSONObject commit = api(ctx, "GET", "/repos/" + repo + "/git/commits/" + head, null).json();
        String baseTree = commit.getJSONObject("tree").getString("sha");
        // what is there now under apps/<id>/, to delete what the app no longer has
        String prefix = "apps/" + p.id + "/";
        Set<String> remote = new HashSet<>();
        JSONObject tree = api(ctx, "GET", "/repos/" + repo + "/git/trees/" + baseTree + "?recursive=1", null).json();
        JSONArray items = tree.optJSONArray("tree");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject it = items.getJSONObject(i);
            if ("blob".equals(it.optString("type")) && it.optString("path").startsWith(prefix)) remote.add(it.optString("path"));
        }
        JSONArray entries = new JSONArray();
        List<String> files = Projects.listFiles(p.wwwDir());
        for (String rel : files) {
            byte[] bytes = Files.readAllBytes(new File(p.wwwDir(), rel).toPath());
            JSONObject blob = api(ctx, "POST", "/repos/" + repo + "/git/blobs", new JSONObject()
                    .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("encoding", "base64")).json();
            entries.put(new JSONObject().put("path", prefix + rel).put("mode", "100644").put("type", "blob").put("sha", blob.getString("sha")));
            remote.remove(prefix + rel);
        }
        for (String gone : remote) entries.put(new JSONObject().put("path", gone).put("mode", "100644").put("type", "blob").put("sha", JSONObject.NULL));
        JSONObject newTree = api(ctx, "POST", "/repos/" + repo + "/git/trees",
                new JSONObject().put("base_tree", baseTree).put("tree", entries)).json();
        JSONObject newCommit = api(ctx, "POST", "/repos/" + repo + "/git/commits", new JSONObject()
                .put("message", p.name + " v" + p.versionCode).put("tree", newTree.getString("sha"))
                .put("parents", new JSONArray().put(head))).json();
        Resp upd = api(ctx, "PATCH", "/repos/" + repo + "/git/refs/heads/" + branch,
                new JSONObject().put("sha", newCommit.getString("sha")));
        if (upd.code != 200) throw new IllegalStateException("Could not push (HTTP " + upd.code + "): " + upd.body);
        String buildId = Long.toString(System.currentTimeMillis(), 36);
        Resp d = api(ctx, "POST", "/repos/" + repo + "/actions/workflows/" + WORKFLOW + "/dispatches", new JSONObject()
                .put("ref", branch).put("inputs", new JSONObject()
                        .put("app", p.id).put("type", p.type).put("application_id", p.packageName)
                        .put("version_code", String.valueOf(p.versionCode)).put("build_id", buildId)));
        if (d.code != 204) throw new IllegalStateException("Could not start the build (HTTP " + d.code + "): " + d.body);
        return buildId;
    }

    static final class Run {
        long id;
        String status, conclusion, url;
    }

    /** The workflow run of a build, or null while GitHub has not listed it yet. */
    static Run findRun(Context ctx, String appId, String buildId) throws Exception {
        String title = appId + " #" + buildId;
        JSONObject r = api(ctx, "GET", "/repos/" + repo(ctx) + "/actions/workflows/" + WORKFLOW
                + "/runs?event=workflow_dispatch&per_page=20", null).json();
        JSONArray runs = r.optJSONArray("workflow_runs");
        for (int i = 0; runs != null && i < runs.length(); i++) {
            JSONObject run = runs.getJSONObject(i);
            if (title.equals(run.optString("display_title"))) {
                Run out = new Run();
                out.id = run.getLong("id");
                out.status = run.optString("status");
                out.conclusion = run.optString("conclusion", "");
                out.url = run.optString("html_url");
                return out;
            }
        }
        return null;
    }

    /** Downloads the run's APK into dst. */
    static void downloadApk(Context ctx, long runId, File dst) throws Exception {
        JSONObject a = api(ctx, "GET", "/repos/" + repo(ctx) + "/actions/runs/" + runId + "/artifacts", null).json();
        JSONArray arts = a.optJSONArray("artifacts");
        if (arts == null || arts.length() == 0) throw new IllegalStateException("The build produced no APK");
        Resp r = api(ctx, "GET", arts.getJSONObject(0).getString("archive_download_url"), null);
        if (r.location == null) throw new IllegalStateException("Could not download the APK (HTTP " + r.code + ")");
        // the archive lives on a signed URL: fetched without the token
        HttpURLConnection c = (HttpURLConnection) new URL(r.location).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(120000);
        try (ZipInputStream zip = new ZipInputStream(c.getInputStream())) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                if (!e.getName().endsWith(".apk")) continue;
                try (OutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[65536];
                    for (int n; (n = zip.read(buf)) > 0; ) out.write(buf, 0, n);
                }
                return;
            }
        }
        throw new IllegalStateException("The build's archive has no APK");
    }

    /** The useful part of a failed build's log: error lines with a little context, at most ~120 lines. */
    static String failureLog(Context ctx, long runId) throws Exception {
        JSONObject jobs = api(ctx, "GET", "/repos/" + repo(ctx) + "/actions/runs/" + runId + "/jobs", null).json();
        JSONArray js = jobs.optJSONArray("jobs");
        if (js == null || js.length() == 0) return "(no job log)";
        JSONObject job = js.getJSONObject(0);
        StringBuilder failed = new StringBuilder();
        JSONArray steps = job.optJSONArray("steps");
        for (int i = 0; steps != null && i < steps.length(); i++) {
            if ("failure".equals(steps.getJSONObject(i).optString("conclusion"))) failed.append(steps.getJSONObject(i).optString("name"));
        }
        Resp r = api(ctx, "GET", "/repos/" + repo(ctx) + "/actions/jobs/" + job.getLong("id") + "/logs", null);
        String text = r.location != null ? call("GET", r.location, null, null, null).body : r.body;
        String[] lines = text.split("\n");
        StringBuilder out = new StringBuilder("Failed step: ").append(failed.length() > 0 ? failed : "?").append('\n');
        int kept = 0;
        for (int i = 0; i < lines.length && kept < 120; i++) {
            String l = lines[i].replaceFirst("^\\S+Z ", "");
            String low = l.toLowerCase(java.util.Locale.ROOT);
            if (low.contains("error") || l.startsWith("e: ") || low.contains("failure:") || low.contains("what went wrong")
                    || low.contains("exception") || low.contains("unresolved reference")) {
                out.append(l).append('\n');
                kept++;
                // the line after an error often says where
                if (i + 1 < lines.length && kept < 120) {
                    out.append("  ").append(lines[i + 1].replaceFirst("^\\S+Z ", "")).append('\n');
                    kept++;
                }
            }
        }
        if (kept == 0) {
            // nothing matched: the end of the log
            for (int i = Math.max(0, lines.length - 60); i < lines.length; i++) out.append(lines[i].replaceFirst("^\\S+Z ", "")).append('\n');
        }
        return out.toString();
    }
}
