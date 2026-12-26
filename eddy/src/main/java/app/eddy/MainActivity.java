package app.eddy;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Eddy's UI: first-run onboarding, then a Home screen (connection to Claude, the user's apps) and a
 * Dev tools screen (signing key, manual APK install, log), switched from a sidebar that also holds
 * the theme picker. All user-visible text comes from string resources (English by default).
 */
public class MainActivity extends Activity implements Log.Listener, RelayService.StatusListener, Busy.Listener, HeroOrb.Listener {
    public static final String ACTION_INSTALL = "app.eddy.INSTALL";
    private static final int REQ_PICK = 1, REQ_NOTIF = 2, REQ_EXPORT = 3, REQ_DATA_OUT = 4, REQ_DATA_IN = 5, REQ_DATA_RUN = 6;
    private static final String PREF_ONBOARDED = "onboarded";
    private static final String PREF_NOTIF_ASKED = "notif_asked";
    private static final int PAGE_HOME = 0, PAGE_DEV = 1, PAGE_APP = 2;
    /** Onboarding pages: 0–2 illustrated, then the permissions. */
    private static final int OB_LAST = 3;
    /** The Play Protect explanation pops up once, before the first install can happen. */
    private static final String PREF_PP_SHOWN = "play_protect_shown";
    /** A pairing code received before the main screen existed (shown once it does). */
    private String pendingPair;
    /** The app shown on PAGE_APP. */
    private String detailId;

    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private Log log;
    private Theme t;
    private int page = PAGE_HOME;
    private int obPage = 0;
    private int obDirection = 0; // -1 back, +1 forward: drives the page slide-in

    private FrameLayout root;
    private LinearLayout content;
    private View scrim;
    private LinearLayout drawer;
    private TextView statusText, pageTitle;
    private View statusDot, statusPill;
    private EditText relayEdit, urlEdit;
    private LinearLayout keyView;
    private String keyText = "";
    private LinearLayout logList;
    private LinearLayout appsList;
    private ScrollView scrollView;
    private View hero, heroButton;
    private HeroOrb heroOrb;
    private int lastVisual = -1;
    private TextView heroLabel;
    private View topBarView;
    /** Height of the visible scroll area, and the gap between the title bar and it (a sixth of the screen). */
    private int viewportH = -1;
    /** The connect bottom sheet: a layer on the window's decor view, so it reaches under the navigation bar. */
    private FrameLayout sheetLayer;
    private FrameLayout sheetHost;
    private OnBackInvokedCallback backCallback;

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        t = Theme.resolve(this);
        setTheme(t.light ? android.R.style.Theme_Material_Light_NoActionBar
                : android.R.style.Theme_Material_NoActionBar);
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            page = savedInstanceState.getInt("page", PAGE_HOME);
            detailId = savedInstanceState.getString("app");
            if (page == PAGE_APP && detailId == null) page = PAGE_HOME;
        }
        log = Log.get(this);
        styleWindow();
        if (prefs().getBoolean(PREF_ONBOARDED, false)) showMain();
        else showOnboarding();
        log.addListener(this);
        RelayService.addListener(this);
        Busy.addListener(this);
        // The connection was on but its service is gone (app updated or killed): bring it back.
        if (prefs().getBoolean(RelayService.PREF_ENABLED, false)) {
            if (!ready()) RelayService.stop(this); // connected to the relay, but no assistant signed in
            else if (RelayService.OFFLINE.equals(RelayService.status())) RelayService.start(this);
        }
        logEnvironment();
        handleIntent(getIntent());
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("page", page);
        out.putString("app", detailId);
    }

    @Override
    protected void onDestroy() {
        log.removeListener(this);
        RelayService.removeListener(this);
        Busy.removeListener(this);
        bg.shutdown();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        InstallWaiters.foreground = true;
        InstallWaiters.reshowOnOpen(this);
        // Permissions may have changed in Settings.
        if (content != null) renderPage();
        else if (root != null && obPage == OB_LAST) renderOnboarding();
    }

    @Override
    protected void onPause() {
        super.onPause();
        InstallWaiters.foreground = false;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        onResume();
    }

    @Override
    public void onLine(String line) {
        if (logList != null) logList.addView(logRow(line), 0);
        refreshStatus();
    }

    @Override
    public void onBusy(String text) {
        refreshStatus();
    }

    /** The orb reports what it is showing; label and pill follow it, not the raw connection state. */
    @Override
    public void onVisual(int v) {
        lastVisual = v;
        if (heroLabel == null) return;
        String busy = Busy.current();
        String label;
        switch (v) {
            case HeroOrb.V_CONNECTING: label = getString(R.string.ai_connecting); break;
            case HeroOrb.V_CONNECTED: label = getString(R.string.ai_connected); break;
            case HeroOrb.V_WORKING: label = busy != null ? busy : getString(R.string.ai_connected); break;
            case HeroOrb.V_DISCONNECTING: label = getString(R.string.ai_disconnecting); break;
            default: label = getString(R.string.action_connect_ai);
        }
        heroLabel.setText(label);
        heroLabel.setTextColor(v == HeroOrb.V_CONNECTED ? t.signal : t.fg);
        if (page == PAGE_HOME) {
            boolean live = v == HeroOrb.V_CONNECTED || v == HeroOrb.V_WORKING;
            statusText.setText(getString(live ? R.string.status_connected
                    : v == HeroOrb.V_OFF ? R.string.status_offline
                    : v == HeroOrb.V_DISCONNECTING ? R.string.status_disconnecting : R.string.status_reconnecting));
            ((GradientDrawable) statusDot.getBackground()).setColor(live ? t.signal : t.muted);
        }
    }

    @Override
    public void onStatus(String status) {
        refreshStatus();
        if (RelayService.reachable(status) && RelayService.paired(this) && content != null) maybeShowPlayProtect();
        if (sheetHost != null) fillConnectDialog();
    }

    private SharedPreferences prefs() {
        return SessionInstaller.prefs(this);
    }

    // ---------------------------------------------------------------- behaviour

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        // Dev hooks: --es relay_url https://…  --ez relay_connect true
        if (intent.hasExtra("relay_url")) {
            saveRelayUrl(intent.getStringExtra("relay_url"));
            if (relayEdit != null) relayEdit.setText(RelayService.relayUrl(this));
        }
        if (intent.getBooleanExtra("relay_connect", false)) {
            RelayService.stop(this);
            RelayService.start(this);
            log.i("MCP URL: " + RelayService.mcpUrl(this));
        }
        String action = intent.getAction();
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null && "eddy".equals(intent.getData().getScheme())) {
            String code = intent.getData().getQueryParameter("code");
            setIntent(new Intent());
            if (code != null) {
                if (content != null) content.post(() -> showPairing(code));
                else pendingPair = code;
            }
            return;
        }
        Uri data = null;
        if (ACTION_INSTALL.equals(action) || Intent.ACTION_VIEW.equals(action)) {
            data = intent.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            data = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                    : intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        if (data == null) return;
        // Test hooks from Prototype 0: --ei user_action 0|1|2  --ez update_ownership true|false
        SharedPreferences.Editor e = prefs().edit();
        if (intent.hasExtra("user_action")) e.putInt(SessionInstaller.KEY_USER_ACTION, intent.getIntExtra("user_action", 2));
        if (intent.hasExtra("update_ownership")) e.putBoolean(SessionInstaller.KEY_UPDATE_OWNERSHIP, intent.getBooleanExtra("update_ownership", true));
        e.commit();
        log.i("Install request: " + data + " [" + action + "]");
        Pipeline.runAsync(this, data);
        setIntent(new Intent());
    }

    private boolean canInstall() {
        return getPackageManager().canRequestPackageInstalls();
    }

    private boolean canNotify() {
        return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private void grantInstall() {
        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
    }

    private void grantNotifications() {
        boolean askedBefore = prefs().getBoolean(PREF_NOTIF_ASKED, false);
        if (askedBefore && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            // Denied for good: only Settings can turn it on now.
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        } else {
            prefs().edit().putBoolean(PREF_NOTIF_ASKED, true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    private void toggleRelay() {
        boolean on = prefs().getBoolean(RelayService.PREF_ENABLED, false);
        if (on) {
            RelayService.stop(this);
        } else {
            RelayService.start(this);
        }
        // Do not rebuild the page: the vortex must keep its motion and animate to the new state.
        refreshStatus();
        if (sheetHost != null) fillConnectDialog();
        content.postDelayed(this::refreshStatus, 1500);
        content.postDelayed(this::refreshStatus, 4000);
    }

    private void saveRelayUrl(String u) {
        prefs().edit().putString(RelayService.PREF_RELAY, u.trim()).apply();
    }

    private static boolean environmentLogged;

    /** Device and version info, once per process (not on every theme change or reopen). */
    private void logEnvironment() {
        if (environmentLogged) return;
        environmentLogged = true;
        StringBuilder sb = new StringBuilder("Eddy v").append(versionName())
                .append(" on ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(", Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(')');
        if (Build.VERSION.SDK_INT >= 37) {
            try {
                PackageInstaller pi = getPackageManager().getPackageInstaller();
                sb.append("\n    developerVerificationServiceProvider=")
                        .append(pi.getDeveloperVerificationServiceProvider());
            } catch (Throwable th) {
                sb.append("\n    developerVerificationServiceProvider: ").append(th);
            }
        }
        sb.append("\n    developer mode=").append(DeviceStatus.developerMode(this))
                .append("\n    ").append(DeviceStatus.playProtectProbe(this));
        log.i(sb.toString());
    }

    private String versionName() {
        try {
            PackageInfo p = getPackageManager().getPackageInfo(getPackageName(), 0);
            return p.versionName + " (" + p.getLongVersionCode() + ")";
        } catch (Exception e) {
            return "?";
        }
    }

    private long installedVersionCode(String pkg) {
        try {
            return getPackageManager().getPackageInfo(pkg, 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return -1;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            log.i("Install request: " + data.getData());
            Pipeline.runAsync(this, data.getData());
            maybeShowPlayProtect();
        }
        if (requestCode == REQ_EXPORT && resultCode == RESULT_OK && data != null && data.getData() != null && detailId != null) {
            exportSources(detailId, data.getData());
        }
        if ((requestCode == REQ_DATA_OUT || requestCode == REQ_DATA_IN) && resultCode == RESULT_OK && data != null
                && data.getData() != null && dataPackage != null) {
            runDataActivity(requestCode == REQ_DATA_OUT, data.getData());
        }
        if (requestCode == REQ_DATA_RUN) dataDone(resultCode, data);
    }

    // ---------------------------------------------------------------- window, back

    private void styleWindow() {
        getWindow().getDecorView().setBackgroundColor(t.bg);
        // Transparent system bars: no grey scrim behind the 3-button navigation.
        if (Build.VERSION.SDK_INT >= 29) {
            getWindow().setNavigationBarContrastEnforced(false);
            getWindow().setStatusBarContrastEnforced(false);
        }
        WindowInsetsController wic = getWindow().getInsetsController();
        if (wic != null) {
            int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            wic.setSystemBarsAppearance(t.light ? lightBars : 0, lightBars);
        }
    }

    /** Back closes the sidebar, then returns to Home; otherwise the system handles it. */
    private void updateBack() {
        if (Build.VERSION.SDK_INT < 33) return;
        boolean handle = sheetLayer != null || (drawer != null && drawer.getVisibility() == View.VISIBLE) || page != PAGE_HOME;
        OnBackInvokedDispatcher d = getOnBackInvokedDispatcher();
        if (handle && backCallback == null) {
            backCallback = this::onBack;
            d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        } else if (!handle && backCallback != null) {
            d.unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
    }

    private void onBack() {
        if (sheetLayer != null) hideConnectDialog();
        else if (drawer.getVisibility() == View.VISIBLE) setDrawer(false);
        else if (page != PAGE_HOME) go(PAGE_HOME);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() { // API < 33
        if (sheetLayer != null || (drawer != null && drawer.getVisibility() == View.VISIBLE) || page != PAGE_HOME) onBack();
        else super.onBackPressed();
    }

    private FrameLayout insetRoot() {
        FrameLayout f = new FrameLayout(this);
        f.setBackgroundColor(t.bg);
        f.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(b.left, b.top, b.right, b.bottom);
            return WindowInsets.CONSUMED;
        });
        return f;
    }

    // ---------------------------------------------------------------- onboarding

    private void showOnboarding() {
        root = insetRoot();
        GestureDetector swipe = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (a == null) return false;
                float dx = b.getX() - a.getX();
                if (Math.abs(dx) < dp(48) || Math.abs(dx) < Math.abs(b.getY() - a.getY())) return false;
                obGo(dx < 0 ? obPage + 1 : obPage - 1);
                return true;
            }
        });
        root.setOnTouchListener((v, e) -> swipe.onTouchEvent(e));
        setContentView(root);
        renderOnboarding();
    }

    private void obGo(int target) {
        if (target < 0 || target > OB_LAST || target == obPage) return;
        obDirection = target > obPage ? 1 : -1;
        obPage = target;
        renderOnboarding();
    }

    private void renderOnboarding() {
        root.removeAllViews();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(24), dp(12), dp(24), dp(20));
        root.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // top row: mark + skip
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView mark = new ImageView(this);
        mark.setImageDrawable(new EddyMark(t.markOuter, t.markMiddle));
        top.addView(mark, new LinearLayout.LayoutParams(dp(26), dp(26)));
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        if (obPage < OB_LAST) {
            TextView skip = text(getString(R.string.action_skip), 14, t.muted);
            skip.setPadding(dp(12), dp(8), dp(4), dp(8));
            skip.setOnClickListener(v -> obGo(OB_LAST));
            top.addView(skip);
        }
        col.addView(top);

        LinearLayout middle = new LinearLayout(this);
        middle.setOrientation(LinearLayout.VERTICAL);
        middle.setGravity(Gravity.CENTER_VERTICAL);
        col.addView(middle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        String[] titles = {getString(R.string.ob1_title), getString(R.string.ob2_title),
                getString(R.string.ob3_title), getString(R.string.ob4_title)};
        String[] bodies = {getString(R.string.ob1_body), getString(R.string.ob2_body),
                getString(R.string.ob3_body), getString(R.string.ob4_body)};

        if (obPage < OB_LAST) {
            middle.addView(new OnboardingArt(this, obPage, t),
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(230)));
        }
        TextView title = text(titles[obPage], 28, t.fg);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(0, dp(28), 0, dp(10));
        middle.addView(title);
        middle.addView(text(bodies[obPage], 16, t.muted));

        if (obPage == OB_LAST) {
            LinearLayout perms = new LinearLayout(this);
            perms.setOrientation(LinearLayout.VERTICAL);
            perms.setPadding(0, dp(24), 0, 0);
            perms.addView(permRow(getString(R.string.setup_notifications), canNotify(), this::grantNotifications));
            perms.addView(permRow(getString(R.string.setup_install), canInstall(), this::grantInstall));
            middle.addView(perms);
        }

        // bottom: dots + button
        LinearLayout bottom = new LinearLayout(this);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i <= OB_LAST; i++) {
            View dot = new View(this);
            dot.setBackground(shape(i == obPage ? t.primary : t.line, 0, 99));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(i == obPage ? 18 : 7), dp(7));
            lp.rightMargin = dp(6);
            bottom.addView(dot, lp);
        }
        bottom.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        TextView next = primaryButton(getString(obPage < OB_LAST ? R.string.action_next : R.string.action_start), v -> {
            if (obPage < OB_LAST) {
                obGo(obPage + 1);
            } else {
                prefs().edit().putBoolean(PREF_ONBOARDED, true).apply();
                showMain();
            }
        });
        next.setPadding(dp(28), dp(12), dp(28), dp(12));
        bottom.addView(next);
        col.addView(bottom);

        if (obDirection != 0) {
            middle.setTranslationX(obDirection * dp(56));
            middle.setAlpha(0f);
            middle.animate().translationX(0).alpha(1f).setDuration(220).start();
            obDirection = 0;
        }
    }

    private void openPlayProtect() {
        if (!DeviceStatus.openPlayProtect(this)) Toast.makeText(this, R.string.pp_manual, Toast.LENGTH_LONG).show();
    }

    /** Shows the Play Protect explanation the first time an install becomes possible. */
    private void maybeShowPlayProtect() {
        if (prefs().getBoolean(PREF_PP_SHOWN, false) || isFinishing()) return;
        prefs().edit().putBoolean(PREF_PP_SHOWN, true).apply();
        showPlayProtect();
    }

    /** What the Play Protect dialog is and the two ways to live with it. */
    private void showPlayProtect() {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(22), dp(22), dp(22), dp(14));
        c.setBackground(shape(t.bg, t.line, 18));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, dp(10));
        ImageView ic = new ImageView(this);
        ic.setImageDrawable(new ShieldIcon(t.primary));
        head.addView(ic, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView tt = text(getString(R.string.label_play_protect), 19, t.fg);
        tt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tt.setPadding(dp(10), 0, 0, 0);
        head.addView(tt);
        c.addView(head);
        c.addView(gap(text(getString(R.string.pp_body), 15, t.muted), 0, 16));
        c.addView(ppOption(R.string.pp_keep_title, getString(R.string.pp_keep_body), false));
        // "Open Play Protect" is a link inside the sentence.
        String link = getString(R.string.action_open_play_protect);
        String gearMark = "\u2699";
        String off = getString(R.string.pp_off_body, link, gearMark);
        android.text.SpannableString sp = new android.text.SpannableString(off);
        // the gear is drawn as the same icon Play Protect shows, in line with the text
        int g = off.indexOf(gearMark);
        Drawable gear = new GearIcon(t.fg);
        int gs = Math.round(dp(14) * 1.25f);
        gear.setBounds(0, 0, gs, gs);
        sp.setSpan(new android.text.style.ImageSpan(gear, Build.VERSION.SDK_INT >= 29
                ? android.text.style.DynamicDrawableSpan.ALIGN_CENTER : android.text.style.DynamicDrawableSpan.ALIGN_BASELINE),
                g, g + gearMark.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int at = off.indexOf(link);
        sp.setSpan(new android.text.style.ClickableSpan() {
            @Override public void onClick(View w) { openPlayProtect(); }
            @Override public void updateDrawState(android.text.TextPaint ds) {
                ds.setColor(t.primary);
                ds.setUnderlineText(false);
                ds.setFakeBoldText(true);
            }
        }, at, at + link.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        c.addView(ppOption(R.string.pp_off_title, sp, true));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.END);
        TextView close = text(getString(R.string.action_got_it), 15, t.primary);
        close.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        close.setPadding(dp(14), dp(10), dp(14), dp(10));
        close.setBackground(ripple(0, 0, 8));
        close.setOnClickListener(v -> d.dismiss());
        row.addView(close);
        c.addView(row);
        d.setContentView(c);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new ColorDrawable(0));
            d.getWindow().setLayout(Math.min(getResources().getDisplayMetrics().widthPixels - dp(32), dp(440)),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    private View ppOption(int title, CharSequence body, boolean links) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        box.setBackground(shape(t.surface, t.line, 12));
        TextView h = text(getString(title), 15, t.fg);
        h.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(h);
        TextView b = text("", 14, t.muted);
        b.setText(body);
        if (links) {
            b.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
            b.setHighlightColor(0);
        }
        b.setPadding(0, dp(3), 0, 0);
        box.addView(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        box.setLayoutParams(lp);
        return box;
    }

    private View permRow(String label, boolean granted, Runnable grant) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(10), dp(12));
        row.setBackground(shape(t.surface, t.line, 12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        row.setLayoutParams(lp);
        TextView l = text(label, 15, t.fg);
        row.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (granted) {
            ImageView ok = new ImageView(this);
            ok.setImageDrawable(new Check(t.signal));
            row.addView(ok, new LinearLayout.LayoutParams(dp(22), dp(22)));
        } else {
            TextView b = text(getString(R.string.action_grant), 14, t.onPrimary);
            b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            b.setPadding(dp(14), dp(7), dp(14), dp(7));
            b.setBackground(ripple(t.primary, 0, 8));
            b.setOnClickListener(v -> grant.run());
            row.addView(b);
        }
        return row;
    }

    // ---------------------------------------------------------------- main shell

    private void showMain() {
        root = insetRoot();

        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        topBarView = topBar();
        main.addView(topBarView);
        ScrollView scroll = new ScrollView(this);
        scrollView = scroll;
        scroll.setFillViewport(true);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(28));
        scroll.setOnScrollChangeListener((v, x, y, ox, oy) -> onHomeScroll(y));
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(28));
        content.setFocusableInTouchMode(true);
        content.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        scroll.addView(content);
        main.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(main);

        scrim = new View(this);
        scrim.setBackgroundColor(0x99000000);
        scrim.setVisibility(View.GONE);
        scrim.setOnClickListener(v -> setDrawer(false));
        root.addView(scrim);

        drawer = buildDrawer();
        drawer.setVisibility(View.GONE);
        root.addView(drawer, new FrameLayout.LayoutParams(dp(220), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));

        setContentView(root);
        // Lay out once, then fix the gap under the title bar (a sixth of the screen) before the first frame,
        // so pages never shift after they appear.
        root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                root.getViewTreeObserver().removeOnPreDrawListener(this);
                int[] at = new int[2];
                topBarView.getLocationOnScreen(at);
                int barBottom = at[1] + topBarView.getHeight();
                int gap = Math.max(dp(12), getResources().getDisplayMetrics().heightPixels / 6 - barBottom);
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) scrollView.getLayoutParams();
                lp.topMargin = gap;
                scrollView.setLayoutParams(lp);
                viewportH = scrollView.getHeight() - gap;
                renderPage();
                if (pendingPair != null) { String c = pendingPair; pendingPair = null; showPairing(c); }
                return false;
            }
        });
    }

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(8), dp(16), dp(8));

        ImageView menu = new ImageView(this);
        menu.setImageDrawable(new MenuIcon(t.fg));
        menu.setContentDescription(getString(R.string.nav_open));
        menu.setPadding(dp(10), dp(10), dp(10), dp(10));
        menu.setBackground(ripple(0, 0, 99));
        menu.setOnClickListener(v -> setDrawer(true));
        bar.addView(menu, new LinearLayout.LayoutParams(dp(44), dp(44)));

        ImageView mark = new ImageView(this);
        mark.setImageDrawable(new EddyMark(t.markOuter, t.markMiddle));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(dp(24), dp(24));
        mlp.leftMargin = dp(4);
        bar.addView(mark, mlp);
        pageTitle = text("", 22, t.fg);
        pageTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pageTitle.setPadding(dp(8), 0, 0, 0);
        pageTitle.setSingleLine(true);
        pageTitle.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(pageTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout pill = new LinearLayout(this);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(10), dp(5), dp(12), dp(5));
        pill.setBackground(shape(0, t.line, 99));
        statusDot = new View(this);
        statusDot.setBackground(shape(t.muted, 0, 99));
        pill.addView(statusDot, new LinearLayout.LayoutParams(dp(7), dp(7)));
        statusText = mono("", 11, t.fg);
        statusText.setPadding(dp(7), 0, 0, 0);
        statusText.setSingleLine(true);
        pill.addView(statusText);
        statusPill = pill;
        bar.addView(pill);
        return bar;
    }

    private LinearLayout buildDrawer() {
        LinearLayout d = new LinearLayout(this);
        d.setOrientation(LinearLayout.VERTICAL);
        d.setPadding(dp(16), dp(20), dp(16), dp(20));
        d.setBackgroundColor(t.surface);
        d.setClickable(true);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(8), 0, 0, dp(20));
        ImageView mark = new ImageView(this);
        mark.setImageDrawable(new EddyMark(t.markOuter, t.markMiddle));
        head.addView(mark, new LinearLayout.LayoutParams(dp(26), dp(26)));
        TextView name = text(getString(R.string.app_name), 22, t.fg);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        name.setPadding(dp(10), 0, 0, 0);
        head.addView(name);
        d.addView(head);

        d.addView(navItem(getString(R.string.nav_home), PAGE_HOME));
        d.addView(navItem(getString(R.string.nav_dev), PAGE_DEV));

        d.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1));

        LinearLayout pp = new LinearLayout(this);
        pp.setGravity(Gravity.CENTER);
        pp.setPadding(dp(12), dp(9), dp(12), dp(9));
        pp.setBackground(ripple(0, t.line, 99));
        ImageView shield = new ImageView(this);
        shield.setImageDrawable(new ShieldIcon(t.muted));
        pp.addView(shield, new LinearLayout.LayoutParams(dp(18), dp(18)));
        TextView ppl = text(getString(R.string.label_play_protect), 14, t.fg);
        ppl.setPadding(dp(8), 0, 0, 0);
        pp.addView(ppl);
        pp.setOnClickListener(v -> { setDrawer(false); showPlayProtect(); });
        // full width of the sidebar, content centered, like the theme row below
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.bottomMargin = dp(16);
        d.addView(pp, plp);

        // language: the phone's by default, or one chosen here
        LinearLayout lang = new LinearLayout(this);
        lang.setGravity(Gravity.CENTER);
        lang.setPadding(dp(12), dp(9), dp(12), dp(9));
        lang.setBackground(ripple(0, t.line, 99));
        lang.addView(text(languageName(effectiveLanguage()), 14, t.fg));
        lang.setOnClickListener(v -> { setDrawer(false); showLanguages(); });
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.bottomMargin = dp(16);
        d.addView(lang, llp);

        LinearLayout themes = new LinearLayout(this);
        themes.setGravity(Gravity.CENTER_HORIZONTAL);
        Theme.Mode current = Theme.mode(this);
        int[] labels = {R.string.theme_light, R.string.theme_dark, R.string.theme_darker};
        for (Theme.Mode m : Theme.Mode.values()) {
            Theme th = Theme.of(m);
            FrameLayout ring = new FrameLayout(this);
            int pad = dp(4);
            ring.setPadding(pad, pad, pad, pad);
            ring.setBackground(shape(0, m == current ? t.fg : 0, 99));
            ring.setContentDescription(getString(labels[m.ordinal()]));
            View swatch = new View(this);
            GradientDrawable outer = shape(th.bg, th.line, 99);
            GradientDrawable inner = shape(th.primary, 0, 99);
            LayerDrawable ld = new LayerDrawable(new Drawable[]{outer, inner});
            ld.setLayerInset(1, dp(9), dp(9), dp(9), dp(9));
            swatch.setBackground(ld);
            ring.addView(swatch, new FrameLayout.LayoutParams(dp(34), dp(34)));
            ring.setOnClickListener(v -> {
                if (m == Theme.mode(this)) return;
                Theme.setMode(this, m);
                recreate();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(5);
            lp.rightMargin = dp(5);
            themes.addView(ring, lp);
        }
        d.addView(themes, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return d;
    }

    // ---------------------------------------------------------------- language

    /** The languages Eddy is translated into, each named in itself: western first, then the others. */
    private static final String[][] LANGUAGES = {{"en", "English"}, {"es", "Español"}, {"fr", "Français"}, {"pt", "Português"}, {"de", "Deutsch"}, {"it", "Italiano"}, {"ru", "Русский"}, {"tr", "Türkçe"}, {"ar", "العربية"}, {"fa", "فارسی"}, {"zh", "中文"}, {"ja", "日本語"}, {"ko", "한국어"}, {"hi", "हिन्दी"}, {"ur", "اردو"}};
    private static final String PREF_LANG = "app_language";

    /** The language chosen in Eddy, "" when it follows the phone. */
    private String appLanguage() {
        if (Build.VERSION.SDK_INT >= 33) {
            android.os.LocaleList l = getSystemService(android.app.LocaleManager.class).getApplicationLocales();
            return l.isEmpty() ? "" : l.get(0).getLanguage();
        }
        return prefs().getString(PREF_LANG, "");
    }

    /** The phone's language, if Eddy has it, otherwise English (what Android then shows). */
    private static String systemLanguage() {
        String sys = android.content.res.Resources.getSystem().getConfiguration().getLocales().get(0).getLanguage();
        for (String[] l : LANGUAGES) if (l[0].equals(sys)) return sys;
        return "en";
    }

    /** The language Eddy is shown in right now. */
    private String effectiveLanguage() {
        String chosen = appLanguage();
        return chosen.isEmpty() ? systemLanguage() : chosen;
    }

    private static String languageName(String tag) {
        for (String[] l : LANGUAGES) if (l[0].equals(tag)) return l[1];
        return tag;
    }

    /** The list of languages, the current one selected and centered; the phone's one says so on its right. */
    private void showLanguages() {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        String cur = effectiveLanguage(), sys = systemLanguage();
        Dialog[] holder = new Dialog[1];
        View[] selected = new View[1];
        for (String[] l : LANGUAGES) {
            boolean on = l[0].equals(cur);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            row.setBackground(on ? shape(t.line, 0, 10) : ripple(0, 0, 10));
            TextView name = text(l[1], 16, on ? t.fg : t.muted);
            if (on) name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (l[0].equals(sys)) row.addView(text(getString(R.string.lang_system), 12, t.muted));
            // the phone's language means "follow the phone", so it keeps following it if the phone changes
            String tag = l[0].equals(sys) ? "" : l[0];
            row.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                setLanguage(tag);
            });
            if (on) selected[0] = row;
            list.addView(row);
        }
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(list);
        LinearLayout box = new LinearLayout(this);
        box.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(5 * 48 + 24)));
        sv.post(() -> {
            if (selected[0] != null) sv.scrollTo(0, selected[0].getTop() + selected[0].getHeight() / 2 - sv.getHeight() / 2);
        });
        holder[0] = infoDialogReturning(null, getString(R.string.label_language), box, getString(R.string.action_cancel));
    }

    private void setLanguage(String tag) {
        if (tag.equals(appLanguage())) return;
        if (Build.VERSION.SDK_INT >= 33) {
            // Android stores it per app and restarts the activity in that language
            getSystemService(android.app.LocaleManager.class).setApplicationLocales(
                    tag.isEmpty() ? android.os.LocaleList.getEmptyLocaleList() : android.os.LocaleList.forLanguageTags(tag));
        } else {
            prefs().edit().putString(PREF_LANG, tag).apply();
            recreate();
        }
    }

    @Override
    protected void attachBaseContext(Context base) {
        // before Android 13 there is no per-app language: apply the chosen one here
        if (Build.VERSION.SDK_INT < 33) {
            String tag = SessionInstaller.prefs(base).getString(PREF_LANG, "");
            if (!tag.isEmpty()) {
                android.content.res.Configuration c = new android.content.res.Configuration(base.getResources().getConfiguration());
                c.setLocale(Locale.forLanguageTag(tag));
                base = base.createConfigurationContext(c);
            }
        }
        super.attachBaseContext(base);
    }

    private View navItem(String label, int target) {
        boolean sel = page == target;
        TextView v = text(label, 16, sel ? t.fg : t.muted);
        if (sel) v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        v.setPadding(dp(12), dp(12), dp(12), dp(12));
        v.setBackground(sel ? shape(t.bg, 0, 10) : ripple(0, 0, 10));
        v.setOnClickListener(x -> { go(target); setDrawer(false); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(4);
        v.setLayoutParams(lp);
        return v;
    }

    private void setDrawer(boolean open) {
        scrim.setVisibility(open ? View.VISIBLE : View.GONE);
        drawer.setVisibility(open ? View.VISIBLE : View.GONE);
        updateBack();
    }

    private void go(int target) {
        page = target;
        // rebuild the drawer so the selected item follows the page
        int idx = root.indexOfChild(drawer);
        root.removeView(drawer);
        drawer = buildDrawer();
        drawer.setVisibility(View.GONE);
        root.addView(drawer, idx, new FrameLayout.LayoutParams(dp(220), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));
        renderPage();
    }

    private void renderPage() {
        content.removeAllViews();
        content.setGravity(Gravity.TOP);
        relayEdit = null;
        urlEdit = null;
        logList = null;
        keyView = null;
        appsList = null;
        hero = null;
        heroButton = null;
        heroOrb = null;
        heroLabel = null;
        lastVisual = -1;
        if (scrollView != null) scrollView.scrollTo(0, 0);
        if (page == PAGE_APP) {
            renderApp();
        } else {
            pageTitle.setText(getString(page == PAGE_HOME ? R.string.nav_home : R.string.nav_dev));
            if (page == PAGE_HOME) renderHome();
            else renderDev();
        }
        refreshStatus();
        updateBack();
    }

    /** With Eddy's relay the connection only counts once an assistant has signed in; a custom relay has no sign-in. */
    private boolean ready() {
        return !RelayService.signIn(this) || RelayService.paired(this);
    }

    private void refreshStatus() {
        if (statusText == null) return;
        boolean on = prefs().getBoolean(RelayService.PREF_ENABLED, false) && ready();
        String s = on ? RelayService.status() : RelayService.OFFLINE;
        int label = RelayService.reachable(s) ? R.string.status_connected
                : RelayService.RECONNECTING.equals(s) ? R.string.status_reconnecting : R.string.status_offline;
        statusText.setText(getString(label));
        ((GradientDrawable) statusDot.getBackground()).setColor(RelayService.reachable(s) ? t.signal : t.muted);
        statusPill.setVisibility(page == PAGE_HOME && canInstall() && canNotify() ? View.VISIBLE : View.INVISIBLE);
        if (heroOrb != null) {
            boolean connected = on && RelayService.reachable(s);
            int target = !on ? HeroOrb.OFF : !connected ? HeroOrb.CONNECTING
                    : Busy.current() != null ? HeroOrb.WORKING : HeroOrb.CONNECTED;
            if (lastVisual < 0) heroOrb.snapTo(target); // new screen: show the state, not a transition
            else heroOrb.setTarget(target);
            if (Busy.current() != null && heroLabel != null && connected) heroLabel.setText(Busy.current());
            if (lastVisual >= 0) onVisual(lastVisual); // label and pill follow the orb, not the raw state
            return;
        }
    }

    // ---------------------------------------------------------------- Home

    private void renderHome() {
        if (!canInstall() || !canNotify()) {
            content.setGravity(Gravity.CENTER_VERTICAL);
            content.addView(setupScreen());
            return;
        }
        // Hero: the main action, centered in the top part; it scrolls away as the list grows.
        FrameLayout h = new FrameLayout(this);
        // The list peeks in at the bottom: the hero takes the rest of the visible area.
        int heroHeight = viewportH > 0 ? Math.max(dp(300), viewportH - dp(126)) : dp(420);
        content.addView(h, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroHeight));
        hero = h;
        h.setClipChildren(false);
        LinearLayout hb = new LinearLayout(this);
        hb.setOrientation(LinearLayout.VERTICAL);
        hb.setGravity(Gravity.CENTER_HORIZONTAL);
        hb.setClipChildren(false);
        heroOrb = new HeroOrb(this, t);
        heroOrb.setListener(this);
        heroOrb.setContentDescription(getString(R.string.action_connect_ai));
        // a little taller than the logo; the echoes may spread beyond it (parents do not clip)
        hb.addView(heroOrb, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(252)));
        heroLabel = text(getString(R.string.action_connect_ai), 18, t.fg);
        heroLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heroLabel.setGravity(Gravity.CENTER);
        heroLabel.setPadding(0, dp(4), 0, 0);
        hb.addView(heroLabel);
        hb.setOnClickListener(v -> showConnectDialog());
        heroOrb.setOnClickListener(v -> showConnectDialog());
        View.OnTouchListener press = (v, e) -> {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                heroOrb.kick();
                heroOrb.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).start();
            } else if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                heroOrb.animate().scaleX(1f).scaleY(1f).setDuration(320)
                        .setInterpolator(new android.view.animation.OvershootInterpolator(3f)).start();
            }
            return false;
        };
        heroOrb.setOnTouchListener(press);
        h.addView(hb, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        heroButton = hb;
        LinearLayout apps = card();
        apps.addView(label(getString(R.string.label_apps)));
        appsList = new LinearLayout(this);
        appsList.setOrientation(LinearLayout.VERTICAL);
        apps.addView(appsList);
        content.addView(apps);
        loadApps();
        if (prefs().getBoolean(RelayService.PREF_ENABLED, false) && RelayService.reachable(RelayService.status())
                && RelayService.paired(this)) {
            content.post(this::maybeShowPlayProtect);
        }
    }

    /** Shown instead of everything else until Eddy has the permissions it cannot work without. */
    private View setupScreen() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(8), 0, dp(8), dp(40));

        TextView title = text(getString(R.string.setup_title), 28, t.fg);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(0, 0, 0, dp(8));
        c.addView(title);
        TextView body = text(getString(R.string.setup_body), 16, t.muted);
        body.setPadding(0, 0, 0, dp(24));
        c.addView(body);

        c.addView(permRow(getString(R.string.setup_notifications), canNotify(),
                () -> explain(R.string.setup_notifications, R.string.setup_notifications_why, this::grantNotifications)));
        c.addView(permRow(getString(R.string.setup_install), canInstall(),
                () -> explain(R.string.setup_install, R.string.setup_install_why, this::grantInstall)));
        return c;
    }

    private void explain(int title, int body, Runnable grant) {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(22), dp(22), dp(22), dp(18));
        c.setBackground(shape(t.surface, t.line, 18));
        TextView tt = text(getString(title), 19, t.fg);
        tt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tt.setPadding(0, 0, 0, dp(10));
        c.addView(tt);
        c.addView(gap(text(getString(body), 15, t.muted), 0, 20));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.END);
        TextView later = text(getString(R.string.action_not_now), 14, t.muted);
        later.setPadding(dp(14), dp(10), dp(14), dp(10));
        later.setBackground(ripple(0, 0, 8));
        later.setOnClickListener(v -> d.dismiss());
        row.addView(later);
        TextView ok = primaryButton(getString(R.string.action_grant), v -> { d.dismiss(); grant.run(); });
        ok.setPadding(dp(20), dp(10), dp(20), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        row.addView(ok, lp);
        c.addView(row);
        d.setContentView(c);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new ColorDrawable(0));
            d.getWindow().setLayout(Math.min(getResources().getDisplayMetrics().widthPixels - dp(40), dp(420)),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
    }

    /** Scroll-linked motion: the hero button drifts up slower than the list, shrinks a little and fades. */
    private void onHomeScroll(int y) {
        if (hero == null || heroButton == null) return;
        float range = Math.max(1, hero.getHeight() * 0.7f);
        float p = Math.min(1f, y / range);
        heroButton.setTranslationY(y * 0.35f);
        heroButton.setAlpha(1f - p);
        float sc = 1f - 0.08f * p;
        heroButton.setScaleX(sc);
        heroButton.setScaleY(sc);
    }

    private void showConnectDialog() {
        if (sheetLayer != null) return;
        FrameLayout decor = (FrameLayout) getWindow().getDecorView();
        sheetLayer = new FrameLayout(this);
        View dim = new View(this);
        dim.setBackgroundColor(0x99000000);
        dim.setAlpha(0f);
        dim.setOnClickListener(v -> hideConnectDialog());
        sheetLayer.addView(dim, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        sheetHost = new FrameLayout(this);
        sheetHost.setClickable(true);
        sheetLayer.addView(sheetHost, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        fillConnectDialog();
        decor.addView(sheetLayer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        sheetHost.setTranslationY(getResources().getDisplayMetrics().heightPixels);
        sheetHost.post(() -> {
            sheetHost.setTranslationY(sheetHost.getHeight());
            sheetHost.animate().translationY(0).setDuration(260)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(2f)).start();
            dim.animate().alpha(1f).setDuration(260).start();
        });
        updateBack();
    }

    private void hideConnectDialog() {
        if (sheetLayer == null) return;
        FrameLayout layer = sheetLayer;
        View host = sheetHost;
        sheetLayer = null;
        sheetHost = null;
        android.view.inputmethod.InputMethodManager imm = getSystemService(android.view.inputmethod.InputMethodManager.class);
        imm.hideSoftInputFromWindow(layer.getWindowToken(), 0);
        layer.getChildAt(0).animate().alpha(0f).setDuration(200).start();
        host.animate().translationY(host.getHeight()).setDuration(200)
                .setInterpolator(new android.view.animation.AccelerateInterpolator(2f))
                .withEndAction(() -> ((ViewGroup) layer.getParent()).removeView(layer)).start();
        updateBack();
    }

    private static final String PREF_ASSISTANT = "assistant_choice";

    /** Claude, ChatGPT or Gemini: three pills, the chosen one filled. */
    private View assistantPicker(String who) {
        LinearLayout row = new LinearLayout(this);
        String[] ids = {"claude", "chatgpt", "gemini"};
        int[] names = {R.string.assistant_claude, R.string.assistant_chatgpt, R.string.assistant_gemini};
        for (int i = 0; i < ids.length; i++) {
            boolean on = ids[i].equals(who);
            TextView p = text(getString(names[i]), 14, on ? t.bg : t.fg);
            p.setGravity(Gravity.CENTER);
            p.setPadding(0, dp(9), 0, dp(9));
            p.setBackground(on ? shape(t.fg, 0, 99) : shape(0, t.line, 99));
            String id = ids[i];
            p.setOnClickListener(v -> {
                prefs().edit().putString(PREF_ASSISTANT, id).apply();
                fillConnectDialog();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            if (i > 0) lp.leftMargin = dp(8);
            row.addView(p, lp);
        }
        return row;
    }

    /** How to add Eddy to the chosen assistant: one tap for Claude, two short steps for ChatGPT and Gemini; every button copies the URL first. */
    private void addAssistantAction(LinearLayout c, String who, String u, boolean primary) {
        if ("claude".equals(who)) {
            // one tap to Claude's "Add custom connector" dialog, name and URL already filled in
            View.OnClickListener add = v -> {
                copyToClipboard(getString(R.string.label_connector), u);
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://claude.ai/customize/connectors?modal=add-custom-connector&connectorName="
                                + Uri.encode(getString(R.string.app_name)) + "&connectorUrl=" + Uri.encode(u))));
            };
            c.addView(primary ? primaryButton(getString(R.string.action_add_to_claude), add)
                    : secondaryButton(getString(R.string.action_add_to_claude), add));
            return;
        }
        boolean gpt = "chatgpt".equals(who);
        int[] steps = gpt ? new int[]{R.string.chatgpt_step_1, R.string.chatgpt_step_2}
                : new int[]{R.string.gemini_step_1, R.string.gemini_step_2};
        for (int i = 0; i < steps.length; i++) {
            TextView st = text((i + 1) + "  " + getString(steps[i]), 14, t.fg);
            st.setPadding(0, 0, 0, dp(8));
            c.addView(st);
        }
        if (!gpt) return; // Gemini adds custom apps only from a computer: a button opening it here would mislead
        View.OnClickListener open = v -> {
            copyToClipboard(getString(R.string.label_connector), u);
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/")));
        };
        String label = getString(R.string.action_open_chatgpt);
        c.addView(gap(primary ? primaryButton(label, open) : secondaryButton(label, open), 6, 0));
    }

    private void fillConnectDialog() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(22), dp(10), dp(22), dp(22));
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setColor(t.surface);
        float rr = dp(22);
        sheetBg.setCornerRadii(new float[]{rr, rr, rr, rr, 0, 0, 0, 0});
        c.setBackground(sheetBg);
        c.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets b = insets.getInsets(WindowInsets.Type.navigationBars() | WindowInsets.Type.ime());
            v.setPadding(dp(22), dp(10), dp(22), dp(22) + b.bottom);
            return insets;
        });
        c.setPadding(dp(22), dp(10), dp(22), dp(22) + navInset());
        View grab = new View(this);
        grab.setBackground(shape(t.line, 0, 99));
        LinearLayout.LayoutParams gl = new LinearLayout.LayoutParams(dp(36), dp(4));
        gl.gravity = Gravity.CENTER_HORIZONTAL;
        gl.bottomMargin = dp(18);
        c.addView(grab, gl);
        TextView tt = text(getString(R.string.action_connect_ai), 19, t.fg);
        tt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tt.setPadding(0, 0, 0, dp(18));
        c.addView(tt);

        boolean on = prefs().getBoolean(RelayService.PREF_ENABLED, false);
        boolean ready = ready();
        String u = RelayService.mcpUrl(this);
        if (ready) c.addView(primaryButton(getString(on ? R.string.action_disconnect : R.string.action_connect), v -> toggleRelay()));
        if (RelayService.signIn(this)) {
            // which assistant to add: the only way forward when none is signed in, "add another" otherwise
            if (ready) {
                TextView al = label(getString(R.string.label_add_assistant));
                al.setPadding(0, dp(22), 0, dp(10));
                c.addView(al);
            }
            String who = prefs().getString(PREF_ASSISTANT, "claude");
            c.addView(gap(assistantPicker(who), 0, 14));
            addAssistantAction(c, who, u, !ready);
        } else if (!ready) {
            addAssistantAction(c, "claude", u, true);
        }
        if (!u.isEmpty() && (on || !ready || RelayService.signIn(this))) {
            TextView l = label(getString(R.string.label_connector));
            l.setPadding(0, dp(20), 0, dp(8));
            c.addView(l);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(shape(t.bg, t.line, 8));
            row.setPadding(dp(10), dp(4), dp(4), dp(4));
            TextView url = mono(u, 12, t.fg);
            url.setSingleLine(true);
            url.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            row.addView(url, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(iconButton(new CopyIcon(t.fg), R.string.action_copy, v -> copyToClipboard("Eddy", u)));
            row.addView(iconButton(new ShareIcon(t.fg), R.string.action_share, v -> startActivity(Intent.createChooser(
                    new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, u), null))));
            c.addView(row);
            boolean other = RelayService.signIn(this) && !"claude".equals(prefs().getString(PREF_ASSISTANT, "claude"));
            if (!other) {
                TextView hint = text(getString(RelayService.signIn(this) ? R.string.connector_hint_signin : R.string.connector_hint), 13, t.muted);
                hint.setPadding(0, dp(10), 0, 0);
                c.addView(hint);
            }
            if (RelayService.signIn(this)) {
                LinearLayout links = new LinearLayout(this);
                links.setPadding(0, dp(14), 0, 0);
                TextView enter = text(getString(R.string.action_enter_code), 14, t.primary);
                enter.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                enter.setPadding(0, dp(6), dp(20), dp(6));
                enter.setOnClickListener(v -> askPairingCode());
                links.addView(enter);
                if (RelayService.paired(this)) {
                    TextView revoke = text(getString(R.string.action_revoke), 14, t.muted);
                    revoke.setPadding(0, dp(6), 0, dp(6));
                    revoke.setOnClickListener(v -> confirmRevoke());
                    links.addView(revoke);
                }
                c.addView(links);
            }
        }
        sheetHost.removeAllViews();
        sheetHost.addView(c);
        c.requestApplyInsets();
    }

    /** Pairing: ask the relay who is asking, then let the user allow or deny with the code in view. */
    private void showPairing(String rawCode) {
        String code = rawCode.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
        bg.execute(() -> {
            org.json.JSONObject info;
            try {
                info = RelayService.pairing(this, code);
            } catch (Exception e) {
                info = null;
            }
            org.json.JSONObject i = info;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (i == null || !"pending".equals(i.optString("state"))) {
                    Toast.makeText(this, R.string.pair_invalid, Toast.LENGTH_LONG).show();
                    return;
                }
                String client = i.optString("client", "AI assistant"), host = i.optString("host", "");
                LinearLayout b = new LinearLayout(this);
                b.setOrientation(LinearLayout.VERTICAL);
                b.addView(gap(text(getString(R.string.pair_body, client, host), 15, t.muted), 0, 14));
                TextView shown = mono(code.substring(0, 3) + "-" + code.substring(3), 28, t.fg);
                shown.setGravity(Gravity.CENTER);
                shown.setLetterSpacing(0.12f);
                shown.setPadding(0, dp(14), 0, dp(14));
                shown.setBackground(shape(t.surface, t.line, 12));
                b.addView(gap(shown, 0, 10));
                b.addView(text(getString(R.string.pair_check), 13, t.muted));
                infoDialog(new ShieldIcon(t.primary), getString(R.string.pair_title, client), b,
                        getString(R.string.action_deny), getString(R.string.action_allow), () -> decidePairing(code, true),
                        () -> decidePairing(code, false));
            });
        });
    }

    private void decidePairing(String code, boolean allow) {
        if (allow && !prefs().getBoolean(RelayService.PREF_ENABLED, false)) RelayService.start(this);
        bg.execute(() -> {
            boolean ok;
            try {
                // the assistant calls right after the approval: be online first (up to 10 s)
                for (int i = 0; allow && i < 50 && !RelayService.CONNECTED.equals(RelayService.status()); i++) Thread.sleep(200);
                ok = RelayService.decide(this, code, allow);
            } catch (Exception e) {
                ok = false;
            }
            log.i("Pairing " + code + (allow ? " allowed" : " denied") + (ok ? "" : " (failed)"));
            boolean done = ok;
            runOnUiThread(() -> Toast.makeText(this, !done ? R.string.pair_invalid
                    : allow ? R.string.pair_allowed : R.string.pair_denied, Toast.LENGTH_SHORT).show());
        });
    }

    private void askPairingCode() {
        EditText f = field("ABC-123");
        f.setTextSize(20);
        f.setGravity(Gravity.CENTER);
        f.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.addView(gap(text(getString(R.string.pair_enter_body), 15, t.muted), 0, 14));
        b.addView(f);
        infoDialog(null, getString(R.string.pair_enter_title), b, getString(R.string.action_cancel),
                getString(R.string.action_continue), () -> showPairing(f.getText().toString()), null);
    }

    private void confirmRevoke() {
        infoDialog(null, getString(R.string.action_revoke), gap(text(getString(R.string.revoke_body), 15, t.muted), 0, 4),
                getString(R.string.action_cancel), getString(R.string.action_revoke_short), () -> bg.execute(() -> {
                    boolean ok;
                    try {
                        RelayService.revoke(this);
                        ok = true;
                    } catch (Exception e) {
                        log.e("Revoke", e);
                        ok = false;
                    }
                    log.i(ok ? "Access revoked: new channel" : "Revoke failed");
                    boolean done = ok;
                    runOnUiThread(() -> {
                        Toast.makeText(this, done ? R.string.revoked : R.string.revoke_failed, Toast.LENGTH_SHORT).show();
                        if (done) RelayService.stop(this); // nobody is signed in any more
                        if (sheetHost != null) fillConnectDialog();
                    });
                }), null);
    }

    /** Snapshot of one of the user's apps, read off the UI thread. */
    private static final class AppRow {
        String name, pkg, id;
        long built, installed;
        int color;
        java.io.File icon;
    }

    private void loadApps() {
        bg.execute(() -> {
            List<AppRow> rows = new ArrayList<>();
            try {
                for (Projects.Project p : Projects.all(this)) {
                    AppRow r = new AppRow();
                    r.name = p.name;
                    r.pkg = p.packageName;
                    r.id = p.id;
                    r.built = p.versionCode;
                    r.color = p.color;
                    r.icon = new java.io.File(p.wwwDir(), "icon.png");
                    r.installed = installedVersionCode(p.packageName);
                    rows.add(r);
                }
            } catch (Exception e) {
                log.e("Reading apps", e);
            }
            runOnUiThread(() -> {
                if (appsList != null && !isDestroyed()) renderApps(rows);
            });
        });
    }

    private void renderApps(List<AppRow> rows) {
        appsList.removeAllViews();
        if (rows.isEmpty()) {
            appsList.addView(text(getString(R.string.apps_empty), 14, t.muted));
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            AppRow r = rows.get(i);
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(t.line);
                appsList.addView(sep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(10), 0, dp(10));

            row.addView(appIcon(r.name, r.color, r.icon, 15, 10), new LinearLayout.LayoutParams(dp(36), dp(36)));

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(12), 0, dp(8), 0);
            TextView n = text(r.name, 15, t.fg);
            n.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            col.addView(n);
            col.addView(mono(r.id + " · v" + r.built, 11, t.muted));
            row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

            boolean installed = r.installed >= 0;
            row.addView(mono(getString(installed ? R.string.app_installed : R.string.app_not_installed), 11,
                    installed ? t.signal : t.muted));
            row.setBackground(ripple(0, 0, 8));
            row.setOnClickListener(v -> { detailId = r.id; go(PAGE_APP); });
            appsList.addView(row);
        }
    }

    // ---------------------------------------------------------------- Dev tools

    private void renderDev() {
        LinearLayout apk = card();
        apk.addView(label(getString(R.string.label_install_apk)));
        urlEdit = field(getString(R.string.hint_apk_url));
        apk.addView(gap(urlEdit, 0, 10));
        apk.addView(gap(secondaryButton(getString(R.string.action_install_url), v -> {
            String s = urlEdit.getText().toString().trim();
            if (s.isEmpty()) return;
            log.i("Install request: " + s);
            Pipeline.runAsync(this, Uri.parse(s));
            maybeShowPlayProtect();
        }), 0, 8));
        apk.addView(secondaryButton(getString(R.string.action_pick_apk), v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK);
        }));
        content.addView(apk);

        content.addView(mcpCard());
        content.addView(relayCard());
        content.addView(pushCard());
        content.addView(nativeBuildsCard());

        keyView = new LinearLayout(this);
        keyView.setOrientation(LinearLayout.VERTICAL);
        content.addView(collapsible(getString(R.string.label_key), keyView, () -> keyText));
        bg.execute(() -> {
            java.util.LinkedHashMap<String, Object> d;
            try {
                d = UserKey.loadOrCreate(this, log).details();
            } catch (Exception e) {
                d = new java.util.LinkedHashMap<>();
                d.put("error", String.valueOf(e));
            }
            java.util.LinkedHashMap<String, Object> details = d;
            runOnUiThread(() -> { if (keyView != null) renderKey(details); });
        });

        logList = new LinearLayout(this);
        logList.setOrientation(LinearLayout.VERTICAL);
        List<String> entries = logEntries(log.tail(16000));
        for (int k = entries.size() - 1; k >= 0 && k >= entries.size() - 80; k--) logList.addView(logRow(entries.get(k)));
        content.addView(collapsible(getString(R.string.label_log), logList, () -> log.tail(500000)));
    }

    /** A modal with a title, a body view and up to two buttons (a quiet one and a primary one). */
    private void infoDialog(Drawable icon, String title, View body, String quiet, String primary, Runnable onPrimary) {
        infoDialog(icon, title, body, quiet, primary, onPrimary, null);
    }

    private Dialog infoDialogReturning(Drawable icon, String title, View body, String quiet) {
        return infoDialog(icon, title, body, quiet, null, null, null);
    }

    private Dialog infoDialog(Drawable icon, String title, View body, String quiet, String primary, Runnable onPrimary,
                            Runnable onQuiet) {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(22), dp(22), dp(22), dp(14));
        c.setBackground(shape(t.bg, t.line, 18));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, 0, 0, dp(14));
        if (icon != null) {
            ImageView ic = new ImageView(this);
            ic.setImageDrawable(icon);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(24), dp(24));
            ilp.rightMargin = dp(10);
            head.addView(ic, ilp);
        }
        TextView tt = text(title, 19, t.fg);
        tt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        head.addView(tt);
        c.addView(head);
        c.addView(body);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, 0);
        if (quiet != null) {
            TextView q = text(quiet, 14, t.muted);
            q.setPadding(dp(14), dp(10), dp(14), dp(10));
            q.setBackground(ripple(0, 0, 8));
            q.setOnClickListener(v -> { d.dismiss(); if (onQuiet != null) onQuiet.run(); });
            row.addView(q);
        }
        if (primary != null) {
            TextView ok = primaryButton(primary, v -> { d.dismiss(); if (onPrimary != null) onPrimary.run(); });
            ok.setPadding(dp(18), dp(10), dp(18), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(8);
            row.addView(ok, lp);
        }
        c.addView(row);
        ScrollView sv = new ScrollView(this);
        sv.addView(c);
        d.setContentView(sv);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new ColorDrawable(0));
            d.getWindow().setLayout(Math.min(getResources().getDisplayMetrics().widthPixels - dp(32), dp(460)),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.show();
        return d;
    }

    /** Text with one tappable phrase in the accent color. */
    private CharSequence withLink(String full, String link, Runnable onTap) {
        android.text.SpannableString sp = new android.text.SpannableString(full);
        int at = full.indexOf(link);
        if (at < 0) return full;
        sp.setSpan(new android.text.style.ClickableSpan() {
            @Override public void onClick(View w) { onTap.run(); }
            @Override public void updateDrawState(android.text.TextPaint ds) {
                ds.setColor(t.primary);
                ds.setUnderlineText(false);
                ds.setFakeBoldText(true);
            }
        }, at, at + link.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sp;
    }

    /** d) The relay this phone uses, and how to run your own. */
    private View relayCard() {
        LinearLayout c = card();
        c.addView(label(getString(R.string.label_relay)));
        relayEdit = field(RelayService.DEFAULT_RELAY);
        String saved = prefs().getString(RelayService.PREF_RELAY, "").trim();
        relayEdit.setText(saved.equals(RelayService.DEFAULT_RELAY) ? "" : saved);
        c.addView(gap(relayEdit, 0, 6));
        TextView result = text("", 13, t.muted);
        result.setVisibility(View.GONE);
        c.addView(gap(result, 0, 6));
        TextView help = text("", 14, t.muted);
        help.setText(withLink(getString(R.string.relay_body, getString(R.string.relay_guide_link)),
                getString(R.string.relay_guide_link), this::showRelayGuide));
        help.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        help.setHighlightColor(0);
        c.addView(help);
        TextView save = secondaryButton(getString(R.string.action_save), null);
        save.setOnClickListener(v -> checkAndSaveRelay(relayEdit, result, save));
        boolean custom = !saved.isEmpty() && !saved.equals(RelayService.DEFAULT_RELAY);
        c.addView(gap(custom ? buttonPair(save, secondaryButton(getString(R.string.action_remove), v -> {
            // back to Eddy's relay: no check needed
            saveRelayUrl("");
            log.i("Relay: custom relay removed");
            if (prefs().getBoolean(RelayService.PREF_ENABLED, false)) {
                RelayService.stop(this);
                RelayService.start(this);
            }
            Toast.makeText(this, R.string.relay_removed, Toast.LENGTH_SHORT).show();
            renderPage();
        })) : save, 12, 0));
        return c;
    }

    /** Two buttons side by side, same width. */
    private View buttonPair(View a, View b) {
        LinearLayout row = new LinearLayout(this);
        row.addView(a, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        lp.leftMargin = dp(8);
        row.addView(b, lp);
        return row;
    }

    /** Red reason, reject haptic and a shake on the given view. */
    private void reject(View target, TextView result, String reason) {
        int err = t.light ? 0xFFB42318 : 0xFFF97066;
        result.setVisibility(View.VISIBLE);
        result.setTextColor(err);
        result.setText(reason);
        if (Build.VERSION.SDK_INT >= 30) target.performHapticFeedback(android.view.HapticFeedbackConstants.REJECT);
        else target.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        android.animation.ObjectAnimator.ofFloat(target, "translationX", 0, dp(10), -dp(10), dp(6), -dp(6), dp(2), 0)
                .setDuration(360).start();
    }

    /** How the relay wakes this phone: Google by default, or the user's UnifiedPush app (checked before saving). */
    private View pushCard() {
        LinearLayout c = card();
        c.addView(label(getString(R.string.label_push)));
        if (!RelayService.isDefault(this)) {
            c.addView(gap(text(getString(R.string.push_only_default_relay), 14, t.muted), 0, 2));
            return c;
        }
        boolean up = Push.unifiedPush(this);
        if (up) {
            TextView cur = mono(getString(R.string.push_current, Push.appLabel(this, prefs().getString(Push.PREF_UP_APP, "")))
                    + "\n" + prefs().getString(Push.PREF_UP_ENDPOINT, ""), 12, t.fg);
            cur.setTextIsSelectable(true);
            c.addView(gap(cur, 0, 10));
        }
        TextView result = text("", 13, t.muted);
        result.setVisibility(View.GONE);
        c.addView(gap(result, 0, 6));
        TextView help = text("", 14, t.muted);
        help.setText(withLink(getString(R.string.push_body, getString(R.string.push_guide_link)),
                getString(R.string.push_guide_link), this::showPushGuide));
        help.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        help.setHighlightColor(0);
        c.addView(help);
        TextView use = secondaryButton(getString(R.string.action_use_unifiedpush), null);
        use.setOnClickListener(v -> {
            use.setEnabled(false);
            use.setText(R.string.push_checking);
            result.setVisibility(View.GONE);
            bg.execute(() -> {
                Push.Setup st = Push.setUpUnifiedPush(this);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    use.setEnabled(true);
                    use.setText(R.string.action_use_unifiedpush);
                    if (st.problem == null) {
                        Toast.makeText(this, getString(R.string.push_ok, st.app, st.ms), Toast.LENGTH_LONG).show();
                        if (Build.VERSION.SDK_INT >= 30) use.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
                        renderPage();
                        return;
                    }
                    if ("battery".equals(st.problem)) {
                        // the system dialog: "Let app always run in background?"
                        try {
                            startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Exception e) {
                            startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                        }
                    }
                    reject(use, result, "battery".equals(st.problem) ? getString(R.string.push_err_battery)
                            : "no_app".equals(st.problem) ? getString(R.string.push_err_no_app)
                            : "no_endpoint".equals(st.problem) ? getString(R.string.push_err_no_endpoint, st.app)
                            : "no_message".equals(st.problem) ? getString(R.string.push_err_no_message)
                            : getString(R.string.push_err_relay));
                });
            });
        });
        c.addView(gap(up ? buttonPair(use, secondaryButton(getString(R.string.action_remove), v -> {
            bg.execute(() -> {
                Push.removeUnifiedPush(this);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    Toast.makeText(this, R.string.push_removed, Toast.LENGTH_SHORT).show();
                    renderPage();
                });
            });
        })) : use, 12, 0));
        return c;
    }

    /** Native builds on the user's GitHub: set up by the assistant (setup_native_builds); here the state and Remove. */
    private View nativeBuildsCard() {
        LinearLayout c = card();
        c.addView(label(getString(R.string.label_native)));
        boolean ready = Github.ready(this);
        if (ready) {
            TextView cur = mono(getString(R.string.native_ready, Github.repo(this)), 12, t.fg);
            cur.setTextIsSelectable(true);
            c.addView(gap(cur, 0, 10));
        }
        c.addView(text(getString(ready ? R.string.native_body_ready : R.string.native_body), 14, t.muted));
        if (ready) {
            c.addView(gap(secondaryButton(getString(R.string.action_remove), v -> {
                Github.remove(this);
                Toast.makeText(this, R.string.native_removed, Toast.LENGTH_SHORT).show();
                renderPage();
            }), 12, 0));
        }
        return c;
    }

    private void showPushGuide() {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.addView(gap(text(getString(R.string.push_guide_intro), 14, t.muted), 0, 14));
        int[][] steps = {{R.string.push_step_1, R.string.push_cmd_1}, {R.string.push_step_2, R.string.push_cmd_2},
                {R.string.push_step_3, 0}};
        for (int i = 0; i < steps.length; i++) {
            TextView st = text((i + 1) + "  " + getString(steps[i][0]), 14, t.fg);
            st.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            b.addView(gap(st, 0, 6));
            if (steps[i][1] != 0) b.addView(gap(codeBox(getString(steps[i][1])), 0, 14));
        }
        infoDialog(null, getString(R.string.push_guide_title), b, null, getString(R.string.action_got_it), null);
    }

    /** Saves the relay only if it answers like an Eddy relay; otherwise red field, reason, reject haptic, shake. */
    private void checkAndSaveRelay(EditText field, TextView result, TextView button) {
        String typed = field.getText().toString().trim();
        String url = typed.isEmpty() ? RelayService.DEFAULT_RELAY : typed;
        button.setEnabled(false);
        button.setText(R.string.relay_checking);
        result.setVisibility(View.GONE);
        field.setBackground(shape(t.bg, t.line, 8));
        bg.execute(() -> {
            RelayService.Check check = RelayService.check(url);
            RelayService.rememberCheck(this, url, check);
            if (check.problem == null) RelayService.rememberKind(this, check);
            String problem = check.problem;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                button.setEnabled(true);
                button.setText(R.string.action_save);
                result.setVisibility(View.VISIBLE);
                if (problem == null) {
                    saveRelayUrl(typed);
                    field.setBackground(shape(t.bg, t.signal, 8));
                    result.setTextColor(t.signal);
                    result.setText(getString(typed.isEmpty() ? R.string.relay_ok_default : R.string.relay_ok, check.roundTripMs));
                    if (Build.VERSION.SDK_INT >= 30) field.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
                    // the connection moves to the new relay
                    if (prefs().getBoolean(RelayService.PREF_ENABLED, false)) {
                        RelayService.stop(this);
                        RelayService.start(this);
                    }
                } else {
                    field.setBackground(shape(t.bg, t.light ? 0xFFB42318 : 0xFFF97066, 8));
                    reject(field, result, getString("not_https".equals(problem) ? R.string.relay_err_https
                            : "not_url".equals(problem) ? R.string.relay_err_url
                            : "not_relay".equals(problem) ? R.string.relay_err_not_relay
                            : "protocol".equals(problem) ? R.string.relay_err_protocol
                            : "roundtrip".equals(problem) ? R.string.relay_err_roundtrip : R.string.relay_err_unreachable));
                }
            });
        });
    }

    /** What it takes to host a relay: three steps with the commands, and the endpoints it must serve. */
    private void showRelayGuide() {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.addView(gap(text(getString(R.string.relay_guide_intro), 14, t.muted), 0, 14));
        int[][] steps = {{R.string.relay_step_1, R.string.relay_cmd_1}, {R.string.relay_step_2, R.string.relay_cmd_2},
                {R.string.relay_step_3, 0}};
        for (int i = 0; i < steps.length; i++) {
            TextView st = text((i + 1) + "  " + getString(steps[i][0]), 14, t.fg);
            st.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            b.addView(gap(st, 0, 6));
            if (steps[i][1] != 0) b.addView(gap(codeBox(getString(steps[i][1])), 0, 14));
        }
        TextView el = label(getString(R.string.relay_endpoints));
        el.setPadding(0, dp(6), 0, dp(6));
        b.addView(el);
        b.addView(codeBox(getString(R.string.relay_endpoint_list)));
        infoDialog(null, getString(R.string.relay_guide_title), b, null, getString(R.string.action_got_it), null);
    }

    /** Monospace block that scrolls sideways instead of wrapping. */
    private View codeBox(String code) {
        android.widget.HorizontalScrollView h = new android.widget.HorizontalScrollView(this);
        h.setBackground(shape(t.surface, t.line, 8));
        h.setHorizontalScrollBarEnabled(false);
        TextView v = mono(code, 12, t.fg);
        v.setTextIsSelectable(true);
        v.setPadding(dp(12), dp(10), dp(12), dp(10));
        h.addView(v);
        return h;
    }

    /** What the assistant sees: editable instructions and the tools, each of which can be turned off. */
    private View mcpCard() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(label(getString(R.string.mcp_instructions)));
        EditText ins = field("");
        ins.setSingleLine(false);
        ins.setGravity(Gravity.TOP | Gravity.START);
        ins.setTypeface(Typeface.DEFAULT);
        ins.setTextSize(14);
        ins.setLineSpacing(0, 1.3f);
        ins.setPadding(dp(14), dp(12), dp(14), dp(12));
        ins.setBackground(null);
        ins.setText(McpServer.instructions(this));
        // A scroll box of its own: nested scrolling hands the gesture back to the page at either end,
        // and the scrollbar stays visible so it is clear there is more text.
        ScrollView box = new ScrollView(this) {
            // An EditText asks its parents to show the cursor whenever it lays out (e.g. when the card
            // opens): unless the user is editing, do not let that scroll the page.
            @Override
            public boolean requestChildRectangleOnScreen(View child, Rect r, boolean immediate) {
                return ins.hasFocus() && super.requestChildRectangleOnScreen(child, r, immediate);
            }
        };
        box.setBackground(shape(t.bg, t.line, 8));
        box.setNestedScrollingEnabled(true);
        box.setVerticalScrollBarEnabled(true);
        box.setScrollbarFadingEnabled(false);
        box.setScrollBarStyle(View.SCROLLBARS_INSIDE_INSET);
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable thumb = shape(t.muted, 0, 99);
            thumb.setSize(dp(3), dp(24));
            box.setVerticalScrollbarThumbDrawable(thumb);
            box.setVerticalScrollbarTrackDrawable(new ColorDrawable(0));
        }
        box.addView(ins, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.addView(box, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300)));
        LinearLayout btns = new LinearLayout(this);
        btns.setPadding(0, dp(8), 0, 0);
        TextView reset = secondaryButton(getString(R.string.action_reset), v -> {
            prefs().edit().remove(McpServer.PREF_INSTRUCTIONS).apply();
            ins.setText(McpServer.INSTRUCTIONS);
            Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show();
        });
        btns.addView(reset, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView save = primaryButton(getString(R.string.action_save), v -> {
            String s = ins.getText().toString();
            prefs().edit().putString(McpServer.PREF_INSTRUCTIONS, s.trim().equals(McpServer.INSTRUCTIONS.trim()) ? "" : s).apply();
            Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show();
        });
        save.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        slp.leftMargin = dp(8);
        btns.addView(save, slp);
        body.addView(btns);

        TextView tl = label(getString(R.string.mcp_tools));
        tl.setPadding(0, dp(20), 0, dp(4));
        body.addView(tl);
        java.util.Set<String> off = McpServer.disabledTools(this);
        try {
            org.json.JSONArray tools = McpServer.allTools();
            for (int i = 0; i < tools.length(); i++) {
                String name = tools.getJSONObject(i).getString("name");
                Switch sw = toggle(name, !off.contains(name));
                sw.setTypeface(Typeface.MONOSPACE);
                sw.setTextSize(13);
                sw.setOnCheckedChangeListener((b, ch) -> McpServer.setToolEnabled(this, name, ch));
                body.addView(sw);
            }
        } catch (Exception e) {
            log.e("MCP tools", e);
        }
        TextView hint = text(getString(R.string.mcp_hint), 13, t.muted);
        hint.setPadding(0, dp(8), 0, 0);
        body.addView(hint);
        return collapsible(getString(R.string.label_mcp), body, () -> McpServer.instructions(this));
    }

    private Switch toggle(String label, boolean checked) {
        Switch sw = new Switch(this);
        sw.setText(label);
        sw.setTextColor(t.fg);
        sw.setTextSize(15);
        sw.setChecked(checked);
        sw.setPadding(0, dp(6), 0, dp(6));
        sw.setThumbTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{t.primary, t.muted}));
        sw.setTrackTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{(t.primary & 0x00FFFFFF) | 0x66000000, t.line}));
        return sw;
    }

    // ---------------------------------------------------------------- App details

    private void renderApp() {
        Projects.Project p;
        try {
            p = Projects.get(this, detailId);
        } catch (Exception e) {
            page = PAGE_HOME;
            renderPage();
            return;
        }
        pageTitle.setText(p.name);
        long installed = installedVersionCode(p.packageName);

        LinearLayout head = card();
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(appIcon(p.name, p.color, new java.io.File(p.wwwDir(), "icon.png"), 20, 14),
                new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), 0, 0, 0);
        TextView n = text(p.name, 18, t.fg);
        n.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        col.addView(n);
        col.addView(mono(installed >= 0 ? "v" + installed + " · " + getString(R.string.app_installed)
                : getString(R.string.app_not_installed), 11, installed >= 0 ? t.signal : t.muted));
        top.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        head.addView(top);
        // Main action: install when missing, update when the sources are newer, otherwise open.
        boolean hasIndex = Projects.isNative(p) || new java.io.File(p.wwwDir(), "index.html").exists();
        if (installed < 0 || (hasIndex && hasUpdate(p, installed))) {
            TextView inst = primaryButton(getString(installed < 0 ? R.string.action_install : R.string.action_update), null);
            inst.setOnClickListener(v -> installFromUi(p.id, inst));
            if (!hasIndex) inst.setEnabled(false);
            head.addView(gap(inst, 16, 0));
        } else {
            head.addView(gap(primaryButton(getString(R.string.action_open), v -> {
                Intent launch = getPackageManager().getLaunchIntentForPackage(p.packageName);
                if (launch != null) startActivity(launch);
            }), 16, 0));
        }
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(8), 0, 0);
        row.addView(secondaryButton(getString(R.string.action_export), v -> {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/zip");
            i.putExtra(Intent.EXTRA_TITLE, p.id + "-v" + p.versionCode + ".zip");
            startActivityForResult(i, REQ_EXPORT);
        }), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        ulp.leftMargin = dp(8);
        if (installed >= 0) {
            row.addView(secondaryButton(getString(R.string.action_uninstall), v ->
                    startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + p.packageName)))), ulp);
        } else {
            // not on the phone any more: its sources can go too
            TextView del = secondaryButton(getString(R.string.action_delete), v -> confirmDelete(p));
            del.setTextColor(t.light ? 0xFFB42318 : 0xFFF97066);
            row.addView(del, ulp);
        }
        head.addView(row);
        content.addView(head);

        LinearLayout details = card();
        details.addView(label(getString(R.string.label_details)));
        keyView = details; // addKeyRow writes into keyView
        addKeyRow(getString(R.string.detail_package), p.packageName);
        addKeyRow(getString(R.string.detail_built), "v" + p.versionCode);
        addKeyRow(getString(R.string.detail_installed), installed >= 0 ? "v" + installed : getString(R.string.app_not_installed));
        addKeyRow(getString(R.string.detail_permissions), p.permissions.isEmpty() ? getString(R.string.detail_none)
                : String.join(", ", p.permissions));
        content.addView(details);
        if (installed >= 0) content.addView(dataCard(p));
        if (installed >= 0) {
            LinearLayout signer = details;
            bg.execute(() -> {
                String fp = signerFingerprint(p.packageName);
                String mine;
                try {
                    mine = UserKey.loadOrCreate(this, log).certSha256();
                } catch (Exception e) {
                    mine = "";
                }
                boolean own = fp != null && fp.equalsIgnoreCase(mine);
                String v = (own ? getString(R.string.detail_your_key) : getString(R.string.detail_other_key))
                        + (fp != null ? "\n" + fp.substring(0, Math.min(fp.length(), 23)) + "…" : "");
                runOnUiThread(() -> {
                    if (page != PAGE_APP || keyView != signer) return;
                    addKeyRow(getString(R.string.detail_signed), v);
                });
            });
        }

        LinearLayout files = card();
        files.addView(label(getString(R.string.label_files)));
        files.addView(fileTree(p.wwwDir(), "", 0));
        content.addView(files);
    }

    // ---------------------------------------------------------------- app data (export / import)

    private static final String DATA_ACTIVITY = "app.eddy.shell.DataActivity";
    private String dataPackage;
    private boolean dataExport;

    /** The installed app's own data (storage, files) as a zip: out to a file, or back in from one. */
    private View dataCard(Projects.Project p) {
        LinearLayout c = card();
        c.addView(label(getString(R.string.label_data)));
        boolean supported;
        try {
            getPackageManager().getActivityInfo(new android.content.ComponentName(p.packageName, DATA_ACTIVITY), 0);
            supported = true;
        } catch (PackageManager.NameNotFoundException e) {
            supported = false;
        }
        if (!supported) {
            // built before data export: reinstalling the same sources adds it, and keeps the data
            c.addView(gap(text(getString(R.string.data_old_app), 14, t.muted), 0, 10));
            TextView re = secondaryButton(getString(R.string.action_reinstall), null);
            re.setOnClickListener(v -> installFromUi(p.id, re));
            c.addView(re);
            return c;
        }
        c.addView(gap(text(getString(R.string.data_body), 14, t.muted), 0, 10));
        LinearLayout row = new LinearLayout(this);
        row.addView(secondaryButton(getString(R.string.action_export_data), v -> {
            dataPackage = p.packageName;
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/zip");
            i.putExtra(Intent.EXTRA_TITLE, p.id + "-data-" + new java.text.SimpleDateFormat("yyyyMMdd", Locale.ROOT)
                    .format(new java.util.Date()) + ".zip");
            startActivityForResult(i, REQ_DATA_OUT);
        }), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        lp.leftMargin = dp(8);
        row.addView(secondaryButton(getString(R.string.action_import_data), v ->
                infoDialog(null, getString(R.string.import_title, p.name), gap(text(getString(R.string.import_body), 15, t.muted), 0, 4),
                        getString(R.string.action_cancel), getString(R.string.action_choose_file), () -> {
                            dataPackage = p.packageName;
                            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                            i.addCategory(Intent.CATEGORY_OPENABLE);
                            i.setType("*/*");
                            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"});
                            startActivityForResult(i, REQ_DATA_IN);
                        })), lp);
        c.addView(row);
        return c;
    }

    /** Hands the picked document to the app itself (a one-time URI grant): only the app can read its data. */
    private void runDataActivity(boolean export, Uri doc) {
        dataExport = export;
        Intent i = new Intent(export ? "app.eddy.shell.EXPORT_DATA" : "app.eddy.shell.IMPORT_DATA", doc);
        i.setComponent(new android.content.ComponentName(dataPackage, DATA_ACTIVITY));
        i.addFlags(export ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_DATA_RUN);
        } catch (Exception e) {
            log.e("Data " + (export ? "export" : "import") + " " + dataPackage, e);
            Toast.makeText(this, getString(R.string.data_failed, String.valueOf(e.getMessage())), Toast.LENGTH_LONG).show();
        }
    }

    private void dataDone(int resultCode, Intent data) {
        String what = dataExport ? "export" : "import";
        if (resultCode == RESULT_OK) {
            int n = data != null ? data.getIntExtra("files", 0) : 0;
            log.i("Data " + what + " " + dataPackage + ": " + n + " files");
            Toast.makeText(this, dataExport ? R.string.data_exported : R.string.data_imported, Toast.LENGTH_SHORT).show();
        } else {
            String err = data != null && data.getStringExtra("error") != null ? data.getStringExtra("error") : "cancelled";
            log.i("Data " + what + " " + dataPackage + " failed: " + err);
            Toast.makeText(this, getString(R.string.data_failed, err), Toast.LENGTH_LONG).show();
        }
    }

    private void confirmDelete(Projects.Project p) {
        infoDialog(null, getString(R.string.delete_title, p.name), gap(text(getString(R.string.delete_body), 15, t.muted), 0, 4),
                getString(R.string.action_cancel), getString(R.string.action_delete), () -> {
                    try {
                        Projects.delete(this, p.id);
                        log.i("Deleted the app " + p.id);
                        go(PAGE_HOME);
                    } catch (Exception e) {
                        log.e("Delete " + p.id, e);
                    }
                });
    }

    /** Package, sign and install from Eddy itself (same path as the assistant's build_and_install). */
    private void installFromUi(String id, TextView button) {
        button.setEnabled(false);
        button.setText(R.string.installing);
        maybeShowPlayProtect();
        bg.execute(() -> {
            String result;
            try {
                result = new McpServer(this).buildAndInstallFromUi(id);
            } catch (Exception e) {
                result = String.valueOf(e.getMessage());
                log.e("Install " + id, e);
            }
            log.i("Install from Eddy: " + result);
            String shown = result;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                // Success, a prompt shown again, or one now waiting on screen: nothing to tell.
                if (!shown.contains("Installed '") && !shown.startsWith("Showing") && !shown.contains("waiting for the user")) {
                    android.widget.Toast.makeText(this, shown.length() > 160 ? shown.substring(0, 160) + "…" : shown,
                            android.widget.Toast.LENGTH_LONG).show();
                }
                if (page == PAGE_APP) renderPage();
            });
        });
    }

    /** The app's files as a tree: folders first, collapsible; a file opens in a code viewer. */
    private View fileTree(java.io.File dir, String prefix, int depth) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        java.io.File[] all = dir.listFiles();
        if (all == null) return box;
        java.util.Arrays.sort(all, (a, b) -> a.isDirectory() != b.isDirectory() ? (a.isDirectory() ? -1 : 1)
                : a.getName().compareToIgnoreCase(b.getName()));
        for (java.io.File f : all) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(4 + depth * 16), dp(8), dp(4), dp(8));
            row.setBackground(ripple(0, 0, 6));
            ImageView ic = new ImageView(this);
            row.addView(ic, new LinearLayout.LayoutParams(dp(16), dp(16)));
            TextView name = mono(f.getName(), 13, t.fg);
            name.setPadding(dp(8), 0, 0, 0);
            row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            box.addView(row);
            if (f.isDirectory()) {
                ic.setImageDrawable(new Chevron(t.muted));
                ic.setRotation(-90);
                View children = fileTree(f, prefix + f.getName() + "/", depth + 1);
                children.setVisibility(View.GONE);
                box.addView(children);
                row.setOnClickListener(v -> {
                    boolean open = children.getVisibility() != View.VISIBLE;
                    children.setVisibility(open ? View.VISIBLE : View.GONE);
                    ic.animate().rotation(open ? 0 : -90).setDuration(150).start();
                });
            } else {
                ic.setImageDrawable(new FileIcon(t.muted));
                row.addView(mono(size(f.length()), 11, t.muted));
                String rel = prefix + f.getName();
                row.setOnClickListener(v -> showCode(f, rel));
            }
        }
        return box;
    }

    /** A file in a modal viewer: line numbers, no wrapping, scrolls both ways. */
    private void showCode(java.io.File f, String rel) {
        String src;
        try {
            src = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            if (src.length() > 200000) src = src.substring(0, 200000) + "\n…";
        } catch (Exception e) {
            src = String.valueOf(e);
        }
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(shape(t.bg, t.line, 18));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(18), dp(12), dp(6), dp(8));
        TextView path = mono(rel, 13, t.fg);
        path.setSingleLine(true);
        path.setEllipsize(TextUtils.TruncateAt.START);
        head.addView(path, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        String code = src;
        head.addView(iconButton(new CopyIcon(t.muted), R.string.action_copy, v -> copyToClipboard(rel, code)));
        View close = iconButton(new CloseIcon(t.muted), R.string.action_close_x, v -> d.dismiss());
        head.addView(close);
        c.addView(head);
        View sep = new View(this);
        sep.setBackgroundColor(t.line);
        c.addView(sep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        String[] lines = src.split("\n", -1);
        StringBuilder nums = new StringBuilder();
        for (int i = 1; i <= lines.length; i++) nums.append(i).append(i < lines.length ? "\n" : "");
        LinearLayout codeRow = new LinearLayout(this);
        codeRow.setPadding(dp(10), dp(10), dp(16), dp(14));
        TextView ln = mono(nums.toString(), 12, t.muted);
        ln.setGravity(Gravity.END);
        ln.setPadding(0, 0, dp(12), 0);
        ln.setLineSpacing(0, 1.25f);
        codeRow.addView(ln);
        TextView body = mono(src, 12, t.fg);
        body.setHorizontallyScrolling(true);
        body.setLineSpacing(0, 1.25f);
        body.setTextIsSelectable(true);
        codeRow.addView(body);
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(this);
        hs.addView(codeRow);
        ScrollView vs = new ScrollView(this);
        vs.addView(hs);
        c.addView(vs, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        d.setContentView(c);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new ColorDrawable(0));
            d.getWindow().setLayout(getResources().getDisplayMetrics().widthPixels - dp(24),
                    Math.round(getResources().getDisplayMetrics().heightPixels * 0.8f));
        }
        d.show();
    }

    private static String size(long b) {
        return b < 1024 ? b + " B" : b < 1024 * 1024 ? String.format(Locale.ROOT, "%.1f KB", b / 1024f)
                : String.format(Locale.ROOT, "%.1f MB", b / 1048576f);
    }

    private String signerFingerprint(String pkg) {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
            android.content.pm.Signature[] sigs = pi.signingInfo.getApkContentsSigners();
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(sigs[0].toByteArray());
            StringBuilder sb = new StringBuilder();
            for (byte x : d) {
                if (sb.length() > 0) sb.append(':');
                sb.append(String.format("%02X", x));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Writes the app's sources (meta.json + www/) as a zip to the document the user picked. */
    private void exportSources(String id, Uri dest) {
        bg.execute(() -> {
            try {
                Projects.Project p = Projects.get(this, id);
                try (java.io.OutputStream os = getContentResolver().openOutputStream(dest);
                     java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(os)) {
                    zip.putNextEntry(new java.util.zip.ZipEntry(p.id + "/meta.json"));
                    zip.write(java.nio.file.Files.readAllBytes(new java.io.File(p.dir, "meta.json").toPath()));
                    zip.closeEntry();
                    for (String rel : Projects.listFiles(p.wwwDir())) {
                        zip.putNextEntry(new java.util.zip.ZipEntry(p.id + "/www/" + rel));
                        zip.write(java.nio.file.Files.readAllBytes(new java.io.File(p.wwwDir(), rel).toPath()));
                        zip.closeEntry();
                    }
                }
                log.i("Exported the sources of " + p.id + " to " + dest);
                runOnUiThread(() -> Toast.makeText(this, R.string.exported, Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                log.e("Export " + id, e);
            }
        });
    }

    /** A card whose body stays hidden until its header is tapped (closed every time the screen opens). */
    private View collapsible(String title, View body, java.util.function.Supplier<String> copyText) {
        LinearLayout c = card();
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView l = label(title);
        l.setPadding(0, 0, 0, 0);
        head.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        View copy = iconButton(new CopyIcon(t.muted), R.string.action_copy, v -> copyToClipboard(title, copyText.get()));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(36), dp(36));
        clp.rightMargin = dp(6);
        head.addView(copy, clp);
        ImageView chev = new ImageView(this);
        chev.setImageDrawable(new Chevron(t.muted));
        head.addView(chev, new LinearLayout.LayoutParams(dp(20), dp(20)));
        head.setPadding(0, dp(2), 0, dp(2));
        c.addView(head);
        body.setVisibility(View.GONE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        c.addView(body, lp);
        c.setOnClickListener(v -> {
            boolean open = body.getVisibility() != View.VISIBLE;
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            chev.animate().rotation(open ? 180 : 0).setDuration(150).start();
        });
        c.setBackground(ripple(t.surface, t.line, 14));
        return c;
    }

    /** Key facts as label/value pairs; the fingerprint wraps in groups of 8 bytes. */
    private void renderKey(java.util.LinkedHashMap<String, Object> d) {
        keyView.removeAllViews();
        StringBuilder copy = new StringBuilder();
        for (java.util.Map.Entry<String, Object> e : d.entrySet()) {
            String label, value;
            Object v = e.getValue();
            switch (e.getKey()) {
                case "alias": label = getString(R.string.key_alias); value = String.valueOf(v); break;
                case "algorithm": label = getString(R.string.key_algorithm); value = String.valueOf(v); break;
                case "storage":
                    label = getString(R.string.key_storage);
                    value = "TEE".equals(v) ? getString(R.string.key_storage_tee)
                            : "STRONGBOX".equals(v) ? getString(R.string.key_storage_strongbox)
                            : "SOFTWARE".equals(v) ? getString(R.string.key_storage_software) : String.valueOf(v);
                    break;
                case "exportable": label = getString(R.string.key_exportable); value = getString(Boolean.TRUE.equals(v) ? R.string.yes : R.string.no); break;
                case "subject": label = getString(R.string.key_subject); value = String.valueOf(v); break;
                case "fingerprint": {
                    label = getString(R.string.key_fingerprint);
                    String[] bytes = String.valueOf(v).split(":");
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < bytes.length; i++) {
                        if (i > 0) sb.append(i % 8 == 0 ? "\n" : ":");
                        sb.append(bytes[i]);
                    }
                    value = sb.toString();
                    copy.append(label).append(": ").append(v).append('\n');
                    addKeyRow(label, value);
                    continue;
                }
                case "created":
                    label = getString(R.string.key_created);
                    value = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format((java.util.Date) v);
                    break;
                default: label = e.getKey(); value = String.valueOf(v);
            }
            copy.append(label).append(": ").append(value).append('\n');
            addKeyRow(label, value);
        }
        keyText = copy.toString().trim();
    }

    private void addKeyRow(String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        row.addView(text(label, 12, t.muted));
        TextView v = mono(value, 13, t.fg);
        v.setTextIsSelectable(true);
        v.setPadding(0, dp(2), 0, 0);
        row.addView(v);
        keyView.addView(row);
    }

    /**
     * Something newer than what is installed: a native build not installed yet, or web sources changed after the
     * last install (an install that failed or was cancelled does not count as an update).
     */
    private boolean hasUpdate(Projects.Project p, long installed) {
        if (Projects.isNative(p)) return p.versionCode > installed;
        try {
            long at = getPackageManager().getPackageInfo(p.packageName, 0).lastUpdateTime;
            return newestFile(p.wwwDir()) > at;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static long newestFile(java.io.File f) {
        java.io.File[] kids = f.listFiles();
        if (kids == null) return f.lastModified();
        long max = 0;
        for (java.io.File k : kids) max = Math.max(max, newestFile(k));
        return max;
    }

    /** The app's own icon (www/icon.png) when it has one, otherwise its initial on its color. */
    private View appIcon(String name, int color, java.io.File iconFile, int textSp, int radiusDp) {
        if (iconFile != null && iconFile.isFile()) {
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(iconFile.getPath());
            if (bmp != null) {
                android.widget.ImageView iv = new android.widget.ImageView(this);
                iv.setImageBitmap(bmp);
                iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
                iv.setBackground(shape(color, 0, radiusDp));
                iv.setClipToOutline(true);
                return iv;
            }
        }
        TextView ico = text(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT), textSp, 0xFFFFFFFF);
        ico.setGravity(Gravity.CENTER);
        ico.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        ico.setBackground(shape(color, 0, radiusDp));
        return ico;
    }

    private void copyToClipboard(String label, String text) {
        if (text == null || text.isEmpty()) return;
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(label, text));
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show();
    }

    /** Splits the log into entries: a line starting with a timestamp opens one, indented lines continue it. */
    private static List<String> logEntries(String raw) {
        List<String> out = new ArrayList<>();
        for (String line : raw.split("\n")) {
            if (line.isEmpty()) continue;
            boolean starts = line.length() > 12 && line.charAt(2) == ':' && line.charAt(5) == ':' && line.charAt(8) == '.';
            if (starts || out.isEmpty()) out.add(line);
            else out.set(out.size() - 1, out.get(out.size() - 1) + "\n" + line.trim());
        }
        return out;
    }

    /** One log event: time, a colored dot for its kind, the first line; tap to see the rest. */
    private View logRow(String entry) {
        String time = entry.length() > 12 ? entry.substring(0, 8) : "";
        String msg = entry.length() > 14 ? entry.substring(14) : entry;
        int nl = msg.indexOf('\n');
        String head = nl < 0 ? msg : msg.substring(0, nl);
        int error = t.light ? 0xFFB42318 : 0xFFF97066;
        int kind = msg.startsWith("ERROR") || msg.contains("FAILURE") ? error
                : msg.contains("SUCCESS") ? t.signal
                : msg.startsWith("MCP") ? t.primary : t.line;

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.TOP);
        row.setPadding(0, dp(7), 0, dp(7));
        TextView tm = mono(time, 10.5f, t.muted);
        tm.setPadding(0, dp(1), dp(10), 0);
        row.addView(tm);
        View dot = new View(this);
        dot.setBackground(shape(kind, 0, 99));
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(dp(6), dp(6));
        dl.topMargin = dp(6);
        dl.rightMargin = dp(10);
        row.addView(dot, dl);
        TextView m = text(head, 13, kind == error ? error : t.fg);
        m.setMaxLines(2);
        m.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(m, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        boolean more = nl >= 0 || head.length() > 70;
        if (more) {
            row.setBackground(ripple(0, 0, 6));
            row.setOnClickListener(v -> {
                boolean open = m.getMaxLines() <= 2;
                m.setMaxLines(open ? Integer.MAX_VALUE : 2);
                m.setText(open ? msg : head);
                m.setTypeface(open ? Typeface.MONOSPACE : Typeface.DEFAULT);
                m.setTextSize(open ? 11.5f : 13);
            });
        }
        return row;
    }

    // ---------------------------------------------------------------- building blocks

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(16));
        c.setBackground(shape(t.surface, t.line, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView label(String s) {
        TextView l = mono(s.toUpperCase(Locale.ROOT), 10.5f, t.muted);
        l.setLetterSpacing(0.1f);
        l.setPadding(0, 0, 0, dp(8));
        return l;
    }

    private TextView text(String s, float sp, int color) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(sp);
        v.setTextColor(color);
        v.setLineSpacing(0, 1.15f);
        return v;
    }

    private TextView mono(String s, float sp, int color) {
        TextView v = text(s, sp, color);
        v.setTypeface(Typeface.MONOSPACE);
        return v;
    }

    private EditText field(String hint) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setHint(hint);
        e.setTextSize(13);
        e.setTypeface(Typeface.MONOSPACE);
        e.setTextColor(t.fg);
        e.setHintTextColor(t.muted);
        e.setPadding(dp(10), dp(10), dp(10), dp(10));
        e.setBackground(shape(t.bg, t.line, 8));
        if (Build.VERSION.SDK_INT >= 29) {
            GradientDrawable cur = new GradientDrawable();
            cur.setColor(t.primary);
            cur.setSize(dp(2), 0);
            e.setTextCursorDrawable(cur);
        }
        return e;
    }

    private TextView primaryButton(String s, View.OnClickListener l) {
        TextView b = text(s, 15, t.onPrimary);
        b.setGravity(Gravity.CENTER);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        b.setBackground(ripple(t.primary, 0, 10));
        b.setOnClickListener(l);
        return b;
    }

    private TextView secondaryButton(String s, View.OnClickListener l) {
        TextView b = text(s, 14, t.fg);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setBackground(ripple(0, t.line, 10));
        b.setOnClickListener(l);
        return b;
    }

    private View iconButton(Drawable icon, int description, View.OnClickListener l) {
        ImageView b = new ImageView(this);
        b.setImageDrawable(icon);
        b.setContentDescription(getString(description));
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        b.setBackground(ripple(0, 0, 99));
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        return b;
    }

    private <V extends View> V gap(V v, int top, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(top);
        lp.bottomMargin = dp(bottom);
        v.setLayoutParams(lp);
        return v;
    }

    private GradientDrawable shape(int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1.5f), stroke);
        return g;
    }

    private Drawable ripple(int fill, int stroke, int radiusDp) {
        int rippleColor = t.light ? 0x1F000000 : 0x2EFFFFFF;
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), shape(fill, stroke, radiusDp),
                shape(0xFF000000, 0, radiusDp));
    }

    private int navInset() {
        WindowInsets wi = getWindow().getDecorView().getRootWindowInsets();
        return wi == null ? 0 : wi.getInsets(WindowInsets.Type.navigationBars()).bottom;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ---------------------------------------------------------------- small line icons (24-unit grid)

    private abstract static class LineIcon extends Drawable {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        LineIcon(int color) {
            p.setColor(color);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(2f);
        }

        @Override
        public void draw(Canvas c) {
            Rect b = getBounds();
            float s = Math.min(b.width(), b.height()) / 24f;
            c.save();
            c.translate(b.left + (b.width() - 24 * s) / 2f, b.top + (b.height() - 24 * s) / 2f);
            c.scale(s, s);
            paint(c);
            c.restore();
        }

        abstract void paint(Canvas c);

        @Override public void setAlpha(int a) { p.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter cf) { p.setColorFilter(cf); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static final class MenuIcon extends LineIcon {
        MenuIcon(int c) { super(c); }
        @Override void paint(Canvas c) {
            c.drawLine(4, 7, 20, 7, p);
            c.drawLine(4, 12, 20, 12, p);
            c.drawLine(4, 17, 14, 17, p);
        }
    }

    private static final class CopyIcon extends LineIcon {
        CopyIcon(int c) { super(c); }
        @Override void paint(Canvas c) {
            c.drawRoundRect(8, 8, 20, 20, 2.5f, 2.5f, p);
            c.drawLine(4, 15, 4, 6.5f, p);
            c.drawArc(4, 4, 9, 9, 180, 90, false, p);
            c.drawLine(6.5f, 4, 15, 4, p);
        }
    }

    private static final class ShareIcon extends LineIcon {
        ShareIcon(int c) { super(c); }
        @Override void paint(Canvas c) {
            c.drawLine(12, 3.5f, 12, 15, p);
            c.drawLine(7.5f, 8, 12, 3.5f, p);
            c.drawLine(16.5f, 8, 12, 3.5f, p);
            c.drawLine(5, 12, 5, 19, p);
            c.drawLine(5, 19, 19, 19, p);
            c.drawLine(19, 19, 19, 12, p);
        }
    }

    private static final class Chevron extends LineIcon {
        Chevron(int c) { super(c); }
        @Override void paint(Canvas c) {
            c.drawLine(6, 9, 12, 15, p);
            c.drawLine(12, 15, 18, 9, p);
        }
    }

    private static final class ShieldIcon extends LineIcon {
        ShieldIcon(int c) { super(c); }
        @Override void paint(Canvas c) {
            android.graphics.Path s = new android.graphics.Path();
            s.moveTo(12, 3);
            s.lineTo(19, 6);
            s.lineTo(19, 11.5f);
            s.cubicTo(19, 16, 16, 19.3f, 12, 21);
            s.cubicTo(8, 19.3f, 5, 16, 5, 11.5f);
            s.lineTo(5, 6);
            s.close();
            c.drawPath(s, p);
            c.drawLine(9, 12, 11.2f, 14.2f, p);
            c.drawLine(11.2f, 14.2f, 15.2f, 10, p);
        }
    }

    /** A settings gear: ring, hub and eight teeth. */
    private static final class GearIcon extends LineIcon {
        GearIcon(int c) { super(c); p.setStrokeWidth(1.8f); }
        @Override void paint(Canvas c) {
            c.drawCircle(12, 12, 6.2f, p);
            c.drawCircle(12, 12, 2.4f, p);
            Paint tooth = new Paint(p);
            tooth.setStrokeWidth(3f);
            tooth.setStrokeCap(Paint.Cap.BUTT);
            for (int i = 0; i < 8; i++) {
                double a = i * Math.PI / 4;
                float cx = (float) Math.cos(a), sy = (float) Math.sin(a);
                c.drawLine(12 + 6.2f * cx, 12 + 6.2f * sy, 12 + 8.8f * cx, 12 + 8.8f * sy, tooth);
            }
        }
    }

    private static final class FileIcon extends LineIcon {
        FileIcon(int c) { super(c); p.setStrokeWidth(1.8f); }
        @Override void paint(Canvas c) {
            android.graphics.Path f = new android.graphics.Path();
            f.moveTo(6, 3);
            f.lineTo(14, 3);
            f.lineTo(19, 8);
            f.lineTo(19, 21);
            f.lineTo(6, 21);
            f.close();
            c.drawPath(f, p);
            c.drawLine(14, 3, 14, 8, p);
            c.drawLine(14, 8, 19, 8, p);
        }
    }

    private static final class CloseIcon extends LineIcon {
        CloseIcon(int c) { super(c); }
        @Override void paint(Canvas c) {
            c.drawLine(6, 6, 18, 18, p);
            c.drawLine(18, 6, 6, 18, p);
        }
    }

    private static final class Check extends LineIcon {
        Check(int c) { super(c); p.setStrokeWidth(2.6f); }
        @Override void paint(Canvas c) {
            c.drawLine(5, 12.5f, 10, 17.5f, p);
            c.drawLine(10, 17.5f, 19, 7, p);
        }
    }
}
