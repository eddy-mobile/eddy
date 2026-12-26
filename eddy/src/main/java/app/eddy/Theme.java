package app.eddy;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

/**
 * Eddy's three looks: light (Laguna), dark (Abisso), darker (Vortice).
 * Until the user picks one, Eddy starts from the system setting (light or dark); the choice is remembered.
 */
public final class Theme {
    public enum Mode { LIGHT, DARK, DARKER }

    private static final String PREFS = "ui";
    private static final String KEY_MODE = "theme";

    public final boolean light;
    public final int bg, surface, line, fg, muted, primary, onPrimary, signal, markOuter, markMiddle;

    private Theme(boolean light, int bg, int surface, int line, int fg, int muted, int primary, int onPrimary,
                  int signal, int markOuter, int markMiddle) {
        this.light = light;
        this.bg = bg;
        this.surface = surface;
        this.line = line;
        this.fg = fg;
        this.muted = muted;
        this.primary = primary;
        this.onPrimary = onPrimary;
        this.signal = signal;
        this.markOuter = markOuter;
        this.markMiddle = markMiddle;
    }

    /** Laguna: almost-white with a green tint, near-black ink, deep teal, cyan. */
    static final Theme LIGHT = new Theme(true,
            0xFFF4F8F7, 0xFFFFFFFF, 0xFFD7E3E1, 0xFF0E1A1C, 0xFF5B6E6C,
            0xFF0F766E, 0xFFFFFFFF, 0xFF0F766E, 0xFF0F766E, 0xFF22D3EE);

    /** Abisso: black with a petrol-blue veil, teal, light aquamarine. */
    static final Theme DARK = new Theme(false,
            0xFF0B1416, 0xFF132326, 0xFF1F3438, 0xFFE6F2F1, 0xFF7FA3A0,
            0xFF14B8A6, 0xFF04201D, 0xFF5EEAD4, 0xFF5EEAD4, 0xFF14B8A6);

    /** Vortice: black and greys, a single aquamarine accent. */
    static final Theme DARKER = new Theme(false,
            0xFF0A0A0A, 0xFF141414, 0xFF262626, 0xFFEDEDED, 0xFF8A9A99,
            0xFF2DE1C2, 0xFF03140F, 0xFF2DE1C2, 0xFF2DE1C2, 0xFF8A9A99);

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** The mode in use: the user's choice, or light/dark from the system if none was made yet. */
    public static Mode mode(Context ctx) {
        try {
            String m = prefs(ctx).getString(KEY_MODE, null);
            if (m != null) return Mode.valueOf(m);
        } catch (IllegalArgumentException ignored) {
        }
        int night = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_YES ? Mode.DARK : Mode.LIGHT;
    }

    public static Theme of(Mode m) {
        switch (m) {
            case DARK: return DARK;
            case DARKER: return DARKER;
            default: return LIGHT;
        }
    }

    public static void setMode(Context ctx, Mode m) {
        prefs(ctx).edit().putString(KEY_MODE, m.name()).apply();
    }

    public static Theme resolve(Context ctx) {
        return of(mode(ctx));
    }
}
