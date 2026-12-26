package app.eddy;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.os.Bundle;

/** Receives PackageInstaller session status updates. */
public class InstallResultReceiver extends BroadcastReceiver {
    static final String EXTRA_T0 = "t0";
    static final String EXTRA_PKG = "pkg";
    static final String EXTRA_VC = "vc";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        Log log = Log.get(ctx);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        String pkg = intent.getStringExtra(EXTRA_PKG);
        long elapsed = System.currentTimeMillis() - intent.getLongExtra(EXTRA_T0, 0);
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            log.i("RESULT " + pkg + ": PENDING_USER_ACTION → showing the system prompt (+"
                    + elapsed + " ms)");
            Intent confirm = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : intent.getParcelableExtra(Intent.EXTRA_INTENT);
            InstallWaiters.note(pkg, "Waiting for the user to confirm on the phone");
            InstallWaiters.prompted(sessionId);
            if (confirm != null) {
                InstallWaiters.pending(pkg, new Intent(confirm), sessionId);
                InstallWaiters.showToUser(ctx, confirm, R.string.notif_confirm_install, sessionId);
            }
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("RESULT ").append(pkg).append(" vc=").append(intent.getLongExtra(EXTRA_VC, -1))
                .append(": ").append(statusName(status))
                .append(" (+").append(elapsed).append(" ms)");
        if (msg != null) sb.append(" msg=\"").append(msg).append('"');
        // Dump every extra: Android 17 adds developer-verification related ones.
        Bundle extras = intent.getExtras();
        if (extras != null) {
            for (String k : extras.keySet()) {
                if (k.equals(EXTRA_T0) || k.equals(EXTRA_PKG) || k.equals(EXTRA_VC)
                        || k.equals(PackageInstaller.EXTRA_STATUS)
                        || k.equals(PackageInstaller.EXTRA_STATUS_MESSAGE)) continue;
                sb.append("\n    extra ").append(k).append('=').append(extras.get(k));
            }
        }
        log.i(sb.toString());
        // Android 17 developer verification: a failed install may carry an intent
        // (action CONFIRM_DEVELOPER_VERIFICATION) that shows the user why it was blocked
        // and, depending on the policy, lets them proceed. Show it like a pending user action.
        if (status != PackageInstaller.STATUS_SUCCESS) {
            Intent followUp = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (followUp != null) {
                log.i("The system provides a user action (" + followUp.getAction() + "): showing it");
                InstallWaiters.showToUser(ctx, followUp, R.string.notif_install_failed, sessionId);
            }
        }
        if (status == PackageInstaller.STATUS_SUCCESS || status == PackageInstaller.STATUS_FAILURE_ABORTED) {
            InstallWaiters.clearNotification(ctx, sessionId);
        }
        InstallWaiters.complete(sessionId, pkg, status == PackageInstaller.STATUS_SUCCESS,
                statusName(status) + (msg != null ? ": " + msg : ""));
        if (status == PackageInstaller.STATUS_SUCCESS && pkg != null) {
            ManagedApps.add(ctx, pkg);
            InstallWaiters.announce(ctx, sessionId, pkg, intent.getLongExtra(EXTRA_VC, -1));
        }
    }

    static String statusName(int s) {
        switch (s) {
            case PackageInstaller.STATUS_SUCCESS: return "SUCCESS";
            case PackageInstaller.STATUS_FAILURE: return "FAILURE";
            case PackageInstaller.STATUS_FAILURE_ABORTED: return "FAILURE_ABORTED";
            case PackageInstaller.STATUS_FAILURE_BLOCKED: return "FAILURE_BLOCKED";
            case PackageInstaller.STATUS_FAILURE_CONFLICT: return "FAILURE_CONFLICT";
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE: return "FAILURE_INCOMPATIBLE";
            case PackageInstaller.STATUS_FAILURE_INVALID: return "FAILURE_INVALID";
            case PackageInstaller.STATUS_FAILURE_STORAGE: return "FAILURE_STORAGE";
            case PackageInstaller.STATUS_FAILURE_TIMEOUT: return "FAILURE_TIMEOUT";
            default: return "STATUS(" + s + ")";
        }
    }
}
