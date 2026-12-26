package app.eddy.shell;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Base64;
import android.util.Log;
import android.view.WindowInsets;
import android.webkit.ConsoleMessage;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Runs the web app stored in assets/www/ under the private origin https://app.local/.
 * Each generated app is its own APK (own package), so it has its own origin storage,
 * localStorage, IndexedDB and cookies, which survive updates.
 *
 * Web features map to Android: getUserMedia → camera/microphone, geolocation → location,
 * &lt;input type=file&gt; → the system file picker. Runtime permissions are asked on first use, and only
 * for what the app declared (Eddy writes the declared permissions into the manifest).
 */
public class ShellActivity extends Activity {
    static final String ORIGIN = AppWeb.ORIGIN;
    private static final int REQ_WEB_PERMS = 1, REQ_GEO = 2, REQ_FILES = 3, REQ_SAVE = 4, REQ_NOTIFY = 5;
    private WebView web;

    // pending requests waiting for the user (one of each kind at a time)
    private PermissionRequest pendingWeb;
    private String pendingGeoOrigin;
    private GeolocationPermissions.Callback pendingGeo;
    private ValueCallback<Uri[]> pendingFiles;
    private byte[] pendingSave;
    private String pendingSaveId;
    private String[] pendingNotify;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                return AppWeb.serve(ShellActivity.this, req.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("app.local".equals(u.getHost())) return false;
                // links to the outside world open in the browser or the app that handles them
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i("EddyApp", m.messageLevel() + " " + m.sourceId() + ":" + m.lineNumber() + " " + m.message());
                return true;
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handleWebPermission(request));
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                String[] perms = {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
                if (!declared(perms[0]) && !declared(perms[1])) {
                    callback.invoke(origin, false, false);
                } else if (granted(perms[0]) || granted(perms[1])) {
                    callback.invoke(origin, true, false);
                } else {
                    pendingGeoOrigin = origin;
                    pendingGeo = callback;
                    requestPermissions(perms, REQ_GEO);
                }
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (pendingFiles != null) pendingFiles.onReceiveValue(null);
                pendingFiles = callback;
                try {
                    Intent i = params.createIntent();
                    if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    startActivityForResult(i, REQ_FILES);
                    return true;
                } catch (Exception e) {
                    pendingFiles = null;
                    return false;
                }
            }
        });
        web.addJavascriptInterface(new Bridge(), "EddyNative");
        web.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            v.setPadding(b.left, b.top, b.right, b.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(web);
        launch = launchData(getIntent());
        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(ORIGIN + "index.html");
    }

    /** Why the app was opened (a reminder, the widget, a share), for Eddy.launch(); null = normal start. */
    private volatile String launch;

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String l = launchData(intent);
        if (l == null) return;
        launch = l;
        // the page is already running: tell it
        web.evaluateJavascript("window.dispatchEvent(new CustomEvent('eddy:launch',{detail:" + l + "}))", null);
    }

    private String launchData(Intent i) {
        if (i == null) return null;
        String extra = i.getStringExtra(Powers.EXTRA_LAUNCH);
        if (extra != null) return extra;
        String action = i.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return null;
        if (!Powers.has(this, "share")) return null;
        try {
            JSONObject o = new JSONObject().put("type", "share");
            CharSequence text = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (text != null) o.put("text", text.toString());
            String subject = i.getStringExtra(Intent.EXTRA_SUBJECT);
            if (subject != null) o.put("subject", subject);
            List<Uri> uris = new ArrayList<>();
            if (Intent.ACTION_SEND.equals(action)) {
                Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
                if (u != null) uris.add(u);
            } else {
                ArrayList<Uri> list = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (list != null) uris.addAll(list);
            }
            org.json.JSONArray files = new org.json.JSONArray();
            long total = 0;
            for (Uri u : uris) {
                String type = getContentResolver().getType(u);
                byte[] data;
                try (InputStream in = getContentResolver().openInputStream(u)) {
                    java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[65536];
                    for (int r; in != null && (r = in.read(buf)) > 0; ) {
                        b.write(buf, 0, r);
                        if (total + b.size() > 20L * 1024 * 1024) throw new java.io.IOException("too large");
                    }
                    data = b.toByteArray();
                }
                total += data.length;
                String name = u.getLastPathSegment();
                try (android.database.Cursor c = getContentResolver().query(u, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (c != null && c.moveToFirst()) name = c.getString(0);
                } catch (Exception ignored) {
                }
                files.put(new JSONObject().put("name", name).put("type", type == null ? "application/octet-stream" : type)
                        .put("dataUrl", "data:" + (type == null ? "application/octet-stream" : type) + ";base64,"
                                + Base64.encodeToString(data, Base64.NO_WRAP)));
            }
            if (files.length() > 0) o.put("files", files);
            return o.toString();
        } catch (Exception e) {
            Log.e("EddyApp", "share", e);
            return null;
        }
    }

    // ---------------------------------------------------------------- permissions

    private boolean declared(String perm) {
        try {
            String[] req = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_PERMISSIONS).requestedPermissions;
            return req != null && Arrays.asList(req).contains(perm);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean granted(String perm) {
        return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    /** getUserMedia: map the requested resources to Android permissions, ask what is missing. */
    private void handleWebPermission(PermissionRequest request) {
        List<String> needed = new ArrayList<>();
        List<String> resources = new ArrayList<>();
        for (String r : request.getResources()) {
            String perm = PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r) ? Manifest.permission.CAMERA
                    : PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r) ? Manifest.permission.RECORD_AUDIO : null;
            if (perm == null || !declared(perm)) continue;
            resources.add(r);
            if (!granted(perm)) needed.add(perm);
        }
        if (resources.isEmpty()) {
            request.deny();
        } else if (needed.isEmpty()) {
            request.grant(resources.toArray(new String[0]));
        } else {
            if (pendingWeb != null) pendingWeb.deny();
            pendingWeb = request;
            requestPermissions(needed.toArray(new String[0]), REQ_WEB_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == REQ_WEB_PERMS && pendingWeb != null) {
            List<String> ok = new ArrayList<>();
            for (String r : pendingWeb.getResources()) {
                String perm = PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r) ? Manifest.permission.CAMERA
                        : PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r) ? Manifest.permission.RECORD_AUDIO : null;
                if (perm != null && granted(perm)) ok.add(r);
            }
            if (ok.isEmpty()) pendingWeb.deny();
            else pendingWeb.grant(ok.toArray(new String[0]));
            pendingWeb = null;
        } else if (code == REQ_GEO && pendingGeo != null) {
            boolean ok = granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION);
            pendingGeo.invoke(pendingGeoOrigin, ok, false);
            pendingGeo = null;
        } else if (code == REQ_NOTIFY && pendingNotify != null) {
            String[] n = pendingNotify;
            pendingNotify = null;
            if (granted(Manifest.permission.POST_NOTIFICATIONS)) postNotification(n[0], n[1]);
        }
    }

    // ---------------------------------------------------------------- results

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILES && pendingFiles != null) {
            pendingFiles.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
            pendingFiles = null;
        } else if (requestCode == REQ_SAVE && pendingSave != null) {
            boolean ok = false;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try (OutputStream o = getContentResolver().openOutputStream(data.getData())) {
                    o.write(pendingSave);
                    ok = true;
                } catch (Exception e) {
                    Log.e("EddyApp", "saveFile", e);
                }
            }
            String id = pendingSaveId;
            pendingSave = null;
            pendingSaveId = null;
            callback("saveFile", id, ok);
        }
    }

    /** Resolves a pending JS promise: window.__eddy(kind, id, ok). */
    private void callback(String kind, String id, boolean ok) {
        if (id == null) return;
        web.evaluateJavascript("window.__eddy&&window.__eddy(" + JSONObject.quote(kind) + "," + JSONObject.quote(id) + "," + ok + ")", null);
    }

    private void postNotification(String title, String text) {
        Powers.notify(this, (int) (System.currentTimeMillis() & 0x7FFFFFFF), title, text, null);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    /** Native bridge, exposed to JavaScript as window.EddyNative. */
    class Bridge extends CommonBridge {
        Bridge() {
            super(ShellActivity.this);
        }

        @JavascriptInterface
        @Override
        public String launch() {
            return launch == null ? "" : launch;
        }

        @JavascriptInterface
        @Override
        public void toast(String msg) {
            runOnUiThread(() -> Toast.makeText(ShellActivity.this, msg, Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        @Override
        public void vibrate(int ms) {
            Vibrator v = getSystemService(Vibrator.class);
            if (v != null) v.vibrate(VibrationEffect.createOneShot(Math.max(1, Math.min(ms, 2000)),
                    VibrationEffect.DEFAULT_AMPLITUDE));
        }

        /** Opens the system share sheet with a text (and an optional subject). */
        @JavascriptInterface
        @Override
        public void share(String text, String subject) {
            Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text);
            if (subject != null && !subject.isEmpty()) i.putExtra(Intent.EXTRA_SUBJECT, subject);
            runOnUiThread(() -> startActivity(Intent.createChooser(i, null)));
        }

        /**
         * Lets the user save a file where they choose. content is text, or base64 when isBase64 is true.
         * The outcome arrives as window.__eddy("saveFile", id, ok); the helper EddyNative.saveFile below wraps it.
         */
        @JavascriptInterface
        public void saveFileRaw(String id, String name, String mimeType, String content, boolean isBase64) {
            byte[] bytes = isBase64 ? Base64.decode(content, Base64.DEFAULT) : content.getBytes(StandardCharsets.UTF_8);
            runOnUiThread(() -> {
                pendingSave = bytes;
                pendingSaveId = id;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(mimeType == null || mimeType.isEmpty() ? "application/octet-stream" : mimeType)
                        .putExtra(Intent.EXTRA_TITLE, name);
                startActivityForResult(i, REQ_SAVE);
            });
        }

        /** Posts a notification (asks for the permission the first time; needs "notifications" declared). */
        @JavascriptInterface
        @Override
        public boolean notify(String title, String text) {
            if (!declared(Manifest.permission.POST_NOTIFICATIONS)) return false;
            if (granted(Manifest.permission.POST_NOTIFICATIONS)) {
                postNotification(title, text);
            } else {
                runOnUiThread(() -> {
                    pendingNotify = new String[]{title, text};
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
                });
            }
            return true;
        }

        /** Like the common one, and asks for the notification permission the first time. */
        @JavascriptInterface
        @Override
        public String remind(String json) {
            String err = super.remind(json);
            if (err.isEmpty() && !Powers.canNotify(ShellActivity.this)) {
                runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY));
            }
            return err;
        }
    }
}
