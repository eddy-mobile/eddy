package app.eddy.shell;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.os.Build;
import android.util.Log;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.Iterator;

/**
 * The native powers an app can use while it is closed: reminders (exact alarms + notification), a periodic
 * background task (background.html in a hidden WebView), a home screen widget, and the share menu. Each one is a
 * feature the app declares when Eddy builds it (assets/eddy-app.json); undeclared powers do nothing.
 */
final class Powers {
    static final String PREFS = "eddy_powers";
    static final String EXTRA_LAUNCH = "app.eddy.shell.LAUNCH";
    private static final String CHANNEL = "app";
    static final int BACKGROUND_JOB = 1;

    private Powers() {}

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------- declared features

    private static volatile JSONArray features;

    /** The features this app was built with, e.g. ["camera","reminders"] (from assets/eddy-app.json). */
    static JSONArray features(Context ctx) {
        if (features == null) {
            try (InputStream in = ctx.getAssets().open("eddy-app.json")) {
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                for (int r; (r = in.read(buf)) > 0; ) b.write(buf, 0, r);
                features = new JSONObject(b.toString("UTF-8")).optJSONArray("features");
            } catch (Exception e) {
                features = null;
            }
            if (features == null) features = new JSONArray();
        }
        return features;
    }

    static boolean has(Context ctx, String feature) {
        JSONArray f = features(ctx);
        for (int i = 0; i < f.length(); i++) if (feature.equals(f.optString(i))) return true;
        return false;
    }

    // ---------------------------------------------------------------- notifications

    static boolean canNotify(Context ctx) {
        return Build.VERSION.SDK_INT < 33
                || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    /** A notification that opens the app; launch (may be null) is handed to the page as Eddy.launch(). */
    static void notify(Context ctx, int id, String title, String text, JSONObject launch) {
        if (!canNotify(ctx)) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Notifications", NotificationManager.IMPORTANCE_DEFAULT));
        Notification n = new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(ctx.getApplicationInfo().icon)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openApp(ctx, id, launch))
                .setAutoCancel(true)
                .build();
        nm.notify(id, n);
    }

    static PendingIntent openApp(Context ctx, int requestCode, JSONObject launch) {
        Intent open = new Intent(ctx, ShellActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (launch != null) open.putExtra(EXTRA_LAUNCH, launch.toString());
        return PendingIntent.getActivity(ctx, requestCode, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    // ---------------------------------------------------------------- reminders

    private static JSONObject reminders(Context ctx) {
        try {
            return new JSONObject(prefs(ctx).getString("reminders", "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void saveReminders(Context ctx, JSONObject all) {
        prefs(ctx).edit().putString("reminders", all.toString()).apply();
    }

    /**
     * Sets (or replaces) a reminder: {id, at (ms since epoch), title, text, repeat ("daily" | "weekly" | minutes ≥ 15),
     * data}. Returns an error message, or null.
     */
    static synchronized String remind(Context ctx, JSONObject r) {
        if (!has(ctx, "reminders")) return "Declare the 'reminders' permission to use reminders";
        String id = r.optString("id", "");
        long at = r.optLong("at", 0);
        if (id.isEmpty()) return "A reminder needs an id";
        if (at <= 0) return "A reminder needs 'at' (milliseconds since 1970, e.g. date.getTime())";
        Object rep = r.opt("repeat");
        if (rep != null && !"daily".equals(rep) && !"weekly".equals(rep) && !(rep instanceof Number && ((Number) rep).longValue() >= 15)) {
            return "repeat must be 'daily', 'weekly' or a number of minutes (at least 15)";
        }
        JSONObject all = reminders(ctx);
        try {
            JSONObject clean = new JSONObject().put("id", id).put("at", at)
                    .put("title", r.optString("title", "")).put("text", r.optString("text", ""));
            if (rep != null) clean.put("repeat", rep);
            if (r.has("data")) clean.put("data", r.get("data"));
            all.put(id, clean);
            saveReminders(ctx, all);
            schedule(ctx, clean);
        } catch (Exception e) {
            return String.valueOf(e.getMessage());
        }
        return null;
    }

    static synchronized void cancel(Context ctx, String id) {
        JSONObject all = reminders(ctx);
        all.remove(id);
        saveReminders(ctx, all);
        ctx.getSystemService(AlarmManager.class).cancel(alarm(ctx, id));
    }

    static synchronized JSONArray list(Context ctx) {
        JSONArray out = new JSONArray();
        JSONObject all = reminders(ctx);
        for (Iterator<String> it = all.keys(); it.hasNext(); ) out.put(all.optJSONObject(it.next()));
        return out;
    }

    private static PendingIntent alarm(Context ctx, String id) {
        Intent i = new Intent(ctx, ReminderReceiver.class).setAction("app.eddy.shell.REMIND").putExtra("id", id);
        return PendingIntent.getBroadcast(ctx, id.hashCode(), i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static void schedule(Context ctx, JSONObject r) {
        AlarmManager am = ctx.getSystemService(AlarmManager.class);
        long at = Math.max(r.optLong("at"), System.currentTimeMillis() + 1000);
        PendingIntent pi = alarm(ctx, r.optString("id"));
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
    }

    /** The alarm went off: show it, then schedule the next one or forget it. */
    static synchronized void fire(Context ctx, String id) {
        JSONObject all = reminders(ctx);
        JSONObject r = all.optJSONObject(id);
        if (r == null) return;
        try {
            JSONObject launch = new JSONObject().put("type", "reminder").put("id", id).put("data", r.opt("data"));
            notify(ctx, id.hashCode(), r.optString("title"), r.optString("text"), launch);
            long next = next(r);
            if (next > 0) {
                r.put("at", next);
                all.put(id, r);
                schedule(ctx, r);
            } else {
                all.remove(id);
            }
            saveReminders(ctx, all);
        } catch (Exception e) {
            Log.e("EddyApp", "reminder " + id, e);
        }
    }

    /** The next time a repeating reminder is due, after now (0 = does not repeat). */
    private static long next(JSONObject r) {
        Object rep = r.opt("repeat");
        long step = "daily".equals(rep) ? 86_400_000L : "weekly".equals(rep) ? 7 * 86_400_000L
                : rep instanceof Number ? ((Number) rep).longValue() * 60_000L : 0;
        if (step <= 0) return 0;
        long at = r.optLong("at"), now = System.currentTimeMillis();
        if ("daily".equals(rep) || "weekly".equals(rep)) {
            // calendar days, so the time of day survives daylight saving changes
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.setTimeInMillis(at);
            while (c.getTimeInMillis() <= now) c.add(java.util.Calendar.DAY_OF_YEAR, "daily".equals(rep) ? 1 : 7);
            return c.getTimeInMillis();
        }
        while (at <= now) at += step;
        return at;
    }

    /** After a reboot, an update or a clock change: alarms are gone, set them again (overdue ones fire now). */
    static synchronized void rescheduleAll(Context ctx) {
        JSONObject all = reminders(ctx);
        for (Iterator<String> it = all.keys(); it.hasNext(); ) {
            JSONObject r = all.optJSONObject(it.next());
            if (r != null) schedule(ctx, r);
        }
    }

    // ---------------------------------------------------------------- background task

    /** Runs background.html every `minutes` (at least 15; 0 stops). Returns an error message, or null. */
    static String setBackground(Context ctx, int minutes) {
        if (!has(ctx, "background")) return "Declare the 'background' permission to run in the background";
        JobScheduler js = ctx.getSystemService(JobScheduler.class);
        if (minutes <= 0) {
            js.cancel(BACKGROUND_JOB);
            return null;
        }
        try {
            ctx.getAssets().open("www/background.html").close();
        } catch (Exception e) {
            return "Add a background.html file: it is what runs in the background";
        }
        JobInfo job = new JobInfo.Builder(BACKGROUND_JOB, new ComponentName(ctx, BackgroundJob.class))
                .setPeriodic(Math.max(15, minutes) * 60_000L)
                .setPersisted(true)
                .build();
        try {
            return js.schedule(job) == JobScheduler.RESULT_SUCCESS ? null : "Android refused the background task";
        } catch (RuntimeException e) {
            return "Android refused the background task: " + e.getMessage();
        }
    }

    // ---------------------------------------------------------------- widget

    /** Updates the home screen widget: {title, value, text, color ("#RRGGBB"), data}. */
    static String updateWidget(Context ctx, JSONObject w) {
        if (!has(ctx, "widget")) return "Declare the 'widget' permission to have a home screen widget";
        prefs(ctx).edit().putString("widget", w.toString()).apply();
        AppWidgetManager m = AppWidgetManager.getInstance(ctx);
        int[] ids = m.getAppWidgetIds(new ComponentName(ctx, WidgetProvider.class));
        for (int id : ids) m.updateAppWidget(id, widgetViews(ctx));
        return null;
    }

    static RemoteViews widgetViews(Context ctx) {
        JSONObject w;
        try {
            w = new JSONObject(prefs(ctx).getString("widget", "{}"));
        } catch (Exception e) {
            w = new JSONObject();
        }
        String label = String.valueOf(ctx.getPackageManager().getApplicationLabel(ctx.getApplicationInfo()));
        RemoteViews v = new RemoteViews(ctx.getPackageName(), R.layout.widget);
        v.setTextViewText(R.id.widget_title, w.optString("title", label));
        String value = w.optString("value", "");
        v.setTextViewText(R.id.widget_value, value);
        v.setViewVisibility(R.id.widget_value, value.isEmpty() ? View.GONE : View.VISIBLE);
        String text = w.optString("text", w.has("title") ? "" : "Open the app");
        v.setTextViewText(R.id.widget_text, text);
        v.setViewVisibility(R.id.widget_text, text.isEmpty() ? View.GONE : View.VISIBLE);
        String color = w.optString("color", "");
        if (!color.isEmpty() && Build.VERSION.SDK_INT >= 31) {
            try {
                v.setColorStateList(R.id.widget_root, "setBackgroundTintList", ColorStateList.valueOf(android.graphics.Color.parseColor(color)));
            } catch (Exception ignored) {
            }
        }
        JSONObject launch = new JSONObject();
        try {
            launch.put("type", "widget").put("data", w.opt("data"));
        } catch (Exception ignored) {
        }
        v.setOnClickPendingIntent(R.id.widget_root, openApp(ctx, 0x5EED, launch));
        return v;
    }
}
