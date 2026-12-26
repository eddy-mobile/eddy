package app.eddy;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Base64;

import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Wake-up by push, on Eddy's relay only: the relay keeps how to reach the phone and, when a request arrives while
 * the phone is not connected, sends a push with no content. Eddy then opens the relay link, takes the request, and
 * drops the link again after a while with nothing to do.
 *
 * Two ways: Google (Firebase Cloud Messaging, the default) or UnifiedPush, set up by the user in Developer Tools
 * with a UnifiedPush app (e.g. ntfy, on its own server if they like). Without either, Eddy stays connected.
 */
final class Push {
    /** "channel|token-or-endpoint" the relay has: a new channel, token or endpoint registers again. */
    private static final String PREF_REGISTERED = "push_registered";
    private static final String PREF_TOKEN = "push_token";
    /** UnifiedPush: the app that delivers (distributor), our instance token with it, and the endpoint it gave. */
    static final String PREF_UP_APP = "up_app", PREF_UP_TOKEN = "up_token", PREF_UP_ENDPOINT = "up_endpoint";

    private static final String UP_REGISTER = "org.unifiedpush.android.distributor.REGISTER";
    private static final String UP_UNREGISTER = "org.unifiedpush.android.distributor.UNREGISTER";
    private static final String UP_ACK = "org.unifiedpush.android.distributor.MESSAGE_ACK";
    static final String UP_NEW_ENDPOINT = "org.unifiedpush.android.connector.NEW_ENDPOINT";
    static final String UP_FAILED = "org.unifiedpush.android.connector.REGISTRATION_FAILED";
    static final String UP_UNREGISTERED = "org.unifiedpush.android.connector.UNREGISTERED";
    static final String UP_MESSAGE = "org.unifiedpush.android.connector.MESSAGE";

    private Push() {}

    static SharedPreferences prefs(Context ctx) {
        return SessionInstaller.prefs(ctx);
    }

    static boolean unifiedPush(Context ctx) {
        return !prefs(ctx).getString(PREF_UP_ENDPOINT, "").isEmpty();
    }

    static boolean google(Context ctx) {
        try {
            return !FirebaseApp.getApps(ctx).isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /** What the relay is given to wake the phone ("" = nothing). */
    private static String target(Context ctx) {
        return unifiedPush(ctx) ? prefs(ctx).getString(PREF_UP_ENDPOINT, "") : prefs(ctx).getString(PREF_TOKEN, "");
    }

    /** True when the relay can wake this phone: the link may close while idle. */
    static boolean ready(Context ctx) {
        String target = target(ctx);
        return RelayService.isDefault(ctx) && !target.isEmpty()
                && (RelayService.secret(ctx) + "|" + target).equals(prefs(ctx).getString(PREF_REGISTERED, ""));
    }

    /** UnifiedPush messages are plain broadcasts: Android lets the link start from them only with this exemption. */
    static boolean backgroundAllowed(Context ctx) {
        return ctx.getSystemService(android.os.PowerManager.class).isIgnoringBatteryOptimizations(ctx.getPackageName());
    }

    /** For the assistant: how the phone is woken. */
    static String describe(Context ctx) {
        if (!RelayService.isDefault(ctx)) return "none (the user's relay: always connected)";
        if (unifiedPush(ctx)) return "UnifiedPush through " + appLabel(ctx, prefs(ctx).getString(PREF_UP_APP, ""))
                + (ready(ctx) ? "" : " (not registered with the relay yet)")
                + (backgroundAllowed(ctx) ? "" : " (NOT WORKING: Eddy is battery-optimized, so Android does not let a "
                + "push start it; the user must set Eddy's battery usage to Unrestricted)");
        if (google(ctx)) return "Google push" + (ready(ctx) ? "" : " (not registered with the relay yet)");
        return "none (no Google Play services: always connected)";
    }

    /** Hands the token or endpoint to the relay if it does not have it yet. Blocking; call off the main thread. */
    static synchronized void register(Context ctx) {
        if (!RelayService.isDefault(ctx)) return;
        Log log = Log.get(ctx);
        try {
            if (!unifiedPush(ctx)) {
                if (!google(ctx)) return;
                String token = com.google.android.gms.tasks.Tasks.await(FirebaseMessaging.getInstance().getToken(),
                        20, TimeUnit.SECONDS);
                prefs(ctx).edit().putString(PREF_TOKEN, token).apply();
            }
            String target = target(ctx);
            String key = RelayService.secret(ctx) + "|" + target;
            if (target.isEmpty()) return;
            // Sent on every connection: the relay may have dropped it (e.g. Google said the token changed).
            boolean known = key.equals(prefs(ctx).getString(PREF_REGISTERED, ""));
            JSONObject body = unifiedPush(ctx) ? new JSONObject().put("endpoint", target) : new JSONObject().put("token", target);
            if (post(ctx, body) == 204) {
                prefs(ctx).edit().putString(PREF_REGISTERED, key).apply();
                if (!known) log.i("Push: the relay can wake this phone (" + (unifiedPush(ctx) ? "UnifiedPush" : "Google") + ")");
            }
        } catch (Exception e) {
            log.i("Push: not available (" + e.getMessage() + "), staying connected");
        }
    }

    /** Tells the relay not to wake this phone (Disconnect). Blocking. */
    static void unregister(Context ctx) {
        if (prefs(ctx).getString(PREF_REGISTERED, "").isEmpty()) return;
        try {
            post(ctx, new JSONObject());
        } catch (Exception ignored) {
            // the relay forgets it anyway once the push fails or the channel is revoked
        }
        prefs(ctx).edit().remove(PREF_REGISTERED).apply();
    }

    private static int post(Context ctx, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(RelayService.relayUrl(ctx) + "/phone/"
                + RelayService.secret(ctx) + "/push").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream o = c.getOutputStream()) {
            o.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        c.disconnect();
        return code;
    }

    private static void wake(Context ctx, String how) {
        if (!prefs(ctx).getBoolean(RelayService.PREF_ENABLED, false) || !RelayService.paired(ctx)) return;
        Log.get(ctx).i("Push: woken by the relay (" + how + ")");
        RelayService.wake(ctx);
    }

    // ------------------------------------------------------------------ UnifiedPush

    /** The UnifiedPush apps on this phone (package names). */
    static java.util.List<String> unifiedPushApps(Context ctx) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (ResolveInfo r : ctx.getPackageManager().queryBroadcastReceivers(new Intent(UP_REGISTER), 0)) {
            String pkg = r.activityInfo.packageName;
            if (!pkg.equals(ctx.getPackageName()) && !out.contains(pkg)) out.add(pkg);
        }
        return out;
    }

    static String appLabel(Context ctx, String pkg) {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return String.valueOf(ctx.getPackageManager().getApplicationLabel(ai));
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    /** The setup in progress (one at a time): the endpoint and the test message it waits for. */
    private static volatile String pendingToken;
    private static volatile CompletableFuture<String> pendingEndpoint;
    private static volatile String pendingNonce;
    private static volatile CompletableFuture<Long> pendingMessage;

    /** Result of {@link #setUpUnifiedPush}: null problem = saved. */
    static final class Setup {
        String problem; // no_app, battery, no_endpoint, relay, no_message
        String app;
        long ms;
    }

    /**
     * Registers with the UnifiedPush app, has the relay send a test push to the endpoint, and saves only if
     * the test arrives. Blocking (up to ~35 s); call off the main thread.
     */
    static synchronized Setup setUpUnifiedPush(Context ctx) {
        Setup s = new Setup();
        Log log = Log.get(ctx);
        java.util.List<String> apps = unifiedPushApps(ctx);
        if (apps.isEmpty()) {
            s.problem = "no_app";
            return s;
        }
        if (!backgroundAllowed(ctx)) {
            s.problem = "battery";
            return s;
        }
        String app = apps.contains(prefs(ctx).getString(PREF_UP_APP, "")) ? prefs(ctx).getString(PREF_UP_APP, "") : apps.get(0);
        s.app = appLabel(ctx, app);
        String token = randomToken();
        pendingToken = token;
        pendingEndpoint = new CompletableFuture<>();
        pendingMessage = new CompletableFuture<>();
        pendingNonce = "test-" + randomToken().substring(0, 12);
        try {
            ctx.sendBroadcast(new Intent(UP_REGISTER).setPackage(app)
                    .putExtra("token", token)
                    .putExtra("application", ctx.getPackageName())
                    .putExtra("message", "Eddy")
                    .putExtra("pi", PendingIntent.getBroadcast(ctx, 0, new Intent("app.eddy.UP_AUTH")
                            .setPackage(ctx.getPackageName()), PendingIntent.FLAG_IMMUTABLE)));
            String endpoint;
            try {
                endpoint = pendingEndpoint.get(15, TimeUnit.SECONDS);
            } catch (Exception e) {
                s.problem = "no_endpoint";
                return s;
            }
            // the UnifiedPush app needs a few seconds to subscribe to its new address: until then the server
            // refuses pushes to it (ntfy: 507), so the test is retried for a while
            long t0 = System.currentTimeMillis();
            int code = 0;
            for (long until = t0 + 25_000; System.currentTimeMillis() < until; Thread.sleep(2000)) {
                code = post(ctx, new JSONObject().put("endpoint", endpoint).put("test", pendingNonce));
                if (code == 204 || code == 400) break;
            }
            if (code != 204) {
                log.i("UnifiedPush: the relay could not post to " + endpoint + " (HTTP " + code + ")");
                s.problem = "relay";
                return s;
            }
            try {
                s.ms = pendingMessage.get(15, TimeUnit.SECONDS) - t0;
            } catch (Exception e) {
                s.problem = "no_message";
                return s;
            }
            // works: replace the previous registration, if any, and give the relay the endpoint
            String old = prefs(ctx).getString(PREF_UP_TOKEN, "");
            String oldApp = prefs(ctx).getString(PREF_UP_APP, "");
            if (!old.isEmpty()) ctx.sendBroadcast(new Intent(UP_UNREGISTER).setPackage(oldApp).putExtra("token", old));
            prefs(ctx).edit().putString(PREF_UP_APP, app).putString(PREF_UP_TOKEN, token)
                    .putString(PREF_UP_ENDPOINT, endpoint).apply();
            log.i("UnifiedPush: works through " + s.app + " (" + s.ms + " ms), saved");
            pendingToken = null;
            register(ctx);
            return s;
        } catch (Exception e) {
            log.e("UnifiedPush setup", e);
            s.problem = "relay";
            return s;
        } finally {
            if (s.problem != null && token.equals(pendingToken)) {
                ctx.sendBroadcast(new Intent(UP_UNREGISTER).setPackage(app).putExtra("token", token));
            }
            pendingToken = null;
            pendingNonce = null;
        }
    }

    /** Back to Google: unregisters from the UnifiedPush app and gives the relay the Google token. Blocking. */
    static synchronized void removeUnifiedPush(Context ctx) {
        String token = prefs(ctx).getString(PREF_UP_TOKEN, "");
        String app = prefs(ctx).getString(PREF_UP_APP, "");
        if (!token.isEmpty()) ctx.sendBroadcast(new Intent(UP_UNREGISTER).setPackage(app).putExtra("token", token));
        prefs(ctx).edit().remove(PREF_UP_TOKEN).remove(PREF_UP_ENDPOINT).remove(PREF_UP_APP).remove(PREF_REGISTERED).apply();
        Log.get(ctx).i("UnifiedPush: removed, back to Google");
        if (google(ctx)) register(ctx);
        else unregister(ctx);
    }

    private static String randomToken() {
        byte[] b = new byte[18];
        new SecureRandom().nextBytes(b);
        return Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    /** What the UnifiedPush app sends back: endpoints, messages, unregistration. Checked by our token. */
    public static final class UnifiedPushReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context ctx, Intent i) {
            String token = i.getStringExtra("token");
            if (token == null || i.getAction() == null) return;
            boolean pending = token.equals(pendingToken);
            boolean saved = token.equals(prefs(ctx).getString(PREF_UP_TOKEN, ""));
            if (!pending && !saved) return;
            switch (i.getAction()) {
                case UP_NEW_ENDPOINT: {
                    String endpoint = i.getStringExtra("endpoint");
                    if (endpoint == null) return;
                    if (pending && pendingEndpoint != null) pendingEndpoint.complete(endpoint);
                    else if (saved && !endpoint.equals(prefs(ctx).getString(PREF_UP_ENDPOINT, ""))) {
                        // the app moved us (e.g. its server changed): tell the relay
                        prefs(ctx).edit().putString(PREF_UP_ENDPOINT, endpoint).apply();
                        PendingResult r = goAsync();
                        new Thread(() -> { register(ctx); r.finish(); }, "up-endpoint").start();
                    }
                    break;
                }
                case UP_FAILED:
                    if (pending && pendingEndpoint != null) pendingEndpoint.completeExceptionally(new Exception("refused"));
                    break;
                case UP_UNREGISTERED:
                    if (saved) {
                        PendingResult r = goAsync();
                        new Thread(() -> { removeUnifiedPush(ctx); r.finish(); }, "up-removed").start();
                    }
                    break;
                case UP_MESSAGE: {
                    byte[] bytes = i.getByteArrayExtra("bytesMessage");
                    String text = bytes != null ? new String(bytes, StandardCharsets.UTF_8) : i.getStringExtra("message");
                    String id = i.getStringExtra("id");
                    if (id != null) {
                        String app = pending ? null : prefs(ctx).getString(PREF_UP_APP, null);
                        if (app != null) ctx.sendBroadcast(new Intent(UP_ACK).setPackage(app).putExtra("token", token).putExtra("id", id));
                    }
                    if (pending && text != null && text.equals(pendingNonce) && pendingMessage != null) {
                        pendingMessage.complete(System.currentTimeMillis());
                    } else if (saved) {
                        wake(ctx, "UnifiedPush");
                    }
                    break;
                }
                default:
            }
        }
    }

    // ------------------------------------------------------------------ Google

    /** Receives Google's wake-ups and new tokens. */
    public static final class Service extends FirebaseMessagingService {
        @Override
        public void onMessageReceived(RemoteMessage message) {
            if (!"1".equals(message.getData().get("wake")) || unifiedPush(this)) return;
            wake(this, "Google");
        }

        @Override
        public void onNewToken(String token) {
            prefs(this).edit().putString(PREF_TOKEN, token).apply();
            if (prefs(this).getBoolean(RelayService.PREF_ENABLED, false)) {
                new Thread(() -> register(this), "push-register").start();
            }
        }
    }
}
