package app.eddy.shell;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * The app's periodic background task: loads background.html in a WebView with no window (same origin, so the
 * same localStorage and IndexedDB as the app). The page calls Eddy.done() when finished; after 50 s it is stopped.
 */
public class BackgroundJob extends JobService {
    private static final long LIMIT_MS = 50_000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView web;
    private JobParameters params;

    @Override
    public boolean onStartJob(JobParameters p) {
        params = p;
        web = new WebView(getApplicationContext());
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                return AppWeb.serve(BackgroundJob.this, req.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                return !"app.local".equals(req.getUrl().getHost()); // no navigation away in the background
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                Log.i("EddyApp", "[background] " + m.messageLevel() + " " + m.message());
                return true;
            }
        });
        web.addJavascriptInterface(new CommonBridge(this) {
            @JavascriptInterface
            @Override
            public boolean isBackground() {
                return true;
            }

            @JavascriptInterface
            @Override
            public void done() {
                main.post(() -> finish());
            }
        }, "EddyNative");
        web.loadUrl(AppWeb.ORIGIN + "background.html");
        main.postDelayed(this::finish, LIMIT_MS);
        return true;
    }

    private void finish() {
        if (web == null) return;
        web.destroy();
        web = null;
        main.removeCallbacksAndMessages(null);
        jobFinished(params, false);
    }

    @Override
    public boolean onStopJob(JobParameters p) {
        if (web != null) {
            web.destroy();
            web = null;
        }
        main.removeCallbacksAndMessages(null);
        return false;
    }
}
