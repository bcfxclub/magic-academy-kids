package com.bcfxclub.magicacademy;
import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.util.Base64;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends Activity {
    private static final String TAG = "MagicAcademy";
    private static final int BUNDLED_VERSION = 39;
    private static final int REQ_WEB_AUDIO = 1001;
    private static final int REQ_NATIVE_RECORD = 1002;
    private static final int MAX_RECORD_MS = 60000;
    private static final String ORIGIN = "https://magic.local/";
    // Update sources are raced in parallel (see checkUpdateRound): the
    // first source reporting a newer version prompts immediately, so a
    // slow/blocked source can no longer delay or swallow the prompt.
    // jsDelivr is listed on three edge hostnames because any single edge
    // may be unreachable from the device network while another works.
    private static final String[] VERSION_URLS = {
        "https://raw.githubusercontent.com/bcfxclub/magic-academy-kids/main/version.json",
        "https://cdn.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/version.json",
        "https://fastly.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/version.json",
        "https://gcore.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/version.json"
    };
    private static final String[] INDEX_URLS = {
        "https://raw.githubusercontent.com/bcfxclub/magic-academy-kids/main/index.html",
        "https://cdn.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/index.html",
        "https://fastly.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/index.html",
        "https://gcore.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/index.html"
    };
    private WebView webView;
    // v37 splash: covers the WebView from the first frame so the old UI
    // (bundled page / previous download / stale cache) is never flashed
    // before the newest page is ready. Lifted only when the page signals
    // pageReady() AND the startup update check has resolved (or the user
    // chose to play now / a safety timeout fired).
    private FrameLayout splashView;
    private TextView splashStatus;
    private ProgressBar splashBar;
    private Button splashApplyBtn;
    private Button splashLaterBtn;
    private volatile boolean splashShowing = true;
    private volatile boolean pageReadyFlag = false;
    private volatile boolean startupCheckResolved = false;
    private volatile boolean downloadingUpdate = false;
    private boolean updateDialogShowing = false;
    private volatile boolean updateChecking = false;
    private volatile long lastCheckStartMs = 0;
    private volatile long lastCheckSuccessMs = 0;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // TTS state; guarded by ttsLock (bridge methods run on a binder thread).
    private final Object ttsLock = new Object();
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean ttsFailed = false;
    private String pendingSpeech = null;
    // Microphone / recording state; only touched on the UI thread.
    private PermissionRequest pendingWebPermission = null;
    private boolean pendingNativeRecording = false;
    private MediaRecorder recorder = null;
    private File recordingFile = null;
    private boolean recording = false;
    private final Runnable autoStopRunnable = () -> stopRecordingInternal();
    // Optional recording-level callback for the page (silence detection):
    // while recording, report MediaRecorder.getMaxAmplitude() normalized
    // to 0..1 about every 100ms via window.onMagicNativeRecordingLevel.
    // The page may ignore it; start/stop behaviour is unchanged.
    private final Runnable recordingLevelRunnable = new Runnable() {
        @Override public void run() {
            if (!recording || recorder == null) return;
            try {
                int amplitude = recorder.getMaxAmplitude();
                double level = Math.min(1.0, Math.max(0.0, amplitude / 32767.0));
                if (webView != null && !isFinishing()) {
                    String js = "window.onMagicNativeRecordingLevel&&"
                        + "window.onMagicNativeRecordingLevel("
                        + String.format(Locale.US, "%.4f", level) + ");";
                    webView.evaluateJavascript(js, null);
                }
            } catch (Exception ignored) {
                // Recorder may have just stopped; stop reporting.
                return;
            }
            if (recording && recorder != null) {
                mainHandler.postDelayed(this, 100);
            }
        }
    };

    private File webDir() { File d = new File(getFilesDir(), "web"); if (!d.exists()) d.mkdirs(); return d; }
    private File downloadedIndex() { return new File(webDir(), "index.html"); }
    // Background-downloaded update waiting for the user to tap apply.
    private File pendingIndex() { return new File(webDir(), "pending.html"); }
    private int pendingVersion() {
        try {
            File pf = pendingIndex();
            File f = new File(webDir(), "pending.txt");
            if (!f.exists() || !pf.exists() || pf.length() <= 100000) return -1;
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
            String line = r.readLine(); String sizeLine = r.readLine(); r.close();
            if (line == null) return -1;
            if (sizeLine != null && !sizeLine.trim().isEmpty()) {
                long recorded = Long.parseLong(sizeLine.trim());
                if (recorded > 0 && pf.length() != recorded) return -1;
            }
            int v = Integer.parseInt(line.trim());
            return v > currentVersion() ? v : -1;
        } catch (Exception ignored) { return -1; }
    }
    private String pendingMd5() {
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(new File(webDir(), "pending.txt")), StandardCharsets.UTF_8));
            r.readLine(); r.readLine(); String m = r.readLine(); r.close();
            return m != null ? m.trim() : "";
        } catch (Exception ignored) { return ""; }
    }
    // Version of the downloaded page, or -1 if there is no usable download.
    private int downloadedVersion() {
        try {
            File dl = downloadedIndex();
            File f = new File(webDir(), "version.txt");
            if (!f.exists() || !dl.exists() || dl.length() <= 100000) return -1;
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
            String line = r.readLine();
            String sizeLine = r.readLine(); r.close();
            if (line == null) return -1;
            // version.txt lines: version / byte size / md5 (size+md5 added
            // in APK v2.0). If a size was recorded and the file on disk no
            // longer matches it, the download is truncated/corrupt: ignore
            // it so the bundled page serves and the update re-prompts
            // instead of the bad copy suppressing updates forever.
            if (sizeLine != null && !sizeLine.trim().isEmpty()) {
                long recorded = Long.parseLong(sizeLine.trim());
                if (recorded > 0 && dl.length() != recorded) return -1;
            }
            return Integer.parseInt(line.trim());
        } catch (Exception ignored) { return -1; }
    }
    private String apkVersionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "";
        } catch (Exception e) { return ""; }
    }
    private long apkVersionCode() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) { return 0; }
    }
    private int currentVersion() {
        return Math.max(BUNDLED_VERSION, downloadedVersion());
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // FIRST frame must be the brand splash: put it on screen before
        // creating the WebView / TTS (slow on MT8167), otherwise the
        // window background (old dark blue) shows for seconds.
        splashView = buildSplash();
        FrameLayout earlyRoot = new FrameLayout(this);
        earlyRoot.setBackgroundColor(Color.parseColor("#a8dcff"));
        earlyRoot.addView(splashView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(earlyRoot);
        webView = new WebView(this);
        // Invisible (not merely covered) until splash lifts: guarantees
        // the old/bundled page can never flash through.
        webView.setVisibility(View.INVISIBLE);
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
        // Never serve a stale cached copy of the page: that is one way the
        // previous version's UI flashed on startup before the new one.
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.setBackgroundColor(Color.parseColor("#a8dcff"));
        initTts();
        webView.addJavascriptInterface(new MagicNativeBridge(), "MagicNative");
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest request) {
                handleWebPermissionRequest(request);
            }
            @Override public void onPermissionRequestCanceled(PermissionRequest request) {
                if (pendingWebPermission == request) pendingWebPermission = null;
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                // Fallback if the page never calls pageReady() (old page).
                mainHandler.postDelayed(() -> {
                    pageReadyFlag = true;
                    maybeLiftSplash();
                }, 1800);
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith(ORIGIN)) {
                    String path = request.getUrl().getPath();
                    if (path == null || path.equals("/") || path.equals("/index.html")) {
                        try {
                            InputStream in;
                            File dl = downloadedIndex();
                            // Only a download newer than the bundled page may
                            // shadow it; an old download (e.g. v3) must not
                            // hide a newer bundled page (e.g. v4 in a new APK).
                            if (dl.exists() && dl.length() > 100000
                                    && downloadedVersion() > BUNDLED_VERSION) in = new FileInputStream(dl);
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
        webView.clearCache(true);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#a8dcff"));
        root.addView(webView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        if (splashView.getParent() != null)
            ((android.view.ViewGroup) splashView.getParent()).removeView(splashView);
        root.addView(splashView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        // Load the newest page we already have (downloaded > bundled)
        // behind the splash; the child only ever sees the splash, then
        // the finished new UI -- home page included.
        webView.loadUrl(ORIGIN + "index.html");
        // Safety: never trap the child on the splash.
        mainHandler.postDelayed(() -> {
            startupCheckResolved = true;
            maybeLiftSplash();
        }, 12000);
        mainHandler.postDelayed(() -> {
            if (splashShowing && !downloadingUpdate && pendingVersion() < 0) {
                startupCheckResolved = true;
                pageReadyFlag = true;
                maybeLiftSplash();
            }
        }, 20000);
        startStartupUpdateFlow();
    }

    @Override protected void onResume() {
        super.onResume();
        // Cold start may race Wi-Fi wake-up: if no update source has
        // answered yet in this process, retry when the app comes back to
        // the foreground (throttled), instead of staying silent until the
        // process is killed.
        long now = System.currentTimeMillis();
        if (!splashShowing && !updateChecking && !downloadingUpdate
                && !updateDialogShowing && now - lastCheckStartMs > 45000) {
            // Background: check + download silently, prompt to apply.
            checkUpdate(false);
        }
    }

    private String fetchText(String urlStr) throws Exception {
        String bust = "?t=" + System.currentTimeMillis() + "&r=" + (int) (Math.random() * 1000000);
        HttpURLConnection c = (HttpURLConnection) new URL(urlStr + bust).openConnection();
        c.setConnectTimeout(6000); c.setReadTimeout(8000);
        c.setUseCaches(false);
        c.setRequestProperty("Cache-Control", "no-cache");
        c.setRequestProperty("Pragma", "no-cache");
        c.setRequestProperty("User-Agent", "MagicAcademy/" + apkVersionName() + " Android");
        if (c.getResponseCode() != 200) throw new Exception("HTTP " + c.getResponseCode());
        BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(); String line;
        while ((line = r.readLine()) != null) sb.append(line);
        r.close(); c.disconnect();
        return sb.toString();
    }

    private static class RemoteInfo {
        int version = -1; long size = 0; String md5 = ""; String source = "";
    }

    // One parallel round over all sources. Returns as soon as any source
    // reports a version newer than current (prompt must not wait for slow
    // sources), otherwise after all sources answer or the deadline hits.
    // Returns null when every source failed; otherwise the best info seen
    // (version <= current means up to date).
    private RemoteInfo checkUpdateRound(final int current) {
        final Object lock = new Object();
        final RemoteInfo[] best = new RemoteInfo[1];
        final int[] done = new int[1];
        for (final String u : VERSION_URLS) {
            new Thread(() -> {
                try {
                    JSONObject j = new JSONObject(fetchText(u));
                    RemoteInfo info = new RemoteInfo();
                    info.version = j.optInt("version", -1);
                    info.size = j.optLong("size", 0);
                    info.md5 = j.optString("md5", "");
                    info.source = u;
                    if (info.version < 0) throw new Exception("bad version.json");
                    Log.i(TAG, "update check ok " + u + " -> v" + info.version);
                    synchronized (lock) {
                        if (best[0] == null || info.version > best[0].version) best[0] = info;
                        done[0]++; lock.notifyAll();
                    }
                } catch (Exception e) {
                    Log.w(TAG, "update check failed " + u + ": " + e);
                    synchronized (lock) { done[0]++; lock.notifyAll(); }
                }
            }).start();
        }
        long deadline = System.currentTimeMillis() + 12000;
        synchronized (lock) {
            while (true) {
                if (best[0] != null && best[0].version > current) return best[0];
                if (done[0] >= VERSION_URLS.length) return best[0];
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0) return best[0];
                try { lock.wait(wait); } catch (InterruptedException e) { return best[0]; }
            }
        }
    }

    private boolean isSnoozed(int version) {
        try {
            SharedPreferences sp = getSharedPreferences("magic-update", MODE_PRIVATE);
            return sp.getInt("snoozedVersion", -1) == version
                && System.currentTimeMillis() - sp.getLong("snoozedAt", 0) < 12L * 3600 * 1000;
        } catch (Exception e) { return false; }
    }
    private void snooze(int version) {
        try {
            getSharedPreferences("magic-update", MODE_PRIVATE).edit()
                .putInt("snoozedVersion", version)
                .putLong("snoozedAt", System.currentTimeMillis()).apply();
        } catch (Exception ignored) {}
    }

    // ---- v37 splash + background update flow ----
    private FrameLayout buildSplash() {
        float d = getResources().getDisplayMetrics().density;
        FrameLayout splash = new FrameLayout(this);
        splash.setBackgroundColor(Color.parseColor("#a8dcff"));
        splash.setClickable(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        int pad = (int) (32 * d);
        col.setPadding(pad, pad, pad, pad);
        TextView title = new TextView(this);
        title.setText("🏰 魔法学院启蒙乐园");
        title.setTextSize(34);
        title.setTextColor(Color.parseColor("#33235e"));
        title.setGravity(Gravity.CENTER);
        col.addView(title);
        splashStatus = new TextView(this);
        splashStatus.setText("正在打开魔法学院，检查有没有新版本…");
        splashStatus.setTextSize(18);
        splashStatus.setTextColor(Color.parseColor("#4a3a7a"));
        splashStatus.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (18 * d);
        col.addView(splashStatus, lp);
        splashBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        splashBar.setMax(100);
        splashBar.setIndeterminate(true);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
            (int) (420 * d), LinearLayout.LayoutParams.WRAP_CONTENT);
        bp.topMargin = (int) (16 * d);
        bp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(splashBar, bp);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rp.topMargin = (int) (22 * d);
        splashApplyBtn = new Button(this);
        splashApplyBtn.setText("立即更新");
        splashApplyBtn.setTextSize(20);
        splashApplyBtn.setVisibility(View.GONE);
        splashApplyBtn.setOnClickListener(v -> applyPendingUpdate());
        row.addView(splashApplyBtn);
        splashLaterBtn = new Button(this);
        splashLaterBtn.setText("先玩现在的");
        splashLaterBtn.setTextSize(18);
        splashLaterBtn.setOnClickListener(v -> {
            int pv = pendingVersion();
            if (pv > 0) snooze(pv);
            startupCheckResolved = true;
            pageReadyFlag = true;
            liftSplash();
        });
        row.addView(splashLaterBtn);
        col.addView(row, rp);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        splash.addView(col, cp);
        return splash;
    }

    private void setSplashStatus(String text, int pct) {
        runOnUiThread(() -> {
            if (splashStatus != null) splashStatus.setText(text);
            if (splashBar != null) {
                if (pct < 0) splashBar.setIndeterminate(true);
                else { splashBar.setIndeterminate(false); splashBar.setProgress(pct); }
            }
        });
    }

    private void maybeLiftSplash() {
        if (splashShowing && pageReadyFlag && startupCheckResolved
                && pendingVersion() < 0) {
            liftSplash();
        }
    }

    private void liftSplash() {
        runOnUiThread(() -> {
            splashShowing = false;
            if (webView != null) webView.setVisibility(View.VISIBLE);
            if (splashView != null) splashView.setVisibility(View.GONE);
        });
    }

    private void showSplash(String status) {
        runOnUiThread(() -> {
            splashShowing = true;
            pageReadyFlag = false;
            if (webView != null) webView.setVisibility(View.INVISIBLE);
            if (splashView != null) splashView.setVisibility(View.VISIBLE);
            if (splashApplyBtn != null) splashApplyBtn.setVisibility(View.GONE);
            if (splashLaterBtn != null) splashLaterBtn.setText("先玩现在的");
            setSplashStatus(status, -1);
        });
    }

    // Pending update is downloaded: offer manual apply (splash buttons at
    // startup, dialog during play). Never auto-swap mid-play.
    private void offerApplyPending() {
        final int pv = pendingVersion();
        if (pv < 0) return;
        runOnUiThread(() -> {
            if (isFinishing()) return;
            if (splashShowing) {
                setSplashStatus("新版本 v" + pv + " 已经下载好啦！点「立即更新」打开新版，"
                    + "或者先玩现在的。", 100);
                if (splashApplyBtn != null) splashApplyBtn.setVisibility(View.VISIBLE);
                if (splashLaterBtn != null) splashLaterBtn.setText("稍后再说");
            } else if (!updateDialogShowing) {
                updateDialogShowing = true;
                new AlertDialog.Builder(this)
                    .setTitle("新版本下载好啦")
                    .setMessage("魔法学院内容 v" + pv + " 已经在后台下载好，"
                        + "现在更新吗？进度不会丢。")
                    .setPositiveButton("立即更新", (d, w) -> {
                        d.dismiss(); updateDialogShowing = false; applyPendingUpdate();
                    })
                    .setNegativeButton("稍后再说", (d, w) -> {
                        d.dismiss(); updateDialogShowing = false; snooze(pv);
                    })
                    .setCancelable(true)
                    .setOnCancelListener(d -> { updateDialogShowing = false; snooze(pv); })
                    .show();
            }
        });
    }

    private void applyPendingUpdate() {
        final int pv = pendingVersion();
        if (pv < 0) { startupCheckResolved = true; maybeLiftSplash(); return; }
        showSplash("正在打开新版本 v" + pv + "…");
        new Thread(() -> {
            String error = null;
            try {
                File dest = downloadedIndex();
                if (dest.exists()) dest.delete();
                if (!pendingIndex().renameTo(dest)) throw new Exception("保存更新文件失败");
                File vtmp = new File(webDir(), "version.txt.tmp");
                FileOutputStream vf = new FileOutputStream(vtmp);
                String record = pv + "\n" + dest.length() + "\n" + pendingMd5() + "\n";
                vf.write(record.getBytes(StandardCharsets.UTF_8));
                vf.flush(); vf.getFD().sync(); vf.close();
                File vdest = new File(webDir(), "version.txt");
                if (vdest.exists()) vdest.delete();
                if (!vtmp.renameTo(vdest)) throw new Exception("保存更新文件失败");
                new File(webDir(), "pending.txt").delete();
            } catch (Exception e) {
                error = e.getMessage() != null ? e.getMessage() : "更新失败";
            }
            final String finalError = error;
            runOnUiThread(() -> {
                startupCheckResolved = true;
                if (finalError == null) {
                    pageReadyFlag = false;
                    if (webView != null) {
                        webView.clearCache(true);
                        webView.loadUrl(ORIGIN + "index.html");
                    }
                    // Safety lift if pageReady never arrives.
                    mainHandler.postDelayed(() -> {
                        pageReadyFlag = true; maybeLiftSplash();
                    }, 8000);
                } else {
                    Toast.makeText(this, "更新失败：" + finalError, Toast.LENGTH_LONG).show();
                    pageReadyFlag = true;
                    liftSplash();
                }
            });
        }).start();
    }

    private void startStartupUpdateFlow() {
        if (pendingVersion() > 0) {
            // Downloaded last time, waiting for manual apply: ask on the
            // splash instead of flashing the old home page first.
            offerApplyPending();
            return;
        }
        checkUpdate(false);
    }

    // manual=true comes from the parent-zone button and always reports a
    // result. Automatic checks run in the background: check, download the
    // new version fully, then prompt to apply manually. At startup the
    // splash stays up (with progress) until this resolves or the user
    // taps "先玩现在的".
    private void checkUpdate(final boolean manual) {
        if (pendingVersion() > 0) {
            if (manual || splashShowing || !isSnoozed(pendingVersion())) {
                offerApplyPending();
            }
            return;
        }
        synchronized (this) {
            if (updateChecking || downloadingUpdate) {
                if (manual) runOnUiThread(() ->
                    Toast.makeText(this, "正在后台检查/下载更新…", Toast.LENGTH_SHORT).show());
                return;
            }
            updateChecking = true;
            lastCheckStartMs = System.currentTimeMillis();
        }
        final AlertDialog[] progress = new AlertDialog[1];
        if (manual && !splashShowing) {
            runOnUiThread(() -> {
                if (isFinishing()) return;
                progress[0] = new AlertDialog.Builder(this)
                    .setTitle("检查更新")
                    .setMessage("正在检查有没有新版本…")
                    .setCancelable(false).show();
            });
        }
        if (splashShowing) setSplashStatus("正在打开魔法学院，检查有没有新版本…", -1);
        new Thread(() -> {
            try {
                int attempts = manual ? 1 : 4;
                long[] backoffMs = {5000, 15000, 40000};
                for (int attempt = 0; attempt < attempts; attempt++) {
                    if (attempt > 0) {
                        // Splash safety timeout may already have lifted;
                        // keep retrying quietly in the background.
                        try { Thread.sleep(backoffMs[Math.min(attempt - 1, backoffMs.length - 1)]); }
                        catch (InterruptedException e) { return; }
                        if (isFinishing()) return;
                        lastCheckStartMs = System.currentTimeMillis();
                    }
                    RemoteInfo info = checkUpdateRound(currentVersion());
                    if (info != null) {
                        lastCheckSuccessMs = System.currentTimeMillis();
                        final RemoteInfo found = info;
                        runOnUiThread(() -> {
                            if (progress[0] != null) progress[0].dismiss();
                        });
                        if (found.version > currentVersion()) {
                            // Background auto-download; apply stays manual.
                            startDownload(found, manual);
                        } else {
                            startupCheckResolved = true;
                            runOnUiThread(() -> {
                                maybeLiftSplash();
                                if (manual) showUpToDate();
                            });
                        }
                        return;
                    }
                    Log.w(TAG, "update check round " + (attempt + 1) + " all sources failed");
                }
                lastCheckStartMs = System.currentTimeMillis();
                startupCheckResolved = true;
                runOnUiThread(() -> {
                    if (progress[0] != null) progress[0].dismiss();
                    maybeLiftSplash();
                    if (manual) showCheckFailed();
                });
            } finally {
                synchronized (this) { updateChecking = false; }
                if (manual) runOnUiThread(() -> {
                    if (progress[0] != null && progress[0].isShowing()) progress[0].dismiss();
                });
            }
        }).start();
    }

    private void showUpToDate() {
        if (isFinishing() || updateDialogShowing) return;
        updateDialogShowing = true;
        new AlertDialog.Builder(this)
            .setTitle("已经是最新版")
            .setMessage("魔法学院内容 v" + currentVersion() + "，App v" + apkVersionName()
                + "，不用更新啦。")
            .setPositiveButton("好", (d, w) -> { d.dismiss(); updateDialogShowing = false; })
            .setCancelable(true)
            .setOnCancelListener(d -> updateDialogShowing = false)
            .show();
    }

    private void showCheckFailed() {
        if (isFinishing() || updateDialogShowing) return;
        updateDialogShowing = true;
        new AlertDialog.Builder(this)
            .setTitle("检查更新失败")
            .setMessage("连不上更新服务器（当前内容 v" + currentVersion() + "，App v"
                + apkVersionName() + "）。请确认平板已联网，再重试。")
            .setPositiveButton("重试", (d, w) -> { d.dismiss(); updateDialogShowing = false; checkUpdate(true); })
            .setNegativeButton("先玩现在的", (d, w) -> { d.dismiss(); updateDialogShowing = false; })
            .setCancelable(true)
            .setOnCancelListener(d -> updateDialogShowing = false)
            .show();
    }

    private interface ProgressCallback { void onProgress(long done, long total); }

    private String downloadIndex(File tmp, RemoteInfo expected, ProgressCallback cb) {
        String lastError = "网络连接失败";
        for (String urlStr : INDEX_URLS) {
            try {
                String bust = "?t=" + System.currentTimeMillis() + "&r=" + (int) (Math.random() * 1000000);
                HttpURLConnection c = (HttpURLConnection) new URL(urlStr + bust).openConnection();
                c.setConnectTimeout(8000); c.setReadTimeout(60000);
                c.setUseCaches(false);
                c.setRequestProperty("Cache-Control", "no-cache");
                c.setRequestProperty("Pragma", "no-cache");
                c.setRequestProperty("User-Agent", "MagicAcademy/" + apkVersionName() + " Android");
                int code = c.getResponseCode();
                if (code != 200) { lastError = "服务器返回 HTTP " + code; continue; }
                long totalLen = c.getContentLengthLong();
                InputStream in = c.getInputStream();
                OutputStream out = new FileOutputStream(tmp);
                MessageDigest digest = MessageDigest.getInstance("MD5");
                byte[] buf = new byte[65536]; int n; long total = 0; long lastUi = 0;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n); digest.update(buf, 0, n); total += n;
                    long now = System.currentTimeMillis();
                    if (now - lastUi > 150) { lastUi = now; cb.onProgress(total, totalLen); }
                }
                cb.onProgress(total, totalLen);
                out.close(); in.close(); c.disconnect();
                if (total < 100000) { lastError = "下载文件不完整"; continue; }
                // A truncated body must never be recorded as the new
                // version: verify against Content-Length and, when
                // version.json provides them, the exact size and MD5.
                if (totalLen > 0 && total != totalLen) { lastError = "下载文件不完整"; continue; }
                if (expected.size > 0 && total != expected.size) { lastError = "下载文件大小不对"; continue; }
                if (expected.md5 != null && !expected.md5.isEmpty()) {
                    StringBuilder hex = new StringBuilder();
                    for (byte b : digest.digest()) hex.append(String.format(Locale.US, "%02x", b));
                    if (!hex.toString().equalsIgnoreCase(expected.md5.trim())) {
                        lastError = "下载文件校验不对"; continue;
                    }
                }
                FileInputStream fis = new FileInputStream(tmp);
                byte[] head = new byte[512]; int hn = fis.read(head);
                long tailSkip = Math.max(0, total - 1024);
                fis.getChannel().position(tailSkip);
                byte[] tail = new byte[1024]; int tn = fis.read(tail); fis.close();
                String h = new String(head, 0, Math.max(hn, 0), StandardCharsets.UTF_8).toLowerCase();
                String t = new String(tail, 0, Math.max(tn, 0), StandardCharsets.UTF_8).toLowerCase();
                if ((!h.contains("<html") && !h.contains("<!doctype")) || !t.contains("</html>")) {
                    lastError = "下载内容不正确"; continue;
                }
                return null; // success
            } catch (Exception e) {
                lastError = e.getMessage() != null ? e.getMessage() : "网络连接失败";
            }
        }
        return lastError;
    }

    // Download to pending.html in the background (progress on the splash
    // at startup, progress dialog for manual checks, quiet toast during
    // play), verify size/MD5, then prompt for manual apply.
    private void startDownload(RemoteInfo info, final boolean manual) {
        final int newVersion = info.version;
        if (isFinishing()) return;
        synchronized (this) {
            if (downloadingUpdate) return;
            downloadingUpdate = true;
        }
        final AlertDialog[] dialog = new AlertDialog[1];
        final ProgressBar[] bar = new ProgressBar[1];
        final TextView[] label = new TextView[1];
        if (!splashShowing) {
            runOnUiThread(() -> {
                if (isFinishing()) return;
                int pad = (int) (24 * getResources().getDisplayMetrics().density);
                LinearLayout layout = new LinearLayout(this);
                layout.setOrientation(LinearLayout.VERTICAL);
                layout.setPadding(pad, pad / 2, pad, pad / 2);
                bar[0] = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
                bar[0].setMax(100);
                label[0] = new TextView(this);
                label[0].setText("正在后台下载新版本 v" + newVersion + "… 0%");
                label[0].setTextSize(16);
                layout.addView(label[0]);
                layout.addView(bar[0]);
                dialog[0] = new AlertDialog.Builder(this)
                    .setTitle("后台下载更新")
                    .setView(layout)
                    .setNegativeButton("后台下载，先玩", (d, w) -> d.dismiss())
                    .setCancelable(true)
                    .create();
                dialog[0].show();
            });
        } else {
            setSplashStatus("发现新版本 v" + newVersion + "，正在后台下载… 0%", 0);
        }
        new Thread(() -> {
            File tmp = new File(webDir(), "pending.html.tmp");
            String error = downloadIndex(tmp, info, (done, total) -> {
                if (total > 0) {
                    int pct = (int) Math.min(100, done * 100 / total);
                    String text = String.format(Locale.CHINA,
                        "正在后台下载新版本 v%d… %d%%（%.1f / %.1f MB）",
                        newVersion, pct, done / 1048576.0, total / 1048576.0);
                    if (splashShowing) setSplashStatus(text, pct);
                    runOnUiThread(() -> {
                        if (bar[0] != null) { bar[0].setIndeterminate(false); bar[0].setProgress(pct); }
                        if (label[0] != null) label[0].setText(text);
                    });
                } else if (splashShowing) {
                    setSplashStatus(String.format(Locale.CHINA,
                        "正在后台下载新版本 v%d… 已下载 %.1f MB", newVersion, done / 1048576.0), -1);
                }
            });
            if (error == null) {
                try {
                    File dest = pendingIndex();
                    if (dest.exists()) dest.delete();
                    if (!tmp.renameTo(dest)) throw new Exception("保存更新文件失败");
                    File vtmp = new File(webDir(), "pending.txt.tmp");
                    FileOutputStream vf = new FileOutputStream(vtmp);
                    String record = newVersion + "\n" + dest.length() + "\n"
                        + (info.md5 != null ? info.md5 : "") + "\n";
                    vf.write(record.getBytes(StandardCharsets.UTF_8));
                    vf.flush(); vf.getFD().sync(); vf.close();
                    File vdest = new File(webDir(), "pending.txt");
                    if (vdest.exists()) vdest.delete();
                    if (!vtmp.renameTo(vdest)) throw new Exception("保存更新文件失败");
                } catch (Exception e) {
                    error = e.getMessage() != null ? e.getMessage() : "保存更新失败";
                }
            }
            synchronized (this) { downloadingUpdate = false; }
            final String finalError = error;
            runOnUiThread(() -> {
                if (dialog[0] != null && dialog[0].isShowing()) dialog[0].dismiss();
                if (finalError == null) {
                    offerApplyPending();
                } else {
                    startupCheckResolved = true;
                    maybeLiftSplash();
                    if (manual || !splashShowing) {
                        new AlertDialog.Builder(this)
                            .setTitle("下载更新失败")
                            .setMessage("新版本没下载成功：" + finalError
                                + "\n可以重试，或者先玩现在的版本。")
                            .setPositiveButton("重试", (d, w) -> { d.dismiss(); startDownload(info, true); })
                            .setNegativeButton("先玩现在的", (d, w) -> d.dismiss())
                            .setCancelable(true)
                            .show();
                    }
                }
            });
        }).start();
    }

    // ---- Native bridge exposed to the page as window.MagicNative ----
    // Methods run on a binder thread: TTS calls are thread-safe and guarded
    // by ttsLock; recording work is marshalled to the UI thread.
    private class MagicNativeBridge {
        @JavascriptInterface public String getVersionInfo() {
            try {
                JSONObject j = new JSONObject();
                j.put("contentVersion", currentVersion());
                j.put("bundledVersion", BUNDLED_VERSION);
                j.put("downloadedVersion", downloadedVersion());
                j.put("pendingVersion", pendingVersion());
                j.put("apkVersionName", apkVersionName());
                j.put("apkVersionCode", apkVersionCode());
                return j.toString();
            } catch (Exception e) { return "{}"; }
        }
        @JavascriptInterface public void pageReady() {
            pageReadyFlag = true;
            runOnUiThread(() -> maybeLiftSplash());
        }
        @JavascriptInterface public void checkUpdateManual() {
            runOnUiThread(() -> checkUpdate(true));
        }
        @JavascriptInterface public void speak(String text) { speakNative(text); }
        @JavascriptInterface public void stopSpeaking() { stopSpeakingNative(); }
        @JavascriptInterface public void startRecording() {
            runOnUiThread(() -> startRecordingInternal());
        }
        @JavascriptInterface public void stopRecording() {
            runOnUiThread(() -> stopRecordingInternal());
        }
    }

    // ---- Chinese TTS (little-girl voice for the sprite) ----
    private void initTts() {
        try {
            tts = new TextToSpeech(this, status -> {
                synchronized (ttsLock) {
                    if (status != TextToSpeech.SUCCESS || tts == null) {
                        ttsFailed = true; pendingSpeech = null;
                        Log.w(TAG, "TTS init failed, status=" + status);
                        return;
                    }
                    int lang = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                    if (lang == TextToSpeech.LANG_MISSING_DATA
                            || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                        ttsFailed = true; pendingSpeech = null;
                        Log.w(TAG, "TTS Chinese voice unavailable, lang=" + lang);
                        return;
                    }
                    boolean female = selectChineseFemaleVoiceLocked();
                    tts.setPitch(female ? 1.2f : 1.3f);
                    tts.setSpeechRate(0.95f);
                    ttsReady = true;
                    String pending = pendingSpeech; pendingSpeech = null;
                    if (pending != null && !speakLocked(pending)) {
                        // That JS call already returned, so it cannot fall
                        // back for this line; latch the failure so later
                        // calls throw and the page uses pre-recorded audio.
                        // Do not throw here: this is the init callback.
                        ttsFailed = true;
                        Log.w(TAG, "TTS pending speech failed");
                    }
                }
            });
        } catch (Exception e) {
            synchronized (ttsLock) { ttsFailed = true; pendingSpeech = null; }
            Log.w(TAG, "TTS create failed", e);
        }
    }

    // Caller must hold ttsLock and tts must be non-null.
    private boolean selectChineseFemaleVoiceLocked() {
        String[] femaleHints = {
            "female", "woman", "girl", "xiaoyan", "xiaomei", "xiaoxiao",
            "xiaoyu", "tingting", "meijia", "yating", "huihui", "yaoyao",
            "lili", "nana"
        };
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices == null) return false;
            for (Voice voice : voices) {
                if (voice == null || voice.getLocale() == null) continue;
                if (voice.isNetworkConnectionRequired()) continue; // must work offline
                if (!"zh".equalsIgnoreCase(voice.getLocale().getLanguage())) continue;
                String name = voice.getName() != null
                    ? voice.getName().toLowerCase(Locale.ROOT) : "";
                for (String hint : femaleHints) {
                    if (name.contains(hint)) {
                        if (tts.setVoice(voice) == TextToSpeech.SUCCESS) return true;
                        break;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "TTS voice selection failed", e);
        }
        return false;
    }

    // Caller must hold ttsLock. Returns true only if the engine accepted
    // the utterance (TextToSpeech.SUCCESS and no exception).
    private boolean speakLocked(String text) {
        if (tts == null) return false;
        try {
            return tts.speak(text, TextToSpeech.QUEUE_FLUSH, null,
                "magic-native-speak") == TextToSpeech.SUCCESS;
        } catch (Exception e) {
            Log.w(TAG, "TTS speak failed", e);
            return false;
        }
    }

    private void speakNative(String text) {
        if (text == null) return;
        String clean = text.trim();
        if (clean.isEmpty()) return;
        if (clean.length() > 500) clean = clean.substring(0, 500);
        synchronized (ttsLock) {
            // Definite failure (init failed, no Chinese voice, or onDestroy
            // already shut TTS down): throw so the page catches it and falls
            // back to pre-recorded audio instead of staying silent. While
            // TTS is still initializing, cache the latest line and replay
            // it once ready (see initTts) -- do not throw then.
            if (ttsFailed) throw new RuntimeException("TTS unavailable");
            if (!ttsReady || tts == null) { pendingSpeech = clean; return; }
            if (!speakLocked(clean)) {
                // Engine died after becoming ready: latch the failure and
                // throw so this very line falls back to pre-recorded audio
                // in JS, and later calls take the ttsFailed branch above.
                ttsFailed = true;
                throw new RuntimeException("TTS unavailable");
            }
        }
    }

    private void stopSpeakingNative() {
        synchronized (ttsLock) {
            pendingSpeech = null;
            if (tts != null && ttsReady) {
                try { tts.stop(); } catch (Exception ignored) {}
            }
        }
    }

    // ---- Microphone permission for getUserMedia ----
    private boolean hasRecordPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED;
    }

    private void handleWebPermissionRequest(PermissionRequest request) {
        boolean wantsAudio = false;
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) wantsAudio = true;
        }
        if (!wantsAudio) { request.deny(); return; }
        if (hasRecordPermission()) {
            request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            return;
        }
        if (pendingWebPermission != null) pendingWebPermission.deny();
        pendingWebPermission = request;
        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_WEB_AUDIO);
    }

    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean granted = grantResults.length > 0
            && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == REQ_WEB_AUDIO) {
            PermissionRequest pending = pendingWebPermission;
            pendingWebPermission = null;
            if (pending != null) {
                if (granted) pending.grant(
                    new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                else pending.deny();
            }
        } else if (requestCode == REQ_NATIVE_RECORD) {
            boolean pending = pendingNativeRecording;
            pendingNativeRecording = false;
            if (pending) {
                if (granted) startRecordingInternal();
                else notifyRecordingError("没有麦克风权限，无法录音，请允许使用麦克风");
            }
        }
    }

    // ---- Native recording bridge (fallback if getUserMedia fails) ----
    // All recorder state is only touched on the UI thread.
    private void startRecordingInternal() {
        if (recording) { Log.w(TAG, "startRecording ignored: already recording"); return; }
        if (!hasRecordPermission()) {
            if (!pendingNativeRecording) {
                pendingNativeRecording = true;
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},
                    REQ_NATIVE_RECORD);
            }
            return;
        }
        File file = new File(getCacheDir(),
            "magic-recording-" + System.currentTimeMillis() + ".m4a");
        MediaRecorder rec = null;
        try {
            rec = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
            rec.setAudioSource(MediaRecorder.AudioSource.MIC);
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            rec.setAudioEncodingBitRate(64000);
            rec.setAudioSamplingRate(44100);
            rec.setMaxDuration(MAX_RECORD_MS);
            rec.setOutputFile(file.getAbsolutePath());
            rec.setOnInfoListener((mr, what, extra) -> {
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    runOnUiThread(() -> stopRecordingInternal());
                }
            });
            rec.prepare();
            rec.start();
            recorder = rec;
            recordingFile = file;
            recording = true;
            mainHandler.removeCallbacks(autoStopRunnable);
            mainHandler.postDelayed(autoStopRunnable, MAX_RECORD_MS);
            mainHandler.removeCallbacks(recordingLevelRunnable);
            mainHandler.postDelayed(recordingLevelRunnable, 100);
        } catch (Exception e) {
            mainHandler.removeCallbacks(recordingLevelRunnable);
            Log.w(TAG, "startRecording failed", e);
            if (rec != null) { try { rec.release(); } catch (Exception ignored) {} }
            if (file.exists()) file.delete();
            recorder = null; recordingFile = null; recording = false;
            notifyRecordingError("录音启动失败，请再试一次");
        }
    }

    private void stopRecordingInternal() {
        // Stop pressed while the permission dialog was up: cancel the
        // pending start so granting later does not begin recording.
        if (pendingNativeRecording && !recording) { pendingNativeRecording = false; return; }
        if (!recording || recorder == null) {
            recording = false;
            mainHandler.removeCallbacks(recordingLevelRunnable);
            return;
        }
        mainHandler.removeCallbacks(autoStopRunnable);
        mainHandler.removeCallbacks(recordingLevelRunnable);
        MediaRecorder rec = recorder;
        File file = recordingFile;
        recorder = null; recordingFile = null; recording = false;
        boolean ok = true;
        try { rec.stop(); } catch (RuntimeException e) {
            ok = false; Log.w(TAG, "stopRecording: no valid data", e);
        }
        try { rec.release(); } catch (Exception ignored) {}
        if (!ok || file == null || !file.exists() || file.length() == 0) {
            if (file != null && file.exists()) file.delete();
            notifyRecordingError("录音太短啦，请再说一次");
            return;
        }
        final File doneFile = file;
        new Thread(() -> {
            try {
                byte[] bytes = readAllBytes(doneFile);
                if (bytes.length == 0) throw new Exception("empty recording");
                String dataUrl = "data:audio/mp4;base64,"
                    + Base64.encodeToString(bytes, Base64.NO_WRAP);
                String js = "window.onMagicNativeRecording&&window.onMagicNativeRecording("
                    + JSONObject.quote(dataUrl) + ");";
                runOnUiThread(() -> {
                    if (webView != null && !isFinishing()) {
                        webView.evaluateJavascript(js, null);
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "recording read/encode failed", e);
                notifyRecordingError("录音读取失败，请再试一次");
            } finally {
                if (doneFile.exists()) doneFile.delete();
            }
        }).start();
    }

    private byte[] readAllBytes(File file) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private void notifyRecordingError(String message) {
        String js = "window.onMagicNativeRecordingError&&window.onMagicNativeRecordingError("
            + JSONObject.quote(message) + ");";
        runOnUiThread(() -> {
            if (webView != null && !isFinishing()) {
                webView.evaluateJavascript(js, null);
            }
        });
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
    @Override protected void onDestroy() {
        mainHandler.removeCallbacks(autoStopRunnable);
        mainHandler.removeCallbacks(recordingLevelRunnable);
        pendingNativeRecording = false;
        if (recorder != null) {
            try { recorder.stop(); } catch (Exception ignored) {}
            try { recorder.release(); } catch (Exception ignored) {}
            recorder = null;
        }
        recording = false;
        if (recordingFile != null) {
            if (recordingFile.exists()) recordingFile.delete();
            recordingFile = null;
        }
        synchronized (ttsLock) {
            pendingSpeech = null;
            ttsReady = false;
            ttsFailed = true;
            if (tts != null) {
                try { tts.stop(); } catch (Exception ignored) {}
                try { tts.shutdown(); } catch (Exception ignored) {}
                tts = null;
            }
        }
        if (webView != null) {
            webView.removeJavascriptInterface("MagicNative");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
