package app.eddy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps the phone connected to the relay so Claude can reach the MCP server living in this app.
 * On Eddy's relay the link is a WebSocket, closed when idle if the relay can wake the phone by push ({@link Push}).
 * On other relays the phone long-polls over HTTPS:
 * GET {relay}/phone/{secret}/next returns the next JSON-RPC message from Claude,
 * POST {relay}/phone/{secret}/reply sends the answer back.
 */
public class RelayService extends Service {
    static final String PREF_RELAY = "relay_url";
    static final String PREF_SECRET = "mcp_secret";
    static final String PREF_ENABLED = "relay_enabled";
    private static final String CHANNEL = "relay";
    /**
     * Connection state shown in the UI: OFFLINE, CONNECTED, RECONNECTING, or STANDBY: the link is closed but the
     * relay can wake the phone with a push (see {@link Push}), so the assistant still reaches it.
     */
    public static final String OFFLINE = "offline", CONNECTED = "connected", RECONNECTING = "reconnecting",
            STANDBY = "standby";
    /** With push, the link closes after this long with nothing to do. */
    private static final long IDLE_MS = 2 * 60_000;

    /** The assistant can reach the phone (connected now, or woken on demand). */
    public static boolean reachable(String s) {
        return CONNECTED.equals(s) || STANDBY.equals(s);
    }
    private static volatile String status = OFFLINE;

    /** Notified on the main thread whenever the connection state changes. */
    public interface StatusListener { void onStatus(String status); }
    private static final java.util.concurrent.CopyOnWriteArrayList<StatusListener> LISTENERS =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    public static void addListener(StatusListener l) { LISTENERS.add(l); }
    public static void removeListener(StatusListener l) { LISTENERS.remove(l); }

    private static void publish(String s) {
        if (s.equals(status)) return;
        status = s;
        MAIN.post(() -> { for (StatusListener l : LISTENERS) l.onStatus(s); });
    }

    /** Changes the state and keeps the foreground notification in sync with it. */
    private void setStatus(String s) {
        boolean changed = !s.equals(status);
        publish(s);
        if (changed && running) {
            try {
                getSystemService(NotificationManager.class).notify(1, notification());
            } catch (SecurityException ignored) {
                // notifications not allowed
            }
        }
    }

    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        boolean connected = CONNECTED.equals(status);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_eddy)
                .setContentTitle(getString(connected ? R.string.notif_connected_title : R.string.notif_connecting_title))
                .setContentText(getString(R.string.notif_connected_text))
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }

    private volatile boolean running;
    private volatile long lastActivity = System.currentTimeMillis();
    private final java.util.concurrent.atomic.AtomicInteger inFlight = new java.util.concurrent.atomic.AtomicInteger();
    /** The open WebSocket to the relay, if any (closed on stop to unblock its reader). */
    private volatile WebSocketClient socket;
    private final java.util.concurrent.ScheduledExecutorService keepalive =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private Thread loop;
    private final ExecutorService workers = Executors.newFixedThreadPool(4);

    // ------------------------------------------------------------------ public helpers

    public static String secret(Context ctx) {
        SharedPreferences p = SessionInstaller.prefs(ctx);
        String s = p.getString(PREF_SECRET, null);
        if (s == null) {
            byte[] b = new byte[24];
            new SecureRandom().nextBytes(b);
            s = Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            p.edit().putString(PREF_SECRET, s).apply();
        }
        return s;
    }

    /** Eddy's own relay (Cloudflare Workers, relay-worker/), used unless the user set theirs in Developer Tools. */
    static final String DEFAULT_RELAY = "https://eddy-relay.eddy-app.workers.dev";

    public static String relayUrl(Context ctx) {
        String u = SessionInstaller.prefs(ctx).getString(PREF_RELAY, "").trim();
        if (u.isEmpty()) u = DEFAULT_RELAY;
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    static final String PREF_CHECK = "relay_check";
    /** An assistant is known to use this phone: a pairing was allowed, or a request arrived. Cleared on revoke. */
    static final String PREF_PAIRED = "assistant_paired";

    static boolean paired(Context ctx) {
        return SessionInstaller.prefs(ctx).getBoolean(PREF_PAIRED, false);
    }

    /** Marks the assistant as present and tells the UI (through the status listeners). */
    static void setPaired(Context ctx, boolean on) {
        if (paired(ctx) == on) return;
        SessionInstaller.prefs(ctx).edit().putBoolean(PREF_PAIRED, on).apply();
        String s = status;
        MAIN.post(() -> { for (StatusListener l : LISTENERS) l.onStatus(s); });
    }
    static final int PROTOCOL = 1;

    /** Outcome of {@link #check}: problem is null when the relay works. */
    static final class Check {
        String problem;
        long roundTripMs = -1;
        /** What /health says: sign-in ("oauth") and whether the phone can use a WebSocket. */
        boolean oauth, websocket;
    }

    static final String PREF_RELAY_AUTH = "relay_auth", PREF_RELAY_WS = "relay_ws";

    /** Saves what a checked relay supports, so the connection and the connector URL match it. */
    static void rememberKind(Context ctx, Check c) {
        SessionInstaller.prefs(ctx).edit().putString(PREF_RELAY_AUTH, c.oauth ? "oauth" : "none")
                .putBoolean(PREF_RELAY_WS, c.websocket).apply();
    }

    /** Eddy's own relay (hosted on Cloudflare), as opposed to one the user runs. */
    static boolean isDefault(Context ctx) {
        return DEFAULT_RELAY.equals(relayUrl(ctx));
    }

    private static boolean useWebSocket(Context ctx) {
        return isDefault(ctx) || SessionInstaller.prefs(ctx).getBoolean(PREF_RELAY_WS, false);
    }

    /**
     * Validates a relay in two steps, blocking:
     * 1) GET /health must say {"ok": true, "service": "eddy-relay", "protocol": 1};
     * 2) a full round trip on a throwaway channel: this phone long-polls /phone/{tmp}/next while it sends an
     *    MCP ping to /mcp/{tmp}, answers it through /phone/{tmp}/reply and expects the response back,
     *    exactly the path the assistant's requests take.
     */
    static Check check(String base) {
        Check r = new Check();
        String b = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        if (b.startsWith("http://")) { r.problem = "not_https"; return r; }
        if (!b.startsWith("https://")) { r.problem = "not_url"; return r; }
        try {
            new URL(b);
        } catch (java.net.MalformedURLException e) {
            r.problem = "not_url";
            return r;
        }
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(b + "/health").openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            if (c.getResponseCode() != 200) { r.problem = "not_relay"; return r; }
            JSONObject h = new JSONObject(readAll(c.getInputStream()));
            c.disconnect();
            if (!h.optBoolean("ok") || !"eddy-relay".equals(h.optString("service"))) { r.problem = "not_relay"; return r; }
            if (h.optInt("protocol") != PROTOCOL) { r.problem = "protocol"; return r; }
            r.oauth = "oauth".equals(h.optString("auth"));
            org.json.JSONArray tr = h.optJSONArray("transport");
            for (int i = 0; tr != null && i < tr.length(); i++) if ("websocket".equals(tr.optString(i))) r.websocket = true;
            if (r.websocket) return checkSocket(b, r);
            if (r.oauth) return checkPing(b, r);
        } catch (org.json.JSONException e) {
            r.problem = "not_relay";
            return r;
        } catch (Exception e) {
            r.problem = "unreachable";
            return r;
        }
        // round trip on a throwaway channel
        byte[] rnd = new byte[18];
        new SecureRandom().nextBytes(rnd);
        String tmp = "check_" + Base64.encodeToString(rnd, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        Thread phone = new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(b + "/phone/" + tmp + "/next").openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(30000);
                if (c.getResponseCode() != 200) return;
                JSONObject msg = new JSONObject(readAll(c.getInputStream()));
                HttpURLConnection rep = (HttpURLConnection) new URL(b + "/phone/" + tmp + "/reply").openConnection();
                rep.setRequestMethod("POST");
                rep.setDoOutput(true);
                rep.setRequestProperty("Content-Type", "application/json");
                byte[] body = new JSONObject().put("jsonrpc", "2.0").put("id", msg.get("id")).put("result", new JSONObject())
                        .toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream o = rep.getOutputStream()) { o.write(body); }
                rep.getResponseCode();
            } catch (Exception ignored) {
            }
        });
        phone.setDaemon(true);
        phone.start();
        try {
            for (int attempt = 0; attempt < 5; attempt++) {
                Thread.sleep(attempt == 0 ? 600 : 800); // let the long poll reach the relay first
                long t0 = System.currentTimeMillis();
                HttpURLConnection c = (HttpURLConnection) new URL(b + "/mcp/" + tmp).openConnection();
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setConnectTimeout(8000);
                c.setReadTimeout(20000);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("Accept", "application/json, text/event-stream");
                try (OutputStream o = c.getOutputStream()) {
                    o.write("{\"jsonrpc\":\"2.0\",\"id\":\"eddy-check\",\"method\":\"ping\"}".getBytes(StandardCharsets.UTF_8));
                }
                JSONObject resp = new JSONObject(readAll(c.getInputStream()));
                if (resp.has("result") && "eddy-check".equals(resp.optString("id"))) {
                    r.roundTripMs = System.currentTimeMillis() - t0;
                    return r;
                }
                // -32000: the throwaway poll is not registered yet, try again
            }
        } catch (Exception ignored) {
        }
        r.problem = "roundtrip";
        return r;
    }

    /**
     * A relay with sign-in (Eddy's) has no unauthenticated assistant route to test, so the check opens the
     * phone's WebSocket on a throwaway channel and expects a "pong" to a "ping".
     */
    private static Check checkSocket(String b, Check r) {
        byte[] rnd = new byte[18];
        new SecureRandom().nextBytes(rnd);
        String tmp = "check_" + Base64.encodeToString(rnd, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        long t0 = System.currentTimeMillis();
        try (WebSocketClient ws = WebSocketClient.connect(new URL(b + "/phone/" + tmp + "/ws"), 8000, 10000)) {
            ws.sendText("ping");
            if ("pong".equals(ws.read())) {
                r.roundTripMs = System.currentTimeMillis() - t0;
                return r;
            }
        } catch (Exception ignored) {
        }
        r.problem = "roundtrip";
        return r;
    }

    /** A relay with sign-in and long poll only (relay.py): its phone side answers a ping. */
    private static Check checkPing(String b, Check r) {
        long t0 = System.currentTimeMillis();
        try {
            byte[] rnd = new byte[18];
            new SecureRandom().nextBytes(rnd);
            String tmp = "check_" + Base64.encodeToString(rnd, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            HttpURLConnection c = (HttpURLConnection) new URL(b + "/phone/" + tmp + "/ping").openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            if (c.getResponseCode() == 200 && new JSONObject(readAll(c.getInputStream())).optBoolean("pong")) {
                r.roundTripMs = System.currentTimeMillis() - t0;
                return r;
            }
        } catch (Exception ignored) {
        }
        r.problem = "roundtrip";
        return r;
    }

    /** Remembers the last check so the assistant can be told (get_device_status). */
    static void rememberCheck(Context ctx, String url, Check c) {
        String s = (c.problem == null ? "works, round trip " + c.roundTripMs + " ms" : "failed (" + c.problem + ")")
                + ", checked " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT).format(new java.util.Date())
                + " for " + url;
        SessionInstaller.prefs(ctx).edit().putString(PREF_CHECK, s).apply();
    }

    /** Eddy's relay signs the assistant in (OAuth + pairing code); a custom relay uses the channel in the URL. */
    static boolean signIn(Context ctx) {
        return isDefault(ctx) || "oauth".equals(SessionInstaller.prefs(ctx).getString(PREF_RELAY_AUTH, ""));
    }

    /** The URL the user adds to the assistant as a custom connector. */
    public static String mcpUrl(Context ctx) {
        String r = relayUrl(ctx);
        if (r.isEmpty()) return "";
        return signIn(ctx) ? r + "/mcp" : r + "/mcp/" + secret(ctx);
    }

    /** What the relay knows about a pairing code: {state, client, host}. Blocking. */
    static JSONObject pairing(Context ctx, String code) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(relayUrl(ctx) + "/pair/" + code).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        return new JSONObject(readAll(c.getInputStream()));
    }

    /** Approves (hands over this phone's channel) or denies a pairing code. Blocking. */
    static boolean decide(Context ctx, String code, boolean approve) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(relayUrl(ctx) + "/pair/" + code + (approve ? "/approve" : "/deny")).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream o = c.getOutputStream()) {
            o.write(new JSONObject().put("channel", secret(ctx)).toString().getBytes(StandardCharsets.UTF_8));
        }
        boolean ok = c.getResponseCode() == 200;
        if (ok && approve) setPaired(ctx, true);
        return ok;
    }

    /**
     * Cuts every assistant off: the relay marks the old channel revoked (their tokens stop working) and the
     * phone moves to a new channel. They must sign in again. Blocking.
     */
    static void revoke(Context ctx) throws Exception {
        String old = secret(ctx);
        HttpURLConnection c = (HttpURLConnection) new URL(relayUrl(ctx) + "/phone/" + old + "/revoke").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        int code = c.getResponseCode();
        if (signIn(ctx) && code != 204) throw new IllegalStateException("HTTP " + code);
        SessionInstaller.prefs(ctx).edit().remove(PREF_SECRET).commit();
        secret(ctx); // a new channel
        setPaired(ctx, false);
    }

    public static String status() {
        return status;
    }

    public static void start(Context ctx) {
        SessionInstaller.prefs(ctx).edit().putBoolean(PREF_ENABLED, true).apply();
        ctx.startForegroundService(new Intent(ctx, RelayService.class));
    }

    public static void stop(Context ctx) {
        SessionInstaller.prefs(ctx).edit().putBoolean(PREF_ENABLED, false).apply();
        ctx.stopService(new Intent(ctx, RelayService.class));
        Context app = ctx.getApplicationContext();
        new Thread(() -> Push.unregister(app), "push-unregister").start();
        publish(OFFLINE);
    }

    /** A push from the relay: open the link (the user's choice to be connected is unchanged). */
    static void wake(Context ctx) {
        try {
            ctx.startForegroundService(new Intent(ctx, RelayService.class));
        } catch (RuntimeException e) {
            // Android refused a start from the background (UnifiedPush without the battery exemption)
            Log.get(ctx).i("Relay: can't start from the background (" + e.getClass().getSimpleName()
                    + "): Eddy must be allowed to run in the background");
        }
    }

    // ------------------------------------------------------------------ service

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.channel_relay),
                NotificationManager.IMPORTANCE_LOW));
        if (!running && !STANDBY.equals(status)) publish(RECONNECTING); // "connecting" until the relay answers
        lastActivity = System.currentTimeMillis();
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        if (!running) {
            running = true;
            // Eddy's relay holds the phone on a WebSocket (idle costs nothing there); others use the long poll.
            loop = new Thread(useWebSocket(this) ? this::socketLoop : this::pollLoop, "relay-link");
            loop.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (loop != null) loop.interrupt();
        WebSocketClient ws = socket;
        // closing TLS writes a close_notify: never on the main thread (NetworkOnMainThreadException)
        if (ws != null) new Thread(ws::close, "relay-close").start();
        keepalive.shutdownNow();
        workers.shutdownNow();
        boolean standby = SessionInstaller.prefs(this).getBoolean(PREF_ENABLED, false) && Push.ready(this);
        publish(standby ? STANDBY : OFFLINE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void pollLoop() {
        Log log = Log.get(this);
        McpServer server = new McpServer(this);
        String base = relayUrl(this);
        String secret = secret(this);
        if (base.isEmpty()) {
            publish(OFFLINE);
            log.i("Relay: no address set");
            stopSelf();
            return;
        }
        log.i("Relay: connecting to " + base);
        int failures = 0;
        while (running) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(base + "/phone/" + secret + "/next").openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(40000);
                // The relay counts the phone as online as soon as this request reaches it: mark it
                // connected now, not when the long poll returns (up to 25 s later).
                c.connect();
                if (failures > 0 || !CONNECTED.equals(status)) log.i("Relay: connected");
                setStatus(CONNECTED);
                int code = c.getResponseCode();
                failures = 0;
                if (code == 200) {
                    JSONObject msg = new JSONObject(readAll(c.getInputStream()));
                    if (msg.has("method")) setPaired(this, true);
                    // Tool calls can take a while (build + install): handle them off the poll thread.
                    workers.execute(() -> {
                        JSONObject resp = server.handle(msg);
                        if (resp != null) postReply(base, secret, resp);
                    });
                } else if (code != 204) {
                    throw new IllegalStateException("HTTP " + code);
                }
                c.disconnect();
            } catch (Exception e) {
                if (!running) break;
                failures++;
                setStatus(RECONNECTING);
                if (failures == 1 || failures % 10 == 0) log.i("Relay: error " + e + ", retrying");
                try {
                    Thread.sleep(Math.min(30000, 2000L * failures));
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
    }

    /**
     * The relay link over a WebSocket: messages arrive as text frames, answers go back on the same socket
     * (or by POST /reply if the socket dropped meanwhile). A "ping" every 30 s keeps NATs open and proves the
     * link alive: the relay answers "pong" without waking up; 70 s of silence means a dead link.
     */
    private void socketLoop() {
        Log log = Log.get(this);
        McpServer server = new McpServer(this);
        String base = relayUrl(this);
        String secret = secret(this);
        log.i("Relay: connecting to " + base + " (WebSocket)");
        java.util.concurrent.ScheduledFuture<?> pings = keepalive.scheduleWithFixedDelay(() -> {
            WebSocketClient ws = socket;
            if (ws != null) try { ws.sendText("ping"); } catch (Exception ignored) { }
            // nothing to do for a while and the relay can wake us: close the link, the push brings it back
            if (inFlight.get() == 0 && System.currentTimeMillis() - lastActivity > IDLE_MS && Push.ready(this)) {
                log.i("Relay: idle, closing the link (a push wakes it)");
                stopSelf();
            }
        }, 30, 30, java.util.concurrent.TimeUnit.SECONDS);
        int failures = 0;
        while (running) {
            WebSocketClient ws = null;
            try {
                ws = WebSocketClient.connect(new URL(base + "/phone/" + secret + "/ws"), 15000, 70000);
                socket = ws;
                ws.sendText("ready"); // the relay hands over requests that woke the phone
                if (failures > 0 || !CONNECTED.equals(status)) log.i("Relay: connected");
                setStatus(CONNECTED);
                failures = 0;
                workers.execute(() -> Push.register(this));
                while (running) {
                    String text = ws.read();
                    if (text == null) break; // closed by the relay
                    if ("pong".equals(text)) continue;
                    JSONObject msg = new JSONObject(text);
                    if (msg.has("method")) setPaired(this, true);
                    WebSocketClient link = ws;
                    lastActivity = System.currentTimeMillis();
                    inFlight.incrementAndGet();
                    // tool calls can take a while (build + install): handle them off the reading thread
                    workers.execute(() -> {
                        try {
                            JSONObject resp = server.handle(msg);
                            if (resp == null) return;
                            try {
                                link.sendText(resp.toString());
                            } catch (Exception e) {
                                postReply(base, secret, resp); // the socket dropped: the relay also takes HTTP replies
                            }
                        } finally {
                            lastActivity = System.currentTimeMillis();
                            inFlight.decrementAndGet();
                        }
                    });
                }
                if (ws.closeCode() == 4001) {
                    log.i("Relay: access was revoked for this channel");
                    break;
                }
                throw new IOException("closed (" + ws.closeCode() + ")");
            } catch (Exception e) {
                if (!running) break;
                failures++;
                setStatus(RECONNECTING);
                if (failures == 1 || failures % 10 == 0) log.i("Relay: error " + e + ", retrying");
                try {
                    Thread.sleep(Math.min(30000, 2000L * failures));
                } catch (InterruptedException ie) {
                    break;
                }
            } finally {
                if (ws != null) ws.close();
                socket = null;
            }
        }
        pings.cancel(true);
    }

    private void postReply(String base, String secret, JSONObject resp) {
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(base + "/phone/" + secret + "/reply").openConnection();
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("Content-Type", "application/json");
                byte[] body = resp.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body);
                }
                c.getResponseCode();
                c.disconnect();
                return;
            } catch (Exception e) {
                Log.get(this).e("Relay: sending the reply failed", e);
            }
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try (InputStream is = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            return bos.toString("UTF-8");
        }
    }
}
