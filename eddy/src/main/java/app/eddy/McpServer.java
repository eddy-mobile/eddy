package app.eddy;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The MCP server. It runs inside the phone app; the relay only carries its JSON-RPC messages.
 * Tools let Claude create web apps, edit their files (stored on the phone) and build + install
 * them as real Android apps, signed with the user's key.
 */
public final class McpServer {
    static final String SERVER_NAME = "eddy-phone";
    static final long INSTALL_WAIT_SECONDS = 60;

    static final String INSTRUCTIONS =
            "Eddy turns web apps into real Android apps installed on the user's phone, signed with "
            + "the user's own key. Each app is a folder of web files (HTML/CSS/JS) stored on the phone; "
            + "the entry point is index.html. The app runs full screen in an Android WebView at the private "
            + "origin https://app.local/ (relative paths work). localStorage and IndexedDB are private to the "
            + "app and survive updates. Internet access is allowed (fetch, CDN scripts), but prefer "
            + "self-contained code so the app works offline. There is no build step: no npm, no bundler, "
            + "no TypeScript; use plain JS or ES modules. Design mobile-first (portrait phone, touch, "
            + "large tap targets, respect dark mode). "
            + "Device features work through standard web APIs once the app declares them with the 'permissions' "
            + "argument of create_app or build_and_install (camera, microphone, location, notifications, reminders, "
            + "background, widget, share): "
            + "navigator.mediaDevices.getUserMedia for camera/microphone, navigator.geolocation for location; the "
            + "user is asked on first use. <input type=file> opens the system file picker. "
            + "window.Eddy (always available): Eddy.toast(text), Eddy.vibrate(ms), Eddy.share(text, subject), "
            + "Eddy.saveFile(name, content, mime, isBase64) → Promise<boolean> (lets the user save a file; use it instead "
            + "of download links, which do nothing here), Eddy.notify(title, text) (needs 'notifications'), "
            + "Eddy.appInfo(), Eddy.permissions(). Links to other sites open in the browser. "
            + "While the app is closed (each needs its permission declared; calls throw an Error with the reason): "
            + "'reminders': Eddy.remind({id, at: Date or ms, title, text, repeat: 'daily'|'weekly'|minutes≥15, data}) "
            + "shows a notification at that exact time, even after a reboot; Eddy.cancelReminder(id), Eddy.reminders(). "
            + "'background': add a background.html page and call Eddy.setBackground(minutes≥15) (0 stops) from the app; "
            + "Android runs that page periodically without a window (inexact timing, up to 50 s, same localStorage/"
            + "IndexedDB as the app; Eddy.isBackground() is true there; call Eddy.done() when finished; Eddy.notify "
            + "works there if notifications were allowed). "
            + "'widget': a home screen widget the user can add; set it with Eddy.updateWidget({title, value, text, "
            + "color: '#RRGGBB', data}) from the app or the background page (value is shown large). "
            + "'share': the app appears in Android's share menu for text and images. "
            + "Eddy.launch() says why the app was opened: null, {type:'reminder', id, data}, {type:'widget', data} or "
            + "{type:'share', text, subject, files:[{name, type, dataUrl}]}; when the app is already open the same "
            + "object arrives as window event 'eddy:launch' (event.detail). "
            + "Use Eddy.toast for feedback while the app is open; notifications are for when it is not. "
            + "NATIVE APPS (Kotlin/Compose, Flutter, React Native with Expo): a second option, for what the web cannot do well "
            + "(heavy native UI and animation, native libraries, deep system integration). They cost more: minutes per build "
            + "instead of a moment, larger apps, more errors to fix, more risk. Default to web apps; propose native only when "
            + "the request needs it, saying why, and let the user choose. create_app with type kotlin|flutter|react_native "
            + "writes a starter project that builds; change it with read_files/build_and_install as usual (text files only). "
            + "Building: if native builds are set up (get_device_status says so), build_and_install pushes the project to the "
            + "user's private GitHub repository and starts a build (GitHub Actions); then call get_build_status until it is "
            + "done: on failure it returns the compiler errors to fix, on success Eddy signs and installs the APK. If they "
            + "are not set up and the user agrees, call setup_native_builds and guide them through each step it returns "
            + "(a GitHub account, a sign-in code, a repository with the Eddy Builds app installed on it). Before starting, "
            + "tell the user this setup is needed only once (every later native app, in any chat, just builds), and that the "
            + "first build is slower (several minutes, while GitHub downloads the toolchain; later builds are faster). If you can build "
            + "Android apps in your own environment (e.g. a real machine with the Android SDK), you may build there instead "
            + "and hand the APK to install_apk (URL or uploaded in parts). Either way the application id must be the "
            + "app's package that create_app returns; Eddy signs with the user's key on the phone. "
            + "Workflow: create_app once, then build_and_install with the files to write in its 'files' "
            + "argument (one call writes and builds). To change an app later, read_files first, then "
            + "build_and_install with only the changed files: the update keeps the user's data. "
            + "Call these tools one at a time, never in parallel: wait for each result before the next call, "
            + "otherwise a build can start before the files are written. "
            + "Before the first install in a conversation, and whenever an install fails, call get_device_status: "
            + "it says what the phone allows and what to tell the user. The first install of each app needs one "
            + "confirmation on the phone; installs may show a Google Play Protect dialog: the user can tap 'Scan app' "
            + "or 'More details' then 'Install without scanning'. "
            + "If the user asks about Eddy itself (settings, relay, permissions, Play Protect, developer options), "
            + "call get_eddy_guide and help them. The user can edit these instructions and turn tools off in Eddy; "
            + "such changes may only apply in a new chat, so if a tool or behavior looks out of date, say so.";

    /** What Eddy offers and where, so the assistant can help the user with Eddy itself. */
    static final String GUIDE =
            "EDDY GUIDE\n"
            + "Home: the animated logo shows the connection to the assistant. Tap it to Connect/Disconnect and to "
            + "copy or share the connector URL, which the user adds to the assistant as a custom connector. With Eddy's "
            + "relay the assistant then asks to sign in: its page shows a code, the user opens Eddy ('Open Eddy' button, "
            + "or 'Enter a code' in the same panel) and allows it. 'Revoke access' there cuts every assistant off; they "
            + "must sign in again. A custom relay that supports sign-in (relay.py does) works the same way; an older one without sign-in puts the "
            + "phone's channel in the URL, which then must be kept secret like a password. "
            + "The connect panel lets the user pick Claude ('Add to Claude', one tap), ChatGPT (Plugins → Add → "
            + "Add a custom MCP server with the URL) or Gemini (from a computer: gemini.google.com/devmode → "
            + "Create new with the URL); each then shows a code to allow in Eddy. "
            + "Below, the user's apps; tap one for its details: Install / Update / Open, Export sources (zip), "
            + "Uninstall or Delete, Data (installed apps: Export data / Import data, a zip of what the app saved; "
            + "import replaces it; apps built before this need a Reinstall first), Permissions, who signed it, and the files as a tree (tap a file to read it).\n"
            + "Sidebar (menu, top left): Home, Developer Tools, Play Protect (explanation), themes (light, dark, darker).\n"
            + "Permissions Eddy needs: install unknown apps, notifications (Home shows what is missing).\n"
            + "Play Protect: Google offers to scan each new install. Keep it on and tap 'Scan app' (a few seconds) or "
            + "'More details' → 'Install without scanning'; or turn it off: Play Protect → settings gear → "
            + "'Scan apps with Play Protect' (no prompts, no scans for any app). Eddy cannot read whether it is on.\n"
            + "Developer Tools:\n"
            + "- Install an APK: from a URL or a file; Eddy signs it with the user's key and installs it.\n"
            + "- MCP server: edit these instructions (Save, Reset to default) and turn each tool on or off. "
            + "Changes may need a new chat.\n"
            + "- Relay: carries messages between the assistant and the phone; stores nothing. Empty field = Eddy's "
            + "relay. A custom URL must be https and is saved only if it passes a check: GET /health must return "
            + "{\"ok\": true, \"service\": \"eddy-relay\", \"protocol\": 1}, then a full message round trip. Errors: "
            + "not a valid URL, can't reach it, not an Eddy relay, different protocol version, doesn't pass messages. "
            + "Changing relay changes the connector URL: the user must update the connector in the assistant. "
            + "'Remove' goes back to Eddy's relay.\n"
            + "- Push: how Eddy's relay wakes the phone when the assistant needs it (the link closes after 2 idle "
            + "minutes). Default: Google. 'Use your own' shows how to use UnifiedPush: install a UnifiedPush app such "
            + "as ntfy (optionally pointed at the user's own ntfy server), then 'Use UnifiedPush' (Android asks to let Eddy run in the background: required, or a push can't start it): Eddy registers with "
            + "it, the relay sends a test push, and it is saved only if the test arrives (errors: Eddy not allowed in the background, no UnifiedPush app, "
            + "the app did not register Eddy, the relay can't reach the push server, the test did not arrive). "
            + "'Remove' goes back to Google. With the user's own relay there are no wake-ups: the phone stays connected.\n"
            + "- Native builds: shows the GitHub repository used for native builds once set up (by the assistant with "
            + "setup_native_builds); 'Remove' signs Eddy out of GitHub (the repository stays the user's; to revoke fully, "
            + "uninstall the Eddy Builds app at github.com/settings/installations).\n"
            + "  Hosting one: run relay/relay.py from Eddy's sources (Python standard library, e.g. "
            + "'python3 relay/relay.py 8787'), expose it over HTTPS (e.g. 'cloudflared tunnel --url http://localhost:8787' "
            + "or a reverse proxy), paste the URL in Developer Tools → Relay, Save. Endpoints: GET /health; "
            + "POST /mcp/{secret} (assistant → relay, MCP Streamable HTTP, JSON); GET /phone/{secret}/next (phone long "
            + "poll, 25 s; 200 message, 204 nothing); POST /phone/{secret}/reply (phone → relay).\n"
            + "- Signing key: details of the user's key, kept in the phone's secure hardware; it never leaves the "
            + "phone. Losing the phone means the apps can no longer be updated, only reinstalled.\n"
            + "- Log: Eddy's events, newest first; copy it when something goes wrong.\n";

    static final String PREF_INSTRUCTIONS = "mcp_instructions";
    static final String PREF_DISABLED_TOOLS = "mcp_disabled_tools";

    /** The instructions sent to the assistant: the user's version from Developer Tools, or the default. */
    static String instructions(Context ctx) {
        String custom = SessionInstaller.prefs(ctx).getString(PREF_INSTRUCTIONS, "");
        return custom.trim().isEmpty() ? INSTRUCTIONS : custom;
    }

    static java.util.Set<String> disabledTools(Context ctx) {
        return new java.util.HashSet<>(SessionInstaller.prefs(ctx).getStringSet(PREF_DISABLED_TOOLS, java.util.Collections.emptySet()));
    }

    static void setToolEnabled(Context ctx, String name, boolean enabled) {
        java.util.Set<String> off = disabledTools(ctx);
        if (enabled) off.remove(name); else off.add(name);
        SessionInstaller.prefs(ctx).edit().putStringSet(PREF_DISABLED_TOOLS, off).apply();
    }

    private final Context ctx;

    /**
     * One lock per app. Claude may call tools in parallel and RelayService runs requests on a thread
     * pool: writes, deletes and builds of the same app must not interleave (a build could package
     * half-written files, or two builds could take the same versionCode).
     */
    private static final ConcurrentHashMap<String, Object> LOCKS = new ConcurrentHashMap<>();

    private static Object lockFor(String appId) {
        return LOCKS.computeIfAbsent(String.valueOf(appId), k -> new Object());
    }

    public McpServer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    /** Handles one JSON-RPC message; returns the response, or null for notifications. */
    public JSONObject handle(JSONObject msg) {
        Object id = msg.opt("id");
        String method = msg.optString("method", "");
        if (!msg.has("method") || !msg.has("id")) return null; // notifications and client responses
        try {
            JSONObject params = msg.optJSONObject("params");
            if (params == null) params = new JSONObject();
            JSONObject result;
            switch (method) {
                case "initialize":
                    result = new JSONObject()
                            .put("protocolVersion", params.optString("protocolVersion", "2025-06-18"))
                            .put("capabilities", new JSONObject().put("tools", new JSONObject()))
                            .put("serverInfo", new JSONObject().put("name", SERVER_NAME).put("version", "0.2"))
                            .put("instructions", instructions(ctx));
                    break;
                case "ping":
                    result = new JSONObject();
                    break;
                case "tools/list":
                    result = new JSONObject().put("tools", enabledTools());
                    break;
                case "tools/call":
                    result = callTool(params.getString("name"), params.optJSONObject("arguments"));
                    break;
                default:
                    if (method.startsWith("notifications/")) return null;
                    return error(id, -32601, "Method not found: " + method);
            }
            return new JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result);
        } catch (Exception e) {
            Log.get(ctx).e("MCP " + method, e);
            return error(id, -32603, String.valueOf(e.getMessage()));
        }
    }

    private static JSONObject error(Object id, int code, String message) {
        try {
            return new JSONObject().put("jsonrpc", "2.0").put("id", id)
                    .put("error", new JSONObject().put("code", code).put("message", message));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // ------------------------------------------------------------------ tool definitions

    private JSONArray enabledTools() throws Exception {
        java.util.Set<String> off = disabledTools(ctx);
        JSONArray all = allTools(), out = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            if (!off.contains(all.getJSONObject(i).getString("name"))) out.put(all.get(i));
        }
        return out;
    }

    /** Every tool Eddy can expose (Developer Tools lists them and lets the user turn each off). */
    static JSONArray allTools() throws Exception {
        JSONArray t = new JSONArray();
        t.put(tool("get_device_status",
                "What the phone allows right now (install permission, notifications, developer mode, Android "
                        + "version) and what to tell the user if something blocks installs.",
                schema(new JSONObject(), new String[0]), true));
        t.put(tool("get_eddy_guide",
                "How Eddy works and where its settings are (connection, relay and self-hosting, permissions, "
                        + "Play Protect, developer mode, MCP customization, app details). Use it to help the user with Eddy itself.",
                schema(new JSONObject(), new String[0]), true));
        t.put(tool("list_apps",
                "List the user's apps on the phone with their files, version and install state.",
                schema(new JSONObject(), new String[0]), true));
        t.put(tool("create_app",
                "Create a new, empty app on the phone. app_id is a short technical id (lowercase letters, "
                        + "digits, underscore; starts with a letter). name is the label shown under the icon. "
                        + "The icon is the name's initial on a color, unless the app has its own icon.png (square PNG, "
                        + "at least 192 px, written with encoding 'base64').",
                schema(new JSONObject()
                        .put("app_id", prop("string", "e.g. shopping_list"))
                        .put("name", prop("string", "Label shown on the home screen, e.g. 'Lista spesa'"))
                        .put("permissions", permissionsSchema())
                        .put("type", new JSONObject().put("type", "string")
                                .put("enum", new JSONArray(Projects.TYPES))
                                .put("description", "web (default: HTML/JS, built on the phone in a moment) or a native "
                                        + "kind (kotlin, flutter, react_native) that is built elsewhere and installed with install_apk")),
                        new String[]{"app_id", "name"}), false));
        t.put(tool("write_files",
                "Create or overwrite files of an app (paths relative to the app root, e.g. index.html, "
                        + "js/app.js). Only send the files that change. Text only (UTF-8); for small images use "
                        + "SVG or data URLs.",
                schema(new JSONObject()
                        .put("app_id", prop("string", null))
                        .put("files", filesSchema()),
                        new String[]{"app_id", "files"}), false));
        t.put(tool("read_files",
                "Read files of an app. Without 'paths' returns the list of files with sizes.",
                schema(new JSONObject()
                        .put("app_id", prop("string", null))
                        .put("paths", new JSONObject().put("type", "array").put("items", prop("string", null))),
                        new String[]{"app_id"}), true));
        t.put(tool("delete_files", "Delete files of an app.",
                schema(new JSONObject()
                        .put("app_id", prop("string", null))
                        .put("paths", new JSONObject().put("type", "array").put("items", prop("string", null))),
                        new String[]{"app_id", "paths"}), false));
        t.put(tool("build_and_install",
                "Optionally write files first (same format as write_files), then package the app as a real "
                        + "Android app on the phone, sign it with the user's key and install it (or update it, "
                        + "keeping its data). Waits up to 60 s for the outcome. Prefer passing the changed files "
                        + "here instead of a separate write_files call.",
                schema(new JSONObject()
                        .put("app_id", prop("string", null))
                        .put("files", filesSchema())
                        .put("permissions", permissionsSchema()),
                        new String[]{"app_id"}), false));
        t.put(tool("get_install_status",
                "Outcome of the last install of an app (useful if build_and_install was still waiting for the user).",
                schema(new JSONObject().put("app_id", prop("string", null)), new String[]{"app_id"}), true));
        t.put(tool("setup_native_builds",
                "Set up native builds (Kotlin, Flutter, React Native) on the user's GitHub: free GitHub Actions in a "
                        + "private repository of theirs, through the 'Eddy Builds' app that can reach only that repository. "
                        + "Call it repeatedly: each call does what it can and says the user's next step (sign in with a code, "
                        + "create a repository and install the app on it), until it says ready. Only after the user agreed, and after "
                        + "telling them it is a one-time setup and that the first build is slower than the next ones.",
                schema(new JSONObject(), new String[0]), false));
        t.put(tool("get_build_status",
                "State of the last native build of an app: running, failed (with the compiler errors to fix), or done "
                        + "(then Eddy downloads, signs and installs the APK, and this returns the install result).",
                schema(new JSONObject().put("app_id", prop("string", null)), new String[]{"app_id"}), false));
        t.put(tool("install_apk",
                "Install an APK built elsewhere (e.g. a native app you compiled in your own environment). Eddy re-signs it "
                        + "with the user's key and installs it; the phone always asks the user to confirm. Give 'url' (https, downloaded by the phone), or upload the file "
                        + "in parts: the same 'upload_id' for every part, 'part' from 1 to 'parts', 'data' = base64 of that "
                        + "part (at most 4 MB of APK per part); the install starts with the last part. With 'app_id' (an app "
                        + "created with a native type) the APK's application id must be that app's package. Apps from "
                        + "F-Droid: the APK is at https://f-droid.org/repo/<package>_<versionCode>.apk, where versionCode is "
                        + "'suggestedVersionCode' from https://f-droid.org/api/v1/packages/<package> (if you cannot read it, "
                        + "the versionCode listed on the app's f-droid.org page).",
                schema(new JSONObject()
                        .put("app_id", prop("string", "the native app this APK belongs to (recommended)"))
                        .put("url", prop("string", "https URL of the APK"))
                        .put("upload_id", prop("string", "any id, the same for all parts of one file"))
                        .put("part", prop("integer", null))
                        .put("parts", prop("integer", null))
                        .put("data", prop("string", "base64 of this part")),
                        new String[0]), false));
        return t;
    }

    private static JSONObject permissionsSchema() throws Exception {
        JSONArray names = new JSONArray();
        for (String f : Projects.FEATURES.keySet()) names.put(f);
        return new JSONObject().put("type", "array")
                .put("items", new JSONObject().put("type", "string").put("enum", names))
                .put("description", "Device features and powers the app uses. Only declare what it needs: the user sees them. "
                        + "Omit to keep the current ones.");
    }

    private static JSONObject filesSchema() throws Exception {
        return new JSONObject().put("type", "array").put("items", new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("path", prop("string", null))
                        .put("content", prop("string", null))
                        .put("encoding", prop("string", "'base64' for binary files such as icon.png; text otherwise")))
                .put("required", new JSONArray().put("path").put("content")));
    }

    private static JSONObject tool(String name, String description, JSONObject schema, boolean readOnly)
            throws Exception {
        return new JSONObject().put("name", name).put("description", description).put("inputSchema", schema)
                .put("annotations", new JSONObject().put("readOnlyHint", readOnly));
    }

    private static JSONObject schema(JSONObject props, String[] required) throws Exception {
        JSONArray req = new JSONArray();
        for (String r : required) req.put(r);
        return new JSONObject().put("type", "object").put("properties", props).put("required", req);
    }

    private static JSONObject prop(String type, String description) throws Exception {
        JSONObject o = new JSONObject().put("type", type);
        if (description != null) o.put("description", description);
        return o;
    }

    // ------------------------------------------------------------------ tool calls

    private JSONObject callTool(String name, JSONObject args) throws Exception {
        if (args == null) args = new JSONObject();
        Log.get(ctx).i("MCP tool " + name + " " + summarize(args));
        if (disabledTools(ctx).contains(name)) return toolResult("The user turned off the tool " + name + " in Eddy.", true);
        try {
            String text;
            switch (name) {
                case "get_device_status": text = DeviceStatus.report(ctx); break;
                case "get_eddy_guide": text = GUIDE; break;
                case "list_apps": text = listApps(); break;
                case "create_app":
                    synchronized (lockFor(args.optString("app_id"))) { text = createApp(args); }
                    break;
                case "write_files":
                    synchronized (lockFor(args.optString("app_id"))) {
                        Busy.set(ctx.getString(R.string.busy_writing, appName(args)));
                        try { text = writeFiles(args); } finally { Busy.clear(); }
                    }
                    break;
                case "read_files": text = readFiles(args); break;
                case "delete_files":
                    synchronized (lockFor(args.optString("app_id"))) { text = deleteFiles(args); }
                    break;
                case "build_and_install":
                    try { text = buildAndInstall(args); } finally { Busy.clear(); }
                    break;
                case "get_install_status": text = installStatus(args); break;
                case "setup_native_builds": text = Github.setup(ctx, true); break;
                case "get_build_status":
                    try { text = buildStatus(args); } finally { Busy.clear(); }
                    break;
                case "install_apk":
                    try { text = installApk(args); } finally { Busy.clear(); }
                    break;
                default: return toolResult("Unknown tool: " + name, true);
            }
            return toolResult(text, false);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return toolResult("Error: " + e.getMessage(), true);
        }
    }

    private static JSONObject toolResult(String text, boolean isError) throws Exception {
        return new JSONObject()
                .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", text)))
                .put("isError", isError);
    }

    private String listApps() throws Exception {
        List<Projects.Project> all = Projects.all(ctx);
        if (all.isEmpty()) return "No apps yet. Use create_app.";
        StringBuilder sb = new StringBuilder();
        for (Projects.Project p : all) {
            sb.append("- ").append(p.id).append(" \"").append(p.name).append("\" package=").append(p.packageName)
                    .append(" built versionCode=").append(p.versionCode)
                    .append(" installed=").append(installedVersion(p.packageName))
                    .append(" permissions=").append(p.permissions)
                    .append(" files=").append(Projects.listFiles(p.wwwDir())).append('\n');
        }
        return sb.toString();
    }

    private String createApp(JSONObject a) throws Exception {
        UserKey key = UserKey.loadOrCreate(ctx, Log.get(ctx));
        String ns = "u" + key.certSha256().replace(":", "").substring(0, 8).toLowerCase();
        String type = a.optString("type", "web");
        if (!Projects.TYPES.contains(type)) throw new IllegalArgumentException("type must be one of " + Projects.TYPES);
        Projects.Project p = Projects.create(ctx, a.optString("app_id"), a.optString("name"), ns);
        p.type = type;
        if (a.has("permissions") && !Projects.isNative(p)) p.permissions = Projects.features(a.optJSONArray("permissions"));
        p.save();
        if (Projects.isNative(p)) {
            StringBuilder names = new StringBuilder();
            for (java.util.Map.Entry<String, String> e : NativeScaffold.files(p).entrySet()) {
                File dst = Projects.resolve(p, e.getKey());
                //noinspection ResultOfMethodCallIgnored
                dst.getParentFile().mkdirs();
                Files.write(dst.toPath(), e.getValue().getBytes(StandardCharsets.UTF_8));
                names.append(' ').append(e.getKey());
            }
            return "Created native app '" + p.id + "' (" + type + ") with a starter project that builds:" + names
                    + ". Read and change these files (read_files), keep the build settings that take the application id "
                    + "and version from Eddy. Its Android application id MUST be " + p.packageName + ". "
                    + (Github.ready(ctx)
                    ? "Native builds are set up: build_and_install pushes it to the user's GitHub and starts the build."
                    : "Native builds on GitHub are not set up yet: propose setup_native_builds, or build it yourself if you "
                    + "can and hand the APK to install_apk.");
        }
        return "Created app '" + p.id + "' (package " + p.packageName + "). Now call build_and_install with "
                + "index.html (and any other files) in 'files'.";
    }

    private String writeFiles(JSONObject a) throws Exception {
        Projects.Project p = Projects.get(ctx, a.optString("app_id"));
        return write(p, a.getJSONArray("files"))
                + ". Call build_and_install to put the changes on the phone.";
    }

    private static String write(Projects.Project p, JSONArray files) throws Exception {
        StringBuilder sb = new StringBuilder("Wrote:");
        for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.getJSONObject(i);
            File dst = Projects.resolve(p, f.getString("path"));
            //noinspection ResultOfMethodCallIgnored
            dst.getParentFile().mkdirs();
            byte[] bytes = "base64".equals(f.optString("encoding"))
                    ? android.util.Base64.decode(f.getString("content"), android.util.Base64.DEFAULT)
                    : f.getString("content").getBytes(StandardCharsets.UTF_8);
            Files.write(dst.toPath(), bytes);
            sb.append(' ').append(f.getString("path")).append(" (").append(bytes.length).append(" B)");
        }
        return sb.toString();
    }

    private String readFiles(JSONObject a) throws Exception {
        Projects.Project p = Projects.get(ctx, a.optString("app_id"));
        JSONArray paths = a.optJSONArray("paths");
        StringBuilder sb = new StringBuilder();
        if (paths == null || paths.length() == 0) {
            sb.append("Files of ").append(p.id).append(":\n");
            for (String rel : Projects.listFiles(p.wwwDir())) {
                sb.append("- ").append(rel).append(" (").append(new File(p.wwwDir(), rel).length()).append(" B)\n");
            }
            return sb.toString();
        }
        for (int i = 0; i < paths.length(); i++) {
            File f = Projects.resolve(p, paths.getString(i));
            sb.append("=== ").append(paths.getString(i)).append(" ===\n");
            sb.append(f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : "(missing)")
                    .append('\n');
        }
        return sb.toString();
    }

    private String deleteFiles(JSONObject a) throws Exception {
        Projects.Project p = Projects.get(ctx, a.optString("app_id"));
        JSONArray paths = a.getJSONArray("paths");
        StringBuilder sb = new StringBuilder("Deleted:");
        for (int i = 0; i < paths.length(); i++) {
            File f = Projects.resolve(p, paths.getString(i));
            if (f.delete()) sb.append(' ').append(paths.getString(i));
        }
        return sb.toString();
    }

    /** Set while Eddy's own UI runs an install: the user started it, so no "updated by your assistant" notice. */
    private static final ThreadLocal<Boolean> FROM_UI = new ThreadLocal<>();

    private static boolean byAssistant() {
        return !Boolean.TRUE.equals(FROM_UI.get());
    }

    /** The same build + install the assistant uses, started from Eddy's own UI (app details → Install). */
    String buildAndInstallFromUi(String appId) throws Exception {
        Log.get(ctx).i("Install from Eddy: " + appId);
        FROM_UI.set(true);
        try {
            Projects.Project p = Projects.get(ctx, appId);
            // A prompt still waiting (web or native): show it again instead of queueing a new install behind it.
            if (InstallWaiters.reshow(ctx, p.packageName)) return "Showing the waiting install prompt again";
            if (Projects.isNative(p)) {
                // Install the last successful build again.
                if (p.lastBuild == null || p.lastBuild.isEmpty()) return "No build yet: ask your assistant to build it";
                p.installedBuild = null;
                p.save();
                return buildStatus(new JSONObject().put("app_id", appId));
            }
            return buildAndInstall(new JSONObject().put("app_id", appId));
        } finally {
            FROM_UI.remove();
            Busy.clear();
        }
    }

    private String buildAndInstall(JSONObject a) throws Exception {
        Projects.Project p;
        String wrote = "";
        long t0, built;
        boolean firstInstall;
        int sessionId;
        // Write (if asked), package and commit under the app lock; the wait for the user is outside it.
        synchronized (lockFor(a.optString("app_id"))) {
            p = Projects.get(ctx, a.optString("app_id"));
            if (Projects.isNative(p)) return startNativeBuild(p, a);
            if (a.has("permissions")) p.permissions = Projects.features(a.optJSONArray("permissions"));
            JSONArray files = a.optJSONArray("files");
            if (files != null && files.length() > 0) {
                Busy.set(ctx.getString(R.string.busy_writing, p.name));
                wrote = write(p, files) + ". ";
            }
            Busy.set(ctx.getString(R.string.busy_packaging, p.name));
            if (!new File(p.wwwDir(), "index.html").exists())
                throw new IllegalStateException("index.html is missing: pass it in 'files' or write it first");
            t0 = System.currentTimeMillis();
            p.versionCode = Math.max(p.versionCode, installedVersionCode(p.packageName)) + 1;
            File work = new File(ctx.getCacheDir(), "build-" + p.id + "-" + t0);
            //noinspection ResultOfMethodCallIgnored
            work.mkdirs();
            File unsigned = ShellPackager.build(ctx, p, new File(work, "unsigned.apk"));
            firstInstall = installedVersionCode(p.packageName) < 0;
            Busy.set(ctx.getString(R.string.busy_installing, p.name));
            sessionId = Pipeline.signAndInstall(ctx, unsigned, work, false, byAssistant());
            p.save();
            built = System.currentTimeMillis() - t0;
        }
        Log.get(ctx).i("MCP build " + p.id + " v" + p.versionCode + " in " + built + " ms, session " + sessionId);

        return waitInstall(wrote, p.name, p.versionCode, sessionId, firstInstall, built);
    }

    // ------------------------------------------------------------------ native builds on GitHub

    private String startNativeBuild(Projects.Project p, JSONObject a) throws Exception {
        if (!Github.ready(ctx)) {
            throw new IllegalStateException("'" + p.id + "' is a native app and native builds are not set up. Propose "
                    + "setup_native_builds to the user (or build it yourself and use install_apk).");
        }
        String wrote = "";
        JSONArray files = a.optJSONArray("files");
        if (files != null && files.length() > 0) wrote = write(p, files) + ". ";
        p.versionCode = Math.max(p.versionCode, installedVersionCode(p.packageName)) + 1;
        Busy.set(ctx.getString(R.string.busy_building, p.name));
        String buildId = Github.startBuild(ctx, p);
        p.lastBuild = buildId;
        p.save();
        Log.get(ctx).i("GitHub build " + p.id + " v" + p.versionCode + " started (" + buildId + ")");
        BuildWatcher.start(ctx, p.id);
        return wrote + "Pushed to " + Github.repo(ctx) + " and started the build of '" + p.name + "' version " + p.versionCode
                + ". It takes about 3-8 minutes (the first one longer). The phone installs it by itself as soon as it is "
                + "ready. Tell the user, then call get_build_status in a minute or two, and again until it is done "
                + "(it reports failures with their log, so you can fix them).";
    }

    /** Install sessions of native builds, by app: get_build_status waits on the one the watcher started. */
    private static final ConcurrentHashMap<String, Integer> NATIVE_SESSIONS = new ConcurrentHashMap<>();

    /** For {@link BuildWatcher}: installs the last build once GitHub has it; true when there is nothing left to wait for. */
    boolean watchBuild(String appId) throws Exception {
        Projects.Project p = Projects.get(ctx, appId);
        if (!Projects.isNative(p) || p.lastBuild == null || p.lastBuild.isEmpty() || p.lastBuild.equals(p.installedBuild))
            return true;
        Github.Run run = Github.findRun(ctx, p.id, p.lastBuild);
        if (run == null || !"completed".equals(run.status)) return false;
        if (!"success".equals(run.conclusion)) {
            Log.get(ctx).i("GitHub build " + p.id + " ended: " + run.conclusion);
            return true;
        }
        try {
            installBuild(p.id, run);
        } finally {
            Busy.clear();
        }
        return true;
    }

    /**
     * Downloads, signs and commits a finished build, once: returns the session, or null when that build was
     * already handed to the installer (by the watcher or by get_build_status).
     */
    private Integer installBuild(String appId, Github.Run run) throws Exception {
        synchronized (lockFor("native-install:" + appId)) {
            Projects.Project p = Projects.get(ctx, appId);
            if (p.lastBuild == null || p.lastBuild.equals(p.installedBuild)) return null;
            File dir = new File(ctx.getCacheDir(), "gh-" + p.id + "-" + System.currentTimeMillis());
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            try {
                Busy.set(ctx.getString(R.string.busy_downloading));
                File apk = new File(dir, "app.apk");
                Github.downloadApk(ctx, run.id, apk);
                ApkSigning.Meta meta = ApkSigning.readMeta(ctx, apk);
                if (!p.packageName.equals(meta.packageName)) {
                    throw new IllegalStateException("The APK's application id is " + meta.packageName + ", it must be "
                            + p.packageName + ": keep the build settings that take it from Eddy.");
                }
                Busy.set(ctx.getString(R.string.busy_installing, p.name));
                int sessionId = Pipeline.signAndInstall(ctx, apk, dir, false, byAssistant());
                p.installedBuild = p.lastBuild;
                p.save();
                NATIVE_SESSIONS.put(p.id, sessionId);
                return sessionId;
            } finally {
                deleteTree(dir);
            }
        }
    }

    private String buildStatus(JSONObject a) throws Exception {
        Projects.Project p = Projects.get(ctx, a.optString("app_id"));
        if (!Projects.isNative(p) || p.lastBuild == null || p.lastBuild.isEmpty()) return "No native build for " + p.id + ".";
        Github.Run run = Github.findRun(ctx, p.id, p.lastBuild);
        if (run == null) return "The build is queued on GitHub (not started yet). Check again in a minute.";
        if (!"completed".equals(run.status)) return "Building (" + run.status + "): " + run.url + ". Check again in a minute.";
        if (!"success".equals(run.conclusion)) {
            if ("cancelled".equals(run.conclusion)) return "The build was cancelled (a newer build replaced it, or it was stopped).";
            return "The build failed (" + run.conclusion + "). Fix the code and call build_and_install again.\n"
                    + Github.failureLog(ctx, run.id) + "\nFull log: " + run.url;
        }
        boolean firstInstall = installedVersionCode(p.packageName) < 0;
        Integer sessionId = installBuild(p.id, run);
        if (sessionId == null) sessionId = NATIVE_SESSIONS.get(p.id);
        if (sessionId == null) return installStatus(a); // installed before Eddy restarted
        return waitInstall("Built on GitHub. ", p.name, p.versionCode, sessionId, firstInstall, 0);
    }

    // ------------------------------------------------------------------ APKs built elsewhere

    private static final long MAX_APK = 300L * 1024 * 1024;

    private String installApk(JSONObject a) throws Exception {
        Projects.Project p = a.optString("app_id").isEmpty() ? null : Projects.get(ctx, a.optString("app_id"));
        File uploads = new File(ctx.getCacheDir(), "uploads");
        File apk;
        if (!a.optString("url").isEmpty()) {
            String url = a.optString("url");
            if (!url.startsWith("https://")) throw new IllegalArgumentException("url must be https");
            File dir = new File(uploads, "url-" + System.currentTimeMillis());
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            apk = new File(dir, "app.apk");
            Busy.set(ctx.getString(R.string.busy_downloading));
            download(url, apk);
        } else {
            String id = a.optString("upload_id");
            int part = a.optInt("part"), parts = a.optInt("parts");
            if (!id.matches("[A-Za-z0-9_-]{1,64}") || part < 1 || parts < 1 || part > parts || parts > 200 || !a.has("data")) {
                throw new IllegalArgumentException("Give url, or upload_id + part (1..parts) + parts + data (base64)");
            }
            File dir = new File(uploads, "up-" + id);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            byte[] bytes = android.util.Base64.decode(a.getString("data"), android.util.Base64.DEFAULT);
            Files.write(new File(dir, "part-" + part).toPath(), bytes);
            int have = 0;
            long total = 0;
            for (int i = 1; i <= parts; i++) {
                File f = new File(dir, "part-" + i);
                if (f.exists()) { have++; total += f.length(); }
            }
            if (total > MAX_APK) throw new IllegalArgumentException("APK too large");
            if (have < parts) return "Received part " + part + " of " + parts + " (" + have + " so far). Send the rest.";
            apk = new File(dir, "app.apk");
            try (java.io.OutputStream out = new java.io.FileOutputStream(apk)) {
                for (int i = 1; i <= parts; i++) Files.copy(new File(dir, "part-" + i).toPath(), out);
            }
        }
        try {
            ApkSigning.Meta meta = ApkSigning.readMeta(ctx, apk);
            if (p != null && !p.packageName.equals(meta.packageName)) {
                throw new IllegalArgumentException("This APK's application id is " + meta.packageName + ", but app '" + p.id
                        + "' must be " + p.packageName + ". Rebuild it with that application id.");
            }
            boolean firstInstall = installedVersionCode(meta.packageName) < 0;
            Busy.set(ctx.getString(R.string.busy_installing, p != null ? p.name : meta.label));
            // An APK from elsewhere: Android always asks the user, even for an update of an app they have.
            int sessionId = Pipeline.signAndInstall(ctx, apk, apk.getParentFile(), true, byAssistant());
            if (p != null) {
                p.versionCode = meta.versionCode;
                p.save();
            }
            return waitInstall("", p != null ? p.name : meta.label, meta.versionCode, sessionId, firstInstall, 0);
        } finally {
            deleteTree(apk.getParentFile());
        }
    }

    private static void download(String url, File dst) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(true);
        if (c.getResponseCode() != 200) throw new IllegalArgumentException("Download failed: HTTP " + c.getResponseCode());
        long n = 0;
        try (java.io.InputStream in = c.getInputStream(); java.io.OutputStream out = new java.io.FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            for (int r; (r = in.read(buf)) > 0; ) {
                n += r;
                if (n > MAX_APK) throw new IllegalArgumentException("APK too large");
                out.write(buf, 0, r);
            }
        }
    }

    private static void deleteTree(File f) {
        File[] kids = f.isDirectory() ? f.listFiles() : null;
        if (kids != null) for (File k : kids) deleteTree(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** Waits for the user's answer to an install, and says what happened (or that the phone is still waiting). */
    private String waitInstall(String prefix, String name, long versionCode, int sessionId, boolean firstInstall, long built)
            throws Exception {
        CompletableFuture<InstallWaiters.Outcome> f = InstallWaiters.register(sessionId);
        Busy.set(ctx.getString(R.string.busy_confirm));
        try {
            InstallWaiters.Outcome o = f.get(INSTALL_WAIT_SECONDS, TimeUnit.SECONDS);
            if (o.success) {
                return prefix + "Installed '" + name + "' version " + versionCode + " on the phone"
                        + (built > 0 ? " (built and signed in " + built + " ms)" : "")
                        + ". The user can open it from the app drawer or home screen.";
            }
            return prefix + "Install of '" + name + "' did not complete: " + o.text + ". " + failureHint(o.text);
        } catch (TimeoutException e) {
            return prefix + "Signed '" + name + "' version " + versionCode + "; the phone is waiting for the user. "
                    + (firstInstall
                    ? "First install: the user must confirm 'Install' on the phone (tap the notification if needed), "
                    : "")
                    + "If Google Play Protect asks, the user taps 'Scan app', or 'More details' then 'Install without scanning'. "
                    + "Use get_install_status to check the outcome.";
        }
    }

    /** What the assistant should do or tell the user after a failed install. */
    static String failureHint(String outcome) {
        String o = outcome == null ? "" : outcome.toLowerCase(java.util.Locale.ROOT);
        if (o.contains("verif"))
            return "Android blocked it because the app is not registered with Google (developer verification). "
                    + "Call get_device_status and guide the user through allowing unverified apps.";
        if (o.contains("aborted"))
            return "The user cancelled a dialog (install prompt or Play Protect). Ask them, then call build_and_install again.";
        if (o.contains("blocked"))
            return "Something on the phone blocked it, possibly Play Protect. Call get_device_status and tell the user.";
        if (o.contains("conflict") || o.contains("signature"))
            return "An app with the same package but a different signature is installed: the user must uninstall it first.";
        return "Call get_device_status to check the phone, then try build_and_install again.";
    }

    private String installStatus(JSONObject a) throws Exception {
        Projects.Project p = Projects.get(ctx, a.optString("app_id"));
        String last = InstallWaiters.last(p.packageName);
        return "App " + p.id + ": built versionCode=" + p.versionCode + ", installed versionCode="
                + installedVersion(p.packageName) + (last != null ? ", last result: " + last : "");
    }

    private long installedVersionCode(String pkg) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(pkg, 0);
            return pi.getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return -1;
        }
    }

    private String installedVersion(String pkg) {
        long v = installedVersionCode(pkg);
        return v < 0 ? "not installed" : String.valueOf(v);
    }

    private String appName(JSONObject args) {
        try {
            return Projects.get(ctx, args.optString("app_id")).name;
        } catch (Exception e) {
            return args.optString("app_id");
        }
    }

    private static String summarize(JSONObject args) {
        String s = args.toString();
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
