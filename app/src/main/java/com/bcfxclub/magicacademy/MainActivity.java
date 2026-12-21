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
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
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
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int BUNDLED_VERSION = 3;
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
    private boolean updateDialogShowing = false;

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
                final int newVersion = remote;
                runOnUiThread(() -> promptUpdate(newVersion));
            } catch (Exception ignored) {}
        }).start();
    }

    private void promptUpdate(int newVersion) {
        if (isFinishing() || updateDialogShowing) return;
        updateDialogShowing = true;
        new AlertDialog.Builder(this)
            .setTitle("发现新版本")
            .setMessage("魔法学院有新内容啦！要现在更新吗？更新大约 11MB，建议连 Wi-Fi。")
            .setPositiveButton("立即更新", (d, w) -> { d.dismiss(); updateDialogShowing = false; startDownload(newVersion); })
            .setNegativeButton("稍后再说", (d, w) -> { d.dismiss(); updateDialogShowing = false; })
            .setCancelable(true)
            .setOnCancelListener(d -> updateDialogShowing = false)
            .show();
    }

    private interface ProgressCallback { void onProgress(long done, long total); }

    private String downloadIndex(File tmp, ProgressCallback cb) {
        String lastError = "网络连接失败";
        for (String urlStr : INDEX_URLS) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(urlStr + "?t=" + System.currentTimeMillis()).openConnection();
                c.setConnectTimeout(8000); c.setReadTimeout(60000);
                c.setRequestProperty("Cache-Control", "no-cache");
                int code = c.getResponseCode();
                if (code != 200) { lastError = "服务器返回 HTTP " + code; continue; }
                long totalLen = c.getContentLengthLong();
                InputStream in = c.getInputStream();
                OutputStream out = new FileOutputStream(tmp);
                byte[] buf = new byte[65536]; int n; long total = 0; long lastUi = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n); total += n;
                    long now = System.currentTimeMillis();
                    if (now - lastUi > 150) { lastUi = now; cb.onProgress(total, totalLen); }
                }
                cb.onProgress(total, totalLen);
                out.close(); in.close(); c.disconnect();
                if (total < 100000) { lastError = "下载文件不完整"; continue; }
                FileInputStream fis = new FileInputStream(tmp);
                byte[] head = new byte[512]; int hn = fis.read(head); fis.close();
                String h = new String(head, 0, Math.max(hn, 0), StandardCharsets.UTF_8).toLowerCase();
                if (!h.contains("<html") && !h.contains("<!doctype")) { lastError = "下载内容不正确"; continue; }
                return null; // success
            } catch (Exception e) {
                lastError = e.getMessage() != null ? e.getMessage() : "网络连接失败";
            }
        }
        return lastError;
    }

    private void startDownload(int newVersion) {
        if (isFinishing()) return;
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad / 2, pad, pad / 2);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(0);
        TextView label = new TextView(this);
        label.setText("正在下载新版本… 0%");
        label.setTextSize(16);
        layout.addView(label);
        layout.addView(bar);

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("正在更新魔法学院")
            .setView(layout)
            .setCancelable(false)
            .create();
        dialog.show();

        new Thread(() -> {
            File tmp = new File(webDir(), "index.html.tmp");
            String error = downloadIndex(tmp, (done, total) -> runOnUiThread(() -> {
                if (total > 0) {
                    int pct = (int) Math.min(100, done * 100 / total);
                    bar.setIndeterminate(false);
                    bar.setProgress(pct);
                    label.setText(String.format(Locale.CHINA, "正在下载新版本… %d%%（%.1f / %.1f MB）",
                        pct, done / 1048576.0, total / 1048576.0));
                } else {
                    bar.setIndeterminate(true);
                    label.setText(String.format(Locale.CHINA, "正在下载新版本… 已下载 %.1f MB", done / 1048576.0));
                }
            }));
            if (error == null) {
                try {
                    File dest = downloadedIndex();
                    if (dest.exists()) dest.delete();
                    if (!tmp.renameTo(dest)) throw new Exception("保存更新文件失败");
                    FileOutputStream vf = new FileOutputStream(new File(webDir(), "version.txt"));
                    vf.write(String.valueOf(newVersion).getBytes(StandardCharsets.UTF_8)); vf.close();
                } catch (Exception e) {
                    error = e.getMessage() != null ? e.getMessage() : "保存更新失败";
                }
            }
            final String finalError = error;
            runOnUiThread(() -> {
                dialog.dismiss();
                if (finalError == null) {
                    new AlertDialog.Builder(this)
                        .setTitle("更新完成")
                        .setMessage("魔法学院已经是最新版啦！")
                        .setPositiveButton("开始玩", (d, w) -> {
                            d.dismiss();
                            if (webView != null) webView.loadUrl(ORIGIN + "index.html");
                        })
                        .setCancelable(false)
                        .show();
                } else {
                    new AlertDialog.Builder(this)
                        .setTitle("更新失败")
                        .setMessage("没下载成功：" + finalError + "\n可以重试，或者先玩现在的版本。")
                        .setPositiveButton("重试", (d, w) -> { d.dismiss(); startDownload(newVersion); })
                        .setNegativeButton("先玩旧版", (d, w) -> d.dismiss())
                        .setCancelable(true)
                        .show();
                }
            });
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
