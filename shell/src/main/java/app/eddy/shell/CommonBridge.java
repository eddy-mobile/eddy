package app.eddy.shell;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

/**
 * The part of window.EddyNative that works both in the app and in its background task (no screen there):
 * app info, declared features, notifications, reminders, background schedule, widget.
 * Errors come back as a message string ("" = fine); the window.Eddy wrapper turns them into exceptions.
 */
class CommonBridge {
    final Context ctx;

    CommonBridge(Context ctx) {
        this.ctx = ctx;
    }

    @JavascriptInterface
    public String appInfo() {
        try {
            PackageInfo p = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return new JSONObject().put("package", p.packageName).put("versionCode", p.getLongVersionCode())
                    .put("versionName", p.versionName).toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    /** The features this app declared, as a JSON array (e.g. ["camera","reminders"]). */
    @JavascriptInterface
    public String permissions() {
        return Powers.features(ctx).toString();
    }

    @JavascriptInterface
    public boolean isBackground() {
        return false;
    }

    @JavascriptInterface
    public void done() {
    }

    @JavascriptInterface
    public String launch() {
        return "";
    }

    @JavascriptInterface
    public String remind(String json) {
        try {
            String err = Powers.remind(ctx, new JSONObject(json));
            return err == null ? "" : err;
        } catch (Exception e) {
            return "Invalid reminder: " + e.getMessage();
        }
    }

    @JavascriptInterface
    public void cancelReminder(String id) {
        Powers.cancel(ctx, id);
    }

    @JavascriptInterface
    public String reminders() {
        return Powers.list(ctx).toString();
    }

    @JavascriptInterface
    public String setBackground(int minutes) {
        String err = Powers.setBackground(ctx, minutes);
        return err == null ? "" : err;
    }

    @JavascriptInterface
    public String updateWidget(String json) {
        try {
            String err = Powers.updateWidget(ctx, new JSONObject(json));
            return err == null ? "" : err;
        } catch (Exception e) {
            return "Invalid widget: " + e.getMessage();
        }
    }

    /** A notification now (no permission prompt here: in the app, ShellActivity asks first). */
    @JavascriptInterface
    public boolean notify(String title, String text) {
        if (!Powers.has(ctx, "notifications") && !Powers.has(ctx, "reminders")) return false;
        if (!Powers.canNotify(ctx)) return false;
        Powers.notify(ctx, (int) (System.currentTimeMillis() & 0x7FFFFFFF), title, text, null);
        return true;
    }

    // things that need a screen: harmless no-ops in the background
    @JavascriptInterface
    public void toast(String msg) {
    }

    @JavascriptInterface
    public void vibrate(int ms) {
    }

    @JavascriptInterface
    public void share(String text, String subject) {
    }
}
