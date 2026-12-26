package app.eddy;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/** Logs to logcat (tag "Eddy"), to a private file and to the UI. */
public final class Log {
    public static final String TAG = "Eddy";

    public interface Listener { void onLine(String line); }

    private static Log instance;
    private final File file;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);

    private Log(Context ctx) {
        file = new File(ctx.getFilesDir(), "events.log");
    }

    public static synchronized Log get(Context ctx) {
        if (instance == null) instance = new Log(ctx.getApplicationContext());
        return instance;
    }

    public void addListener(Listener l) { listeners.add(l); }
    public void removeListener(Listener l) { listeners.remove(l); }

    public void i(String msg) {
        android.util.Log.i(TAG, msg);
        emit(msg);
    }

    public void e(String msg, Throwable t) {
        android.util.Log.e(TAG, msg, t);
        emit("ERROR: " + msg + (t != null ? " — " + t : ""));
    }

    /** The end of the log file (for the Dev tools screen). */
    public synchronized String tail(int maxChars) {
        try {
            String s = new String(java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            if (s.length() <= maxChars) return s;
            int cut = s.indexOf('\n', s.length() - maxChars);
            return s.substring(cut < 0 ? s.length() - maxChars : cut + 1);
        } catch (Exception e) {
            return "";
        }
    }

    private synchronized void emit(String msg) {
        String line = fmt.format(new Date()) + "  " + msg;
        try (FileWriter w = new FileWriter(file, true)) {
            w.write(line + "\n");
        } catch (Exception ignored) {
        }
        main.post(() -> {
            for (Listener l : listeners) l.onLine(line);
        });
    }
}
