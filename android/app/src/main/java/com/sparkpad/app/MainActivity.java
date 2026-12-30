package com.sparkpad.app;

import android.app.Activity;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    private static final String BASE_HOST = "lenovo1111.github.io";
    private static final String BASE_PREFIX = "/spark-pad/";
    private static final String HOME_URL = "https://lenovo1111.github.io/spark-pad/";
    private static final String VALID_HTML_MARKER = "<!-- SPARKPAD_VALID_HTML -->";
    private static final String APP_VERSION = "v1.1.0";

    private WebView webView;
    private File hotCacheDir;
    private long lastBackPress = 0;
    private final AtomicBoolean updating = new AtomicBoolean(false);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        hotCacheDir = new File(getFilesDir(), "hotcache");
        if (!hotCacheDir.exists()) {
            hotCacheDir.mkdirs();
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#f6f7f2"));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#f6f7f2"));
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + " SparkPadAPK/1.1");

        webView.addJavascriptInterface(new SparkBridge(), "SparkNative");
        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) return null;
                if (!BASE_HOST.equalsIgnoreCase(uri.getHost())) return null;

                String path = uri.getPath();
                if (path == null || !path.startsWith(BASE_PREFIX)) return null;
                String rel = path.substring(BASE_PREFIX.length());
                if (rel.isEmpty() || rel.endsWith("/")) rel = rel + "index.html";
                if (rel.contains("..")) return null;

                // NEVER do blocking network calls inside shouldInterceptRequest (prevents white screen!)
                if (rel.equals("sw.js")) {
                    return okResponse("application/javascript", "UTF-8", new byte[0]);
                }

                if (rel.endsWith(".mp3") && rel.startsWith("audio/")) {
                    WebResourceResponse bundled = serveAssetWithRange("www/" + rel, "audio/mpeg", request.getRequestHeaders());
                    if (bundled != null) return bundled;
                    return null;
                }

                if (rel.equals("index.html") || rel.equals("audio/manifest.js") || rel.equals("manifest.webmanifest")) {
                    byte[] cached = readValidHotCache(rel);
                    if (cached != null) {
                        return okResponse(guessMime(rel), "UTF-8", cached);
                    }
                    byte[] bundled = readAssetBytes("www/" + rel);
                    if (bundled != null) {
                        return okResponse(guessMime(rel), "UTF-8", bundled);
                    }
                }

                if (rel.startsWith("icons/") && rel.endsWith(".png")) {
                    byte[] bundled = readAssetBytes("www/" + rel);
                    if (bundled != null) {
                        return okResponse("image/png", null, bundled);
                    }
                }

                return null;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                // Silently check for cloud updates in background without blocking first render
                checkUpdateAsync(false);
            }
        });

        webView.loadUrl(HOME_URL);
    }

    private class SparkBridge {
        @JavascriptInterface
        public String getAppVersion() {
            return APP_VERSION;
        }

        @JavascriptInterface
        public void checkUpdateNow() {
            checkUpdateAsync(true);
        }
    }

    private void checkUpdateAsync(final boolean notifyIfSame) {
        if (!updating.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                byte[] remoteHtml = fetchOnline(HOME_URL + "index.html");
                if (remoteHtml == null || remoteHtml.length < 5000) {
                    if (notifyIfSame) toastOnUi("当前网络暂未连上更新服务器，继续使用本地版");
                    return;
                }
                String htmlStr = new String(remoteHtml, StandardCharsets.UTF_8);
                if (!htmlStr.contains(VALID_HTML_MARKER)) {
                    return;
                }
                byte[] currentHtml = readValidHotCache("index.html");
                if (currentHtml == null) currentHtml = readAssetBytes("www/index.html");
                if (currentHtml != null && htmlStr.equals(new String(currentHtml, StandardCharsets.UTF_8))) {
                    if (notifyIfSame) toastOnUi("已是最新版本（" + APP_VERSION + "）");
                    return;
                }

                // Atomic write index.html
                writeAtomic(new File(hotCacheDir, "index.html"), remoteHtml);

                // Also try refreshing audio/manifest.js if valid
                byte[] remoteManifest = fetchOnline(HOME_URL + "audio/manifest.js");
                if (remoteManifest != null && new String(remoteManifest, StandardCharsets.UTF_8).contains("AUDIO_MANIFEST")) {
                    writeAtomic(new File(hotCacheDir, "audio_manifest.js"), remoteManifest);
                }

                runOnUiThread(() -> {
                    if (webView != null) {
                        webView.evaluateJavascript("if(window.__onSparkUpdateReady) window.__onSparkUpdateReady();", null);
                    }
                });
            } catch (Exception ignored) {
            } finally {
                updating.set(false);
            }
        }).start();
    }

    private void toastOnUi(final String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
    }

    private WebResourceResponse okResponse(String mime, String encoding, byte[] data) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        headers.put("Content-Length", String.valueOf(data.length));
        return new WebResourceResponse(mime, encoding, 200, "OK", headers, new ByteArrayInputStream(data));
    }

    private String guessMime(String rel) {
        if (rel.endsWith(".html")) return "text/html";
        if (rel.endsWith(".js")) return "application/javascript";
        if (rel.endsWith(".webmanifest")) return "application/manifest+json";
        if (rel.endsWith(".json")) return "application/json";
        if (rel.endsWith(".png")) return "image/png";
        if (rel.endsWith(".mp3")) return "audio/mpeg";
        return "application/octet-stream";
    }

    private WebResourceResponse serveAssetWithRange(String assetPath, String mime, Map<String, String> reqHeaders) {
        try {
            byte[] data = readAssetBytes(assetPath);
            if (data == null) return null;
            int total = data.length;
            String range = null;
            if (reqHeaders != null) {
                for (Map.Entry<String, String> e : reqHeaders.entrySet()) {
                    if ("Range".equalsIgnoreCase(e.getKey())) {
                        range = e.getValue();
                        break;
                    }
                }
            }
            Map<String, String> headers = new HashMap<>();
            headers.put("Accept-Ranges", "bytes");
            if (range != null && range.startsWith("bytes=")) {
                String spec = range.substring(6).split(",")[0].trim();
                String[] parts = spec.split("-");
                int start = parts[0].isEmpty() ? 0 : Integer.parseInt(parts[0]);
                int end = (parts.length > 1 && !parts[1].isEmpty()) ? Integer.parseInt(parts[1]) : (total - 1);
                if (start < 0) start = 0;
                if (end >= total) end = total - 1;
                if (start > end) start = 0;
                int len = end - start + 1;
                headers.put("Content-Range", "bytes " + start + "-" + end + "/" + total);
                headers.put("Content-Length", String.valueOf(len));
                return new WebResourceResponse(mime, null, 206, "Partial Content", headers, new ByteArrayInputStream(data, start, len));
            }
            headers.put("Content-Length", String.valueOf(total));
            return new WebResourceResponse(mime, null, 200, "OK", headers, new ByteArrayInputStream(data));
        } catch (Exception e) {
            return null;
        }
    }

    private byte[] readAssetBytes(String assetPath) {
        try (InputStream is = getAssets().open(assetPath);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private byte[] fetchOnline(String urlStr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(5000);
            conn.setUseCaches(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            if (conn.getResponseCode() != 200) return null;
            try (InputStream is = conn.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
                return bos.toByteArray();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private File cacheFile(String rel) {
        return new File(hotCacheDir, rel.replace('/', '_'));
    }

    private byte[] readValidHotCache(String rel) {
        File f = cacheFile(rel);
        if (!f.exists() || f.length() == 0) return null;
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) bos.write(buf, 0, n);
            byte[] data = bos.toByteArray();
            if (rel.equals("index.html")) {
                if (!new String(data, StandardCharsets.UTF_8).contains(VALID_HTML_MARKER)) {
                    f.delete();
                    return null;
                }
            }
            if (rel.equals("audio/manifest.js")) {
                if (!new String(data, StandardCharsets.UTF_8).contains("AUDIO_MANIFEST")) {
                    f.delete();
                    return null;
                }
            }
            return data;
        } catch (IOException e) {
            return null;
        }
    }

    private void writeAtomic(File target, byte[] data) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.flush();
        }
        if (target.exists()) target.delete();
        tmp.renameTo(target);
    }

    @Override
    public void onBackPressed() {
        long now = System.currentTimeMillis();
        if (now - lastBackPress < 1800) super.onBackPressed();
        else {
            lastBackPress = now;
            Toast.makeText(this, "再按一次返回退出星火特训", Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onPause() { super.onPause(); if (webView != null) webView.onPause(); }
    @Override protected void onResume() { super.onResume(); if (webView != null) webView.onResume(); }
    @Override protected void onDestroy() { if (webView != null) webView.destroy(); super.onDestroy(); }
}
