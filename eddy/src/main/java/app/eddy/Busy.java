package app.eddy;

import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArrayList;

/** What Eddy is doing for the AI assistant right now (writing, packaging, installing), for the UI. */
public final class Busy {
    public interface Listener { void onBusy(String text); } // text == null: idle

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile String current;

    private Busy() {}

    public static void addListener(Listener l) { LISTENERS.add(l); }
    public static void removeListener(Listener l) { LISTENERS.remove(l); }
    public static String current() { return current; }

    public static void set(String text) {
        current = text;
        MAIN.post(() -> { for (Listener l : LISTENERS) l.onBusy(text); });
    }

    public static void clear() { set(null); }
}
