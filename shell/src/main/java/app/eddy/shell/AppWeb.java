package app.eddy.shell;

import android.content.Context;
import android.net.Uri;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Serves the app's files at https://app.local/ (from assets/www/), with window.Eddy injected into HTML pages. */
final class AppWeb {
    static final String ORIGIN = "https://app.local/";

    private AppWeb() {}

    /** The response for an app.local URL, or null for anything else (internet requests go through). */
    static WebResourceResponse serve(Context ctx, Uri u) {
        if (!"app.local".equals(u.getHost())) return null;
        String path = u.getPath();
        if (path == null || path.isEmpty() || path.endsWith("/")) path = (path == null ? "/" : path) + "index.html";
        try {
            InputStream in = ctx.getAssets().open("www" + path);
            if (path.endsWith(".html") || path.endsWith(".htm")) in = withShim(in);
            return new WebResourceResponse(mime(path), "utf-8", in);
        } catch (Exception e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                    null, new ByteArrayInputStream(("Not found: " + path).getBytes()));
        }
    }

    /**
     * window.Eddy: a friendly wrapper of the bridge, injected at the top of every page so it exists before
     * the app's own scripts run. Promises resolve through window.__eddy(kind, id, ok); errors become exceptions.
     */
    static final String SHIM = "<script>(function(){var P={};window.__eddy=function(k,id,ok){var f=P[id];"
            + "if(f){delete P[id];f(ok);}};var N=window.EddyNative;function E(m){if(m)throw new Error(m);}"
            + "function J(s){return s?JSON.parse(s):null;}window.Eddy={"
            + "toast:function(t){N.toast(String(t));},vibrate:function(ms){N.vibrate(ms|0);},"
            + "appInfo:function(){return JSON.parse(N.appInfo());},permissions:function(){return JSON.parse(N.permissions());},"
            + "share:function(text,subject){N.share(String(text),subject?String(subject):'');},"
            + "notify:function(title,text){return N.notify(String(title),String(text||''));},"
            + "saveFile:function(name,content,mime,isBase64){return new Promise(function(r){if(!N.saveFileRaw){r(false);return;}"
            + "var id=Math.random().toString(36).slice(2);P[id]=r;"
            + "N.saveFileRaw(id,String(name),mime||'',String(content),!!isBase64);});},"
            + "launch:function(){return J(N.launch());},"
            + "remind:function(r){var o=Object.assign({},r);if(o.at instanceof Date)o.at=o.at.getTime();"
            + "E(N.remind(JSON.stringify(o)));return true;},"
            + "cancelReminder:function(id){N.cancelReminder(String(id));},"
            + "reminders:function(){return JSON.parse(N.reminders());},"
            + "setBackground:function(m){E(N.setBackground(m|0));},"
            + "updateWidget:function(w){E(N.updateWidget(JSON.stringify(w||{})));},"
            + "isBackground:function(){return N.isBackground();},done:function(){N.done();}};})();</script>";

    private static InputStream withShim(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int r;
        while ((r = in.read(buf)) != -1) b.write(buf, 0, r);
        in.close();
        String html = b.toString("UTF-8");
        String lower = html.toLowerCase(Locale.ROOT);
        int at = lower.indexOf("<head>");
        at = at >= 0 ? at + 6 : 0;
        return new ByteArrayInputStream((html.substring(0, at) + SHIM + html.substring(at)).getBytes(StandardCharsets.UTF_8));
    }

    static String mime(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "text/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".gif")) return "image/gif";
        if (p.endsWith(".mp3")) return "audio/mpeg";
        if (p.endsWith(".wav")) return "audio/wav";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }
}
