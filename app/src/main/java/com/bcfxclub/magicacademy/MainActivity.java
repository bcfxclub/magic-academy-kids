package com.bcfxclub.magicacademy;
import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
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
import java.util.Locale;
import java.util.Set;

public class MainActivity extends Activity {
    private static final String TAG = "MagicAcademy";
    private static final int BUNDLED_VERSION = 14;
    private static final int REQ_WEB_AUDIO = 1001;
    private static final int REQ_NATIVE_RECORD = 1002;
    private static final int MAX_RECORD_MS = 60000;
    private static final String ORIGIN = "https://magic.local/";
    // raw first: jsDelivr branch cache can lag hours behind a push, and a
    // stale version.json/index from the CDN must not mask a newer release.
    private static final String[] VERSION_URLS = {
        "https://raw.githubusercontent.com/bcfxclub/magic-academy-kids/main/version.json",
        "https://cdn.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/version.json"
    };
    private static final String[] INDEX_URLS = {
        "https://raw.githubusercontent.com/bcfxclub/magic-academy-kids/main/index.html",
        "https://cdn.jsdelivr.net/gh/bcfxclub/magic-academy-kids@main/index.html"
    };
    private WebView webView;
    private boolean updateDialogShowing = false;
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
    // Version of the downloaded page, or -1 if there is no usable download.
    private int downloadedVersion() {
        try {
            File dl = downloadedIndex();
            File f = new File(webDir(), "version.txt");
            if (!f.exists() || !dl.exists() || dl.length() <= 100000) return -1;
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
            String line = r.readLine(); r.close();
            if (line == null) return -1;
            return Integer.parseInt(line.trim());
        } catch (Exception ignored) { return -1; }
    }
    private int currentVersion() {
        return Math.max(BUNDLED_VERSION, downloadedVersion());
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
        webView.setBackgroundColor(Color.parseColor("#1b1440"));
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
                        remote = Math.max(remote, j.optInt("version", -1));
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
            .setMessage("魔法学院有新内容啦！要现在更新吗？更新大约 9MB，建议连 Wi-Fi。")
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

    // ---- Native bridge exposed to the page as window.MagicNative ----
    // Methods run on a binder thread: TTS calls are thread-safe and guarded
    // by ttsLock; recording work is marshalled to the UI thread.
    private class MagicNativeBridge {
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
