package com.bcfxclub.magicacademy;
import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final int BUNDLED_VERSION = 2;
    private static final String ORIGIN = "https://magic.local/";
    private static final String[] VERSION_URLS = {
        "https://cdn.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/version.json",
        "https://raw.githubusercontent.com/bcfxclub/magic-academy-kids/main/version.json"
    };
    private static final String[] INDEX_URLS = {
        "https://cdn.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/index.html",
        "https://raw.githubusercontent.com/bcfxclub/magic-academy-kids/main/index.html"
    };
    private WebView webView;

    private File webDir() { File d = new File(getFilesDir(), "web"); if (!d.exists()) d.mkdirs(); return d; }
    private File downloadedIndex() { return new File(webDir(), "index.html"); }
    private int currentVersion() {
        try {
            File f = new File(webDir(), "version.txt");
            if (f.exists() && downloadedIndex().exists()) {
                BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
                int v = Integer.parseInt(r.readLine().trim()); r.close();
                return Math.max(v, BUNDLED_VERSION);
            }
        } catch (Exception ignored) {}
        return BUNDLED_VERSION;
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith(ORIGIN)) {
                    String path = request.getUrl().getPath();
                    if (path == null || path.equals("/") || path.equals("/index.html")) {
                        try {
                            InputStream in;
                            File dl = downloadedIndex();
                            if (dl.exists() && dl.length() > 100000) in = new FileInputStream(dl);
                            else in = getAssets().open("index.html");
                            return new WebResourceResponse("text/html", "utf-8", in);
                        } catch (Exception e) {
                            return new WebResourceResponse("text/plain", "utf-8",
                                new ByteArrayInputStream("load error".getBytes(StandardCharsets.UTF_8)));
                        }
                    }
                    return new WebResourceResponse("text/plain", "utf-8",
                        new ByteArrayInputStream(new byte[0]));
                }
                return super.shouldInterceptRequest(view, request);
            }
        });
        setContentView(webView);
        webView.loadUrl(ORIGIN + "index.html");
        checkUpdate();
    }

    private String fetchText(String urlStr) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr + "?t=" + System.currentTimeMillis()).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(15000);
        c.setRequestProperty("Cache-Control", "no-cache");
        if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
        BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(); String line;
        while ((line = r.readLine()) != null) sb.append(line);
        r.close(); c.disconnect();
        return sb.toString();
    }

    private boolean downloadIndex(File tmp) {
        for (String urlStr : INDEX_URLS) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(urlStr + "?t=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(8000); c.setReadTimeout(60000);
                c.setRequestProperty("Cache-Control", "no-cache");
                if (c.getResponseCode() != 200) continue;
                InputStream in = c.getInputStream();
                OutputStream out = new FileOutputStream(tmp);
                byte[] buf = new byte[65536]; int n; long total = 0;
                while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); total += n; }
                out.close(); in.close(); c.disconnect();
                if (total < 100000) continue;
                // sanity check: looks like html
                FileInputStream fis = new FileInputStream(tmp);
                byte[] head = new byte[512]; int hn = fis.read(head); fis.close();
                String h = new String(head, 0, Math.max(hn, 0), StandardCharsets.UTF_8).toLowerCase();
                if (!h.contains("<html") && !h.contains("<!doctype")) continue;
                return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    private void checkUpdate() {
        new Thread(() -> {
            try {
                int remote = -1;
                for (String u : VERSION_URLS) {
                    try {
                        JSONObject j = new JSONObject(fetchText(u));
                        remote = j.optInt("version", -1);
                        if (remote > 0) break;
                    } catch (Exception ignored) {}
                }
                if (remote <= currentVersion()) return;
                File tmp = new File(webDir(), "index.html.tmp");
                if (!downloadIndex(tmp)) return;
                File dest = downloadedIndex();
                if (dest.exists()) dest.delete();
                if (!tmp.renameTo(dest)) return;
                FileOutputStream vf = new FileOutputStream(new File(webDir(), "version.txt"));
                vf.write(String.valueOf(remote).getBytes(StandardCharsets.UTF_8)); vf.close();
                runOnUiThread(() -> {
                    Toast.makeText(this, "已更新到最新版", Toast.LENGTH_SHORT).show();
                    if (webView != null) webView.loadUrl(ORIGIN + "index.html");
                });
            } catch (Exception ignored) {}
        }).start();
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) { webView.goBack(); return; }
        new AlertDialog.Builder(this)
            .setTitle("要退出魔法学院吗？")
            .setMessage("点「继续玩」就留下来，点「退出」才离开哦。")
            .setPositiveButton("继续玩", (d, w) -> d.dismiss())
            .setNegativeButton("退出", (d, w) -> { d.dismiss(); finish(); })
            .setCancelable(true)
            .show();
    }
    @Override protected void onDestroy() { if (webView != null) { webView.destroy(); webView = null; } super.onDestroy(); }
}
