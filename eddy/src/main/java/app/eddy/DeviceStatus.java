package app.eddy;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;

/**
 * What the phone allows right now: shown in Developer Tools and reported to the assistant through the
 * get_device_status tool, so it can guide the user.
 */
final class DeviceStatus {
    private DeviceStatus() {}

    static boolean developerMode(Context ctx) {
        return Settings.Global.getInt(ctx.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0;
    }

    static boolean canInstall(Context ctx) {
        return ctx.getPackageManager().canRequestPackageInstalls();
    }

    static boolean canNotify(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    /** Internal settings that may reflect Play Protect; undocumented, so only logged, never interpreted. */
    static String playProtectProbe(Context ctx) {
        StringBuilder sb = new StringBuilder();
        for (String k : new String[]{"package_verifier_enable", "package_verifier_user_consent", "verifier_verify_adb_installs"}) {
            String v;
            try {
                v = Settings.Global.getString(ctx.getContentResolver(), k);
            } catch (Throwable t) {
                v = t.getClass().getSimpleName();
            }
            if (sb.length() > 0) sb.append(", ");
            sb.append(k).append('=').append(v);
        }
        return sb.toString();
    }

    /** Opens Play Protect's settings (an internal Google Play services screen). False if it isn't there. */
    static boolean openPlayProtect(Context ctx) {
        try {
            ctx.startActivity(new Intent().setClassName("com.google.android.gms",
                    "com.google.android.gms.security.settings.VerifyAppsSettingsActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    /** Plain-text report for the assistant, with what to tell the user when something is missing. */
    static String report(Context ctx) {
        boolean install = canInstall(ctx), notify = canNotify(ctx), dev = developerMode(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append("Eddy ").append(version(ctx)).append(" on ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("- install permission: ").append(install ? "granted" : "MISSING").append('\n');
        sb.append("- notifications: ").append(notify ? "granted" : "MISSING").append('\n');
        sb.append("- developer mode: ").append(dev ? "on" : "off").append('\n');
        sb.append("- Google Play Protect: unknown (Android does not tell apps)\n");
        String custom = SessionInstaller.prefs(ctx).getString(RelayService.PREF_RELAY, "").trim();
        boolean own = custom.isEmpty() || custom.equals(RelayService.DEFAULT_RELAY);
        sb.append("- relay: ").append(RelayService.relayUrl(ctx)).append(own ? " (Eddy's relay)" : " (the user's own relay)")
                .append(", connection ").append(RelayService.status()).append('\n');
        sb.append("- wake-ups: ").append(Push.describe(ctx)).append('\n');
        sb.append("- native builds: ").append(Github.ready(ctx) ? "set up, on GitHub repository " + Github.repo(ctx)
                : "not set up (setup_native_builds)").append('\n');
        String last = SessionInstaller.prefs(ctx).getString(RelayService.PREF_CHECK, null);
        // only a check of the relay in use is meaningful
        if (last != null && last.endsWith(" for " + RelayService.relayUrl(ctx))) sb.append("- last relay check: ").append(last).append('\n');
        if (Build.VERSION.SDK_INT >= 37) {
            String provider;
            try {
                provider = String.valueOf(ctx.getPackageManager().getPackageInstaller().getDeveloperVerificationServiceProvider());
            } catch (Throwable t) {
                provider = "unknown";
            }
            sb.append("- developer verification service: ").append(provider).append('\n');
        }
        sb.append("\nGuidance:\n");
        if (!install || !notify) {
            sb.append("- A permission is missing: Eddy cannot install apps until it is granted. Tell the user to open "
                    + "Eddy, which shows what to allow.\n");
        }
        sb.append("- Play Protect may show 'App scan recommended' on each install, because the user's apps are new "
                + "to Google. Either choice works: 'Scan app' sends the app to Google for a check, 'More details' then "
                + "'Install without scanning' installs right away. The user can read about it in Eddy (Home → Play Protect).\n");
        sb.append("- Developer mode is not needed today. If an install fails because the app is not registered with "
                + "Google (Android developer verification), the user must allow unverified apps once in Developer "
                + "options (it needs developer mode: Settings → About phone → tap Build number 7 times; then a restart and a 24-hour wait).\n");
        return sb.toString();
    }

    private static String version(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }
}
