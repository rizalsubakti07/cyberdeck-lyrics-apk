package com.cyberdeck.lyrics;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final int FILE_CHOOSER_REQ = 4001;
    private static final int NOTIF_PERM_REQ = 5001;
    private static final String PREFS_CACHE = "cyberdeck_fast_cache";

    private BackgroundWebView appWebView;
    private WebView ytWebView;
    private LinearLayout ytOverlay;
    private ValueCallback<Uri[]> filePathCallback;

    private final ExecutorService netPool = Executors.newFixedThreadPool(4);
    private final ConcurrentHashMap<String, String> searchCache = new ConcurrentHashMap<>();
    private final AtomicBoolean ytPickedLock = new AtomicBoolean(false);
    private SharedPreferences cachePrefs;

    private volatile boolean bgPlayEnabled = true;
    private volatile boolean isTrackPlaying = false;
    private volatile String currentTrackTitle = "CyberDeck Digital Lyrics";
    private boolean receiverRegistered = false;

    private final Pattern ytIdPattern = Pattern.compile(
            "(?:youtube\\.com/(?:watch\\?(?:[^#]*&)?v=|shorts/|embed/|live/)|youtu\\.be/)([A-Za-z0-9_-]{11})",
            Pattern.CASE_INSENSITIVE
    );

    private class BackgroundWebView extends WebView {
        public BackgroundWebView(Context context) {
            super(context);
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            if (bgPlayEnabled && isTrackPlaying) {
                super.onWindowVisibilityChanged(View.VISIBLE);
            } else {
                super.onWindowVisibilityChanged(visibility);
            }
        }
    }

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();

            if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                if (appWebView != null) {
                    appWebView.post(() -> {
                        if (bgPlayEnabled && isTrackPlaying) {
                            appWebView.onResume();
                            appWebView.resumeTimers();
                        }
                        appWebView.evaluateJavascript(
                                "window.onNativeScreenState && window.onNativeScreenState(false);",
                                null
                        );
                    });
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(act)) {
                if (appWebView != null) {
                    appWebView.post(() -> appWebView.evaluateJavascript(
                            "window.onNativeScreenState && window.onNativeScreenState(true);",
                            null
                    ));
                }
            } else if (MediaPlaybackService.ACTION_STOPPED_FROM_NOTIF.equals(act)) {
                isTrackPlaying = false;
                if (appWebView != null) {
                    appWebView.post(() -> appWebView.evaluateJavascript(
                            "window.onNativeForcePause && window.onNativeForcePause();",
                            null
                    ));
                }
            }
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cachePrefs = getSharedPreferences(PREFS_CACHE, Context.MODE_PRIVATE);

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                        new String[]{"android.permission.POST_NOTIFICATIONS"},
                        NOTIF_PERM_REQ
                );
            }
        }

        registerSystemReceivers();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#05070e"));

        appWebView = new BackgroundWebView(this);
        appWebView.setBackgroundColor(Color.parseColor("#05070e"));
        WebSettings s = appWebView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        appWebView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        appWebView.setWebViewClient(new WebViewClient());
        appWebView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView webView,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params
            ) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                try {
                    Intent intent = params.createIntent();
                    startActivityForResult(intent, FILE_CHOOSER_REQ);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        root.addView(appWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        ytOverlay = new LinearLayout(this);
        ytOverlay.setOrientation(LinearLayout.VERTICAL);
        ytOverlay.setBackgroundColor(Color.parseColor("#05070e"));
        ytOverlay.setVisibility(View.GONE);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setBackgroundColor(Color.parseColor("#0b101d"));
        topBar.setPadding(16, 14, 16, 14);
        topBar.setGravity(Gravity.CENTER_VERTICAL);

        Button btnBack = new Button(this);
        btnBack.setText("◄ KEMBALI");
        btnBack.setTextColor(Color.parseColor("#00f2ff"));
        btnBack.setBackgroundColor(Color.parseColor("#18263d"));
        btnBack.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btnBack.setOnClickListener(v -> closeYouTubeOverlay());

        TextView hint = new TextView(this);
        hint.setText("  KETUK VIDEO LAGU -> LANGSUNG PUTAR");
        hint.setTextColor(Color.parseColor("#ffe830"));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        topBar.addView(btnBack);
        topBar.addView(hint);
        ytOverlay.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ytWebView = new WebView(this);
        WebSettings ys = ytWebView.getSettings();
        ys.setJavaScriptEnabled(true);
        ys.setDomStorageEnabled(true);
        ys.setMediaPlaybackRequiresUserGesture(true);
        ys.setCacheMode(WebSettings.LOAD_DEFAULT);

        ytWebView.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void onPick(String videoId, String titleHint) {
                dispatchYouTubePick(videoId, titleHint);
            }
        }, "CyberYtPick");

        ytWebView.setWebViewClient(new WebViewClient() {
            private boolean checkUrl(String url) {
                if (url == null) return false;
                Matcher m = ytIdPattern.matcher(url);
                if (m.find()) {
                    dispatchYouTubePick(m.group(1), "");
                    return true;
                }
                return false;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return checkUrl(request.getUrl().toString());
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                if (checkUrl(url)) {
                    view.stopLoading();
                    return;
                }
                super.onPageStarted(view, url, favicon);
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                super.doUpdateVisitedHistory(view, url, isReload);
                checkUrl(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (checkUrl(url)) return;
                String hookJs =
                        "(function(){"
                        + "if(window.__cyberHooked) return; window.__cyberHooked = true;"
                        + "var re = /(?:\\/watch\\?(?:[^#]*&)?v=|\\/shorts\\/)([A-Za-z0-9_-]{11})/i;"
                        + "document.addEventListener('click', function(e){"
                        + "  var el = e.target;"
                        + "  while(el && el.tagName !== 'A'){ el = el.parentElement; }"
                        + "  if(!el || !el.getAttribute) return;"
                        + "  var href = el.getAttribute('href') || '';"
                        + "  var m = href.match(re);"
                        + "  if(m && window.CyberYtPick){"
                        + "    e.preventDefault(); e.stopPropagation();"
                        + "    var lbl = (el.getAttribute('aria-label') || el.innerText || '').trim().split('\\n')[0].slice(0,90);"
                        + "    window.CyberYtPick.onPick(m[1], lbl);"
                        + "  }"
                        + "}, true);"
                        + "})();";
                view.evaluateJavascript(hookJs, null);
            }
        });

        ytOverlay.addView(ytWebView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(ytOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);

        String html = readAssetText("index.html");
        appWebView.loadDataWithBaseURL("https://cyberdeck.local/", html, "text/html", "UTF-8", null);
    }

    private void dispatchYouTubePick(String videoId, String titleHint) {
        if (videoId == null || videoId.length() != 11) return;
        if (!ytPickedLock.compareAndSet(false, true)) return;
        String safeTitle = titleHint == null ? "" : titleHint.trim();
        runOnUiThread(() -> {
            closeYouTubeOverlay();
            appWebView.evaluateJavascript(
                    "window.onNativeYouTubePicked && window.onNativeYouTubePicked("
                            + JSONObject.quote(videoId) + ","
                            + JSONObject.quote(safeTitle) + ");",
                    null
            );
        });
    }

    private void registerSystemReceivers() {
        if (receiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(MediaPlaybackService.ACTION_STOPPED_FROM_NOTIF);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(systemReceiver, filter);
            }
            receiverRegistered = true;
        } catch (Exception ignored) {}
    }

    private void updateForegroundService(boolean playing, String title) {
        try {
            Intent svc = new Intent(this, MediaPlaybackService.class);
            if (playing && bgPlayEnabled) {
                svc.setAction(MediaPlaybackService.ACTION_START);
                svc.putExtra(MediaPlaybackService.EXTRA_TITLE, title);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
            } else {
                svc.setAction(MediaPlaybackService.ACTION_STOP);
                startService(svc);
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (bgPlayEnabled && isTrackPlaying && appWebView != null) {
            appWebView.onResume();
            appWebView.resumeTimers();
            updateForegroundService(true, currentTrackTitle);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (bgPlayEnabled && isTrackPlaying && appWebView != null) {
            appWebView.onResume();
            appWebView.resumeTimers();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (appWebView != null) {
            appWebView.onResume();
            appWebView.resumeTimers();
            appWebView.evaluateJavascript(
                    "window.onNativeScreenState && window.onNativeScreenState(true);",
                    null
            );
        }
    }

    @Override
    protected void onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(systemReceiver);
            } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        updateForegroundService(false, "");
        netPool.shutdownNow();
        if (appWebView != null) {
            appWebView.destroy();
        }
        super.onDestroy();
    }

    private void closeYouTubeOverlay() {
        ytOverlay.setVisibility(View.GONE);
        ytWebView.stopLoading();
        ytWebView.loadUrl("about:blank");
    }

    private String readAssetText(String name) {
        try (InputStream is = getAssets().open(name);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            return "<html><body style='background:#05070e;color:#ff4d6d;'>Asset error: "
                    + e.getMessage() + "</body></html>";
        }
    }

    private String httpGet(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36");
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private JSONArray searchYouTubeFast(String query) throws Exception {
        String q = URLEncoder.encode(query.trim(), "UTF-8");
        HttpURLConnection conn = (HttpURLConnection) new URL(
                "https://www.youtube.com/results?search_query=" + q
        ).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5500);
        conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36");
        conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");

        JSONArray items = new JSONArray();
        Set<String> seen = new HashSet<>();
        Pattern p = Pattern.compile(
                "\"videoId\":\"([A-Za-z0-9_-]{11})\".{0,420}?\"title\":\\{\"runs\":\\[\\{\"text\":\"([^\"]+)\""
        );

        StringBuilder buf = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            char[] chunk = new char[16384];
            int n;
            int totalRead = 0;
            while ((n = br.read(chunk)) != -1 && totalRead < 560000) {
                buf.append(chunk, 0, n);
                totalRead += n;

                Matcher m = p.matcher(buf);
                int lastEnd = 0;
                while (m.find() && items.length() < 8) {
                    String id = m.group(1);
                    lastEnd = m.end();
                    if (seen.add(id)) {
                        JSONObject o = new JSONObject();
                        o.put("id", id);
                        o.put("title", m.group(2)
                                .replace("\\u0026", "&")
                                .replace("\\\"", "\"")
                                .replace("\\/", "/"));
                        items.put(o);
                    }
                }
                if (items.length() >= 8) break;
                if (lastEnd > 0) {
                    buf.delete(0, lastEnd);
                } else if (buf.length() > 32768) {
                    buf.delete(0, buf.length() - 8192);
                }
            }
        } finally {
            conn.disconnect();
        }
        return items;
    }

    private String querySyncedLyrics(String title) {
        if (title == null || title.trim().isEmpty()) return "";
        try {
            String clean = title
                    .replaceAll("(?i)[\\(\\[][^\\)\\]]*(official|video|audio|lyric|mv|hd|4k|visualizer|remaster|feat\\.?|ft\\.?)[^\\)\\]]*[\\)\\]]", "")
                    .replaceAll("(?i)\\b(feat\\.?|ft\\.?)\\s+.*$", "")
                    .replaceAll("\\s+", " ")
                    .trim();
            if (clean.isEmpty()) clean = title.trim();
            String q = URLEncoder.encode(clean, "UTF-8");
            String raw = httpGet("https://lrclib.net/api/search?q=" + q, 4500);
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!o.isNull("syncedLyrics") && !o.optString("syncedLyrics").isEmpty()) {
                    return o.optString("syncedLyrics");
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_CHOOSER_REQ) {
            if (filePathCallback != null) {
                Uri[] results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        if (ytOverlay.getVisibility() == View.VISIBLE) {
            if (ytWebView.canGoBack()) {
                ytWebView.goBack();
            } else {
                closeYouTubeOverlay();
            }
            return;
        }
        appWebView.evaluateJavascript("window.onNativeBack && window.onNativeBack();", val -> {
            if (!"true".equals(val)) {
                if (bgPlayEnabled && isTrackPlaying) {
                    moveTaskToBack(true);
                } else {
                    finish();
                }
            }
        });
    }

    private class AndroidBridge {
        @JavascriptInterface
        public void setPlaybackState(boolean playing, String title, boolean allowBackground) {
            bgPlayEnabled = allowBackground;
            isTrackPlaying = playing;
            if (title != null && !title.trim().isEmpty()) {
                currentTrackTitle = title.trim();
            }
            runOnUiThread(() -> updateForegroundService(playing, currentTrackTitle));
        }

        @JavascriptInterface
        public void openYouTube(String query) {
            ytPickedLock.set(false);
            runOnUiThread(() -> {
                String url = "https://m.youtube.com";
                if (query != null && !query.trim().isEmpty()) {
                    try {
                        url = "https://m.youtube.com/results?search_query="
                                + URLEncoder.encode(query.trim(), "UTF-8");
                    } catch (Exception ignored) {}
                }
                ytOverlay.setVisibility(View.VISIBLE);
                ytWebView.loadUrl(url);
            });
        }

        @JavascriptInterface
        public void searchYouTube(String query) {
            String key = query == null ? "" : query.trim().toLowerCase();
            if (key.isEmpty()) return;

            String cached = searchCache.get(key);
            if (cached != null) {
                runOnUiThread(() -> appWebView.evaluateJavascript(
                        "window.onNativeSearchResults && window.onNativeSearchResults("
                                + JSONObject.quote(cached) + ");",
                        null
                ));
                return;
            }

            netPool.execute(() -> {
                String payload = "[]";
                try {
                    JSONArray items = searchYouTubeFast(query);
                    payload = items.toString();
                    if (items.length() > 0) {
                        searchCache.put(key, payload);
                    }
                } catch (Exception ignored) {}

                String finalPayload = payload;
                runOnUiThread(() -> appWebView.evaluateJavascript(
                        "window.onNativeSearchResults && window.onNativeSearchResults("
                                + JSONObject.quote(finalPayload) + ");",
                        null
                ));
            });
        }

        @JavascriptInterface
        public void loadTrackFast(String videoId, String titleHint) {
            if (videoId == null || videoId.isEmpty()) return;

            String cachedTitle = cachePrefs.getString("t_" + videoId, "");
            String cachedLrc = cachePrefs.getString("l_" + videoId, "");
            if (!cachedTitle.isEmpty()) {
                try {
                    JSONObject meta = new JSONObject();
                    meta.put("id", videoId);
                    meta.put("title", cachedTitle);
                    String metaStr = meta.toString();
                    runOnUiThread(() -> {
                        appWebView.evaluateJavascript(
                                "window.onNativeVideoMeta && window.onNativeVideoMeta("
                                        + JSONObject.quote(metaStr) + ");",
                                null
                        );
                        if (!cachedLrc.isEmpty()) {
                            appWebView.evaluateJavascript(
                                    "window.onNativeLyrics && window.onNativeLyrics("
                                            + JSONObject.quote(videoId) + ","
                                            + JSONObject.quote(cachedLrc) + ");",
                                    null
                            );
                        }
                    });
                } catch (Exception ignored) {}
                if (!cachedLrc.isEmpty()) return;
            }

            final boolean hasHint = titleHint != null
                    && !titleHint.trim().isEmpty()
                    && !titleHint.startsWith("Loading")
                    && !titleHint.startsWith("http");

            if (hasHint) {
                netPool.execute(() -> {
                    String lrc = querySyncedLyrics(titleHint);
                    if (!lrc.isEmpty()) {
                        cachePrefs.edit().putString("l_" + videoId, lrc).apply();
                        runOnUiThread(() -> appWebView.evaluateJavascript(
                                "window.onNativeLyrics && window.onNativeLyrics("
                                        + JSONObject.quote(videoId) + ","
                                        + JSONObject.quote(lrc) + ");",
                                null
                        ));
                    }
                });
            }

            netPool.execute(() -> {
                String resolvedTitle = hasHint ? titleHint.trim() : "YouTube Track";
                try {
                    String raw = httpGet(
                            "https://www.youtube.com/oembed?url=https://www.youtube.com/watch?v="
                                    + videoId + "&format=json",
                            3500
                    );
                    JSONObject j = new JSONObject(raw);
                    String ot = j.optString("title", "").trim();
                    if (!ot.isEmpty()) {
                        resolvedTitle = ot;
                    }
                } catch (Exception ignored) {}

                cachePrefs.edit().putString("t_" + videoId, resolvedTitle).apply();
                final String finalTitle = resolvedTitle;

                try {
                    JSONObject meta = new JSONObject();
                    meta.put("id", videoId);
                    meta.put("title", finalTitle);
                    String metaStr = meta.toString();
                    runOnUiThread(() -> appWebView.evaluateJavascript(
                            "window.onNativeVideoMeta && window.onNativeVideoMeta("
                                    + JSONObject.quote(metaStr) + ");",
                            null
                    ));
                } catch (Exception ignored) {}

                if (!hasHint || cachePrefs.getString("l_" + videoId, "").isEmpty()) {
                    String lrc = querySyncedLyrics(finalTitle);
                    if (!lrc.isEmpty()) {
                        cachePrefs.edit().putString("l_" + videoId, lrc).apply();
                        runOnUiThread(() -> appWebView.evaluateJavascript(
                                "window.onNativeLyrics && window.onNativeLyrics("
                                        + JSONObject.quote(videoId) + ","
                                        + JSONObject.quote(lrc) + ");",
                                null
                        ));
                    }
                }
            });
        }

        @JavascriptInterface
        public void fetchLyrics(String trackKey, String title) {
            netPool.execute(() -> {
                String lrc = querySyncedLyrics(title);
                if (!lrc.isEmpty() && trackKey != null && !trackKey.isEmpty()) {
                    cachePrefs.edit().putString("l_" + trackKey, lrc).apply();
                }
                runOnUiThread(() -> appWebView.evaluateJavascript(
                        "window.onNativeLyrics && window.onNativeLyrics("
                                + JSONObject.quote(trackKey == null ? "" : trackKey) + ","
                                + JSONObject.quote(lrc) + ");",
                        null
                ));
            });
        }
    }
}
