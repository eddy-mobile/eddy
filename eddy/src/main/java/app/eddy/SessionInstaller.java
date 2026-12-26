package app.eddy;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/** Installs a signed APK through the standard PackageInstaller session flow. */
public final class SessionInstaller {

    public static final String PREFS = "settings";
    /** 0 = UNSPECIFIED, 1 = REQUIRED, 2 = NOT_REQUIRED (PackageInstaller.SessionParams.USER_ACTION_*). */
    public static final String KEY_USER_ACTION = "user_action";
    public static final String KEY_UPDATE_OWNERSHIP = "update_ownership";

    private SessionInstaller() {}

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** How long an install waits in the queue behind one that is waiting for the user. */
    static final long QUEUE_WAIT_MS = 45_000;

    public static int install(Context ctx, File apk, ApkSigning.Meta meta, Log log) throws Exception {
        return install(ctx, apk, meta, log, false, false);
    }

    public static int install(Context ctx, File apk, ApkSigning.Meta meta, Log log, boolean askUser,
                              boolean byAssistant) throws Exception {
        replaceOlder(ctx, meta.packageName, log);
        if (!InstallWaiters.enqueue(QUEUE_WAIT_MS)) {
            throw new IllegalStateException("Another install is still waiting for the user's confirmation on the "
                    + "phone. Ask them to finish it (or cancel it), then try again.");
        }
        try {
            return installNow(ctx, apk, meta, log, askUser, byAssistant);
        } catch (Exception e) {
            InstallWaiters.abandon();
            throw e;
        }
    }

    /**
     * The newest build of an app wins: an earlier install of the same app still waiting for the user (a missed
     * prompt, or one left by a previous run of Eddy) is cancelled instead of making this one wait behind it.
     */
    private static void replaceOlder(Context ctx, String pkg, Log log) {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        boolean any = false;
        for (PackageInstaller.SessionInfo info : pi.getMySessions()) {
            if (!pkg.equals(info.getAppPackageName())) continue;
            int id = info.getSessionId();
            try {
                pi.abandonSession(id);
                log.i("Session " + id + " of " + pkg + " replaced by a newer install");
            } catch (RuntimeException e) {
                log.i("Session " + id + " could not be cancelled: " + e.getMessage());
            }
            InstallWaiters.complete(id, pkg, false, "Replaced by a newer install of the same app");
            InstallWaiters.clearNotification(ctx, id);
            any = true;
        }
        // Committing right after an abandon can fail Android's verification of the new session: give it a moment.
        if (any) SystemClock.sleep(2000);
    }

    private static int installNow(Context ctx, File apk, ApkSigning.Meta meta, Log log, boolean askUser,
                                  boolean byAssistant) throws Exception {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(meta.packageName);
        params.setSize(apk.length());
        params.setInstallReason(PackageManager.INSTALL_REASON_USER);

        SharedPreferences p = prefs(ctx);
        int userAction = askUser ? 1 : p.getInt(KEY_USER_ACTION, 2);
        boolean ownership = p.getBoolean(KEY_UPDATE_OWNERSHIP, true);
        StringBuilder opts = new StringBuilder();
        if (Build.VERSION.SDK_INT >= 31) {
            int v;
            switch (userAction) {
                case 1: v = PackageInstaller.SessionParams.USER_ACTION_REQUIRED; break;
                case 2: v = PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED; break;
                default: v = PackageInstaller.SessionParams.USER_ACTION_UNSPECIFIED;
            }
            params.setRequireUserAction(v);
            opts.append("requireUserAction=").append(userActionName(userAction));
        }
        if (Build.VERSION.SDK_INT >= 33) {
            // We behave like a store: the user explicitly chose these apps.
            params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE);
            opts.append(" packageSource=STORE");
        }
        if (Build.VERSION.SDK_INT >= 34 && ownership) {
            // Become "update owner": other sources must ask the user before updating.
            params.setRequestUpdateOwnership(true);
            opts.append(" requestUpdateOwnership=true");
        }

        int sessionId = pi.createSession(params);
        try (PackageInstaller.Session session = pi.openSession(sessionId)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("base.apk", 0, apk.length())) {
                byte[] buf = new byte[256 * 1024];
                int r;
                while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
                session.fsync(out);
            }
            Intent cb = new Intent(ctx, InstallResultReceiver.class)
                    .putExtra(InstallResultReceiver.EXTRA_T0, System.currentTimeMillis())
                    .putExtra(InstallResultReceiver.EXTRA_PKG, meta.packageName)
                    .putExtra(InstallResultReceiver.EXTRA_VC, meta.versionCode);
            PendingIntent pending = PendingIntent.getBroadcast(ctx, sessionId, cb,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            InstallWaiters.register(sessionId);
            log.i("Session " + sessionId + " created (" + opts.toString().trim() + "), commit…");
            InstallWaiters.hold(sessionId); // before commit: the outcome may arrive at once
            if (byAssistant) InstallWaiters.byAssistant(sessionId, meta.label);
            session.commit(pending.getIntentSender());
        }
        return sessionId;
    }

    public static String userActionName(int v) {
        switch (v) {
            case 1: return "REQUIRED";
            case 2: return "NOT_REQUIRED";
            default: return "UNSPECIFIED";
        }
    }
}
