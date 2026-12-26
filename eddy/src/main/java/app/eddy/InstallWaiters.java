package app.eddy;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Lets the MCP tools wait for the outcome of an install session. */
public final class InstallWaiters {
    public static final class Outcome {
        public final boolean success;
        public final String text;
        Outcome(boolean success, String text) { this.success = success; this.text = text; }
    }

    private static final Map<Integer, CompletableFuture<Outcome>> FUTURES = new ConcurrentHashMap<>();
    private static final Map<String, String> LAST = new ConcurrentHashMap<>();
    static final String CHANNEL = "install";

    private InstallWaiters() {}

    // ---- one install at a time. A second session committed while the first one is still waiting for the
    // user (install prompt, Play Protect) fails, so later installs queue here until the earlier one ends.

    private static final java.util.concurrent.Semaphore GATE = new java.util.concurrent.Semaphore(1, true);
    private static volatile int holder = -1;
    private static final java.util.concurrent.ScheduledExecutorService TIMER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    /** An install the user never answers frees the queue after this long. */
    private static final long HOLD_MAX_MINUTES = 5;

    /** Waits for the previous install to end; false if it is still waiting for the user after timeoutMs. */
    static boolean enqueue(long timeoutMs) throws InterruptedException {
        return GATE.tryAcquire(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** The session now holding the queue (released by its outcome, or after HOLD_MAX_MINUTES). */
    static void hold(int sessionId) {
        holder = sessionId;
        TIMER.schedule(() -> release(sessionId), HOLD_MAX_MINUTES, java.util.concurrent.TimeUnit.MINUTES);
    }

    /** Frees the queue if that session holds it. */
    static synchronized void release(int sessionId) {
        if (holder != sessionId) return;
        holder = -1;
        GATE.release();
    }

    /** Frees the queue taken by enqueue() when the install could not be started. */
    static synchronized void abandon() {
        holder = -1;
        if (GATE.availablePermits() == 0) GATE.release();
    }

    static CompletableFuture<Outcome> register(int sessionId) {
        return FUTURES.computeIfAbsent(sessionId, k -> new CompletableFuture<>());
    }

    static void complete(int sessionId, String pkg, boolean success, String text) {
        if (pkg != null) {
            LAST.put(pkg, text);
            // only this session's prompt: a replaced one may report after its successor started
            PENDING.computeIfPresent(pkg, (k, v) -> v.getIntExtra("eddy_session", -1) == sessionId ? null : v);
        }
        // Kept in the map so a waiter registering late still sees the outcome.
        FUTURES.computeIfAbsent(sessionId, k -> new CompletableFuture<>()).complete(new Outcome(success, text));
        release(sessionId);
    }

    // ---- installs started by an assistant: a silent one (no prompt shown) is announced afterwards

    private static final Map<Integer, String> BY_ASSISTANT = new ConcurrentHashMap<>();
    private static final java.util.Set<Integer> PROMPTED = ConcurrentHashMap.newKeySet();

    static void byAssistant(int sessionId, String label) {
        BY_ASSISTANT.put(sessionId, label == null ? "" : label);
    }

    /** The user saw a prompt for this session, so it was not silent. */
    static void prompted(int sessionId) {
        PROMPTED.add(sessionId);
    }

    /** After a successful install: tells the user when an assistant changed an app without them seeing it. */
    static void announce(Context ctx, int sessionId, String pkg, long versionCode) {
        String label = BY_ASSISTANT.remove(sessionId);
        boolean seen = PROMPTED.remove(sessionId);
        if (label == null || seen || foreground || pkg == null) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, ctx.getString(R.string.channel_install),
                NotificationManager.IMPORTANCE_HIGH));
        Intent open = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
        if (open == null) open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(ctx, pkg.hashCode(), open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_eddy)
                .setContentTitle(ctx.getString(R.string.notif_updated_title, label.isEmpty() ? pkg : label))
                .setContentText(ctx.getString(R.string.notif_updated_text, versionCode))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(pkg.hashCode(), n);
        } catch (SecurityException ignored) {
            // POST_NOTIFICATIONS not granted
        }
    }

    /** Install prompts the user has not answered yet, by package: Eddy shows them again when opened. */
    private static final Map<String, Intent> PENDING = new ConcurrentHashMap<>();
    private static final java.util.Set<Integer> SHOWN_ON_OPEN = ConcurrentHashMap.newKeySet();

    /** Removes the "confirm install" notification of a finished session. */
    static void clearNotification(Context ctx, int sessionId) {
        try {
            ctx.getSystemService(NotificationManager.class).cancel(sessionId);
        } catch (Exception ignored) {
        }
    }

    static void pending(String pkg, Intent confirm, int sessionId) {
        if (pkg == null || confirm == null) return;
        confirm.putExtra("eddy_session", sessionId);
        PENDING.put(pkg, confirm);
    }

    static boolean hasPending(String pkg) {
        return pkg != null && PENDING.containsKey(pkg);
    }

    /** Shows the waiting install prompt for that package again; false if there is none. */
    static boolean reshow(Context ctx, String pkg) {
        Intent i = pkg == null ? null : PENDING.get(pkg);
        if (i == null) return false;
        try {
            ctx.startActivity(new Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Exception e) {
            PENDING.remove(pkg);
            return false;
        }
    }

    /** When Eddy is opened: shows each waiting install prompt once. */
    static void reshowOnOpen(Context ctx) {
        for (Map.Entry<String, Intent> e : PENDING.entrySet()) {
            if (SHOWN_ON_OPEN.add(e.getValue().getIntExtra("eddy_session", -1))) {
                reshow(ctx, e.getKey());
                return;
            }
        }
    }

    static void note(String pkg, String text) {
        if (pkg != null) LAST.put(pkg, text);
    }

    static String last(String pkg) {
        return LAST.get(pkg);
    }

    /**
     * Shows a system confirmation (install prompt, verification dialog). When the installer is
     * in the background Android blocks starting activities, so a notification is posted too:
     * the user taps it to continue.
     */
    /** Eddy's window is in front: prompts show directly, with no notification. */
    static volatile boolean foreground;

    static void showToUser(Context ctx, Intent confirm, int titleRes, int id) {
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        boolean front = foreground;
        try {
            ctx.startActivity(confirm);
        } catch (Exception ignored) {
            front = false;
        }
        if (front) {
            SHOWN_ON_OPEN.add(id); // already in front of the user: not again when Eddy resumes
            return;
        }
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, ctx.getString(R.string.channel_install),
                NotificationManager.IMPORTANCE_HIGH));
        PendingIntent pi = PendingIntent.getActivity(ctx, id, confirm,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_eddy)
                .setContentTitle(ctx.getString(titleRes))
                .setContentText(ctx.getString(R.string.notif_tap))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(id, n);
        } catch (SecurityException ignored) {
            // POST_NOTIFICATIONS not granted
        }
    }
}
