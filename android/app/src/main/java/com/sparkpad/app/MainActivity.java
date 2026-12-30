package com.sparkpad.app;

import android.app.Activity;
import android.content.res.AssetManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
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
import java.util.HashMap;
import java.util.Map;

public class MainActivity extends Activity {
    private static final String BASE_HOST = "lenovo1111.github.io";
    private static final String BASE_PREFIX = "/spark-pad/";
    private static final String HOME_URL = "https://lenovo1111.github.io/spark-pad/";

    private WebView webView;
    private File hotCacheDir;
    private long lastBackPress = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        hotCacheDir = new File(getFilesDir(), "hotcache");
        if (!hotCacheDir.exists()) {
            hotCacheDir.mkdirs();
        }

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#f6f7f2"));
        setContentView(webView);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + " SparkPadAPK/1.0");

        webView.setWebChromeClient(new WebChromeClient());
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) {
                    return null;
                }
                if (!BASE_HOST.equalsIgnoreCase(uri.getHost())) {
                    return null;
                }
                String path = uri.getPath();
                if (path == null || !path.startsWith(BASE_PREFIX)) {
                    return null;
                }
                String rel = path.substring(BASE_PREFIX.length());
                if (rel.isEmpty() || rel.endsWith("/")) {
                    rel = rel + "index.html";
                }
                // Prevent path traversal
                if (rel.contains("..")) {
                    return null;
                }

                // 1. Offline-first MP3 audio directly from bundled APK assets (supports Range requests)
                if (rel.endsWith(".mp3") && rel.startsWith("audio/")) {
                    WebResourceResponse bundled = serveAssetWithRange(rel, "audio/mpeg", request.getRequestHeaders());
                    if (bundled != null) {
                        return bundled;
                    }
                    // If a future cloud update adds a brand-new MP3 not bundled in this APK, fall back online
                    return null;
                }

                // 2. Bundled PNG icons
                if (rel.endsWith(".png") && rel.startsWith("icons/")) {
                    WebResourceResponse bundled = serveAsset(rel, "image/png");
                    if (bundled != null) {
                        return bundled;
                    }
                    return null;
                }

                // 3. Hot-updatable code files: network-first -> persist to hotcache -> offline hotcache -> APK asset fallback
                if (rel.equals("index.html") || rel.equals("audio/manifest.js") || rel.equals("manifest.webmanifest") || rel.endsWith(".js") || rel.endsWith(".html")) {
                    if (rel.equals("sw.js")) {
                        // Skip SW inside native APK shell
                        return new WebResourceResponse("application/javascript", "UTF-8", new ByteArrayInputStream(new byte[0]));
                    }
                    String mime = guessMime(rel);
                    byte[] fresh = fetchOnline(uri.toString());
                    if (fresh != null && fresh.length > 0) {
                        writeHotCache(rel, fresh);
                        Map<String, String> headers = new HashMap<>();
                        headers.put("Cache-Control", "no-store");
                        return new WebResourceResponse(mime, "UTF-8", 200, "OK", headers, new ByteArrayInputStream(fresh));
                    }
                    byte[] cached = readHotCache(rel);
                    if (cached != null && cached.length > 0) {
                        return new WebResourceResponse(mime, "UTF-8", new ByteArrayInputStream(cached));
                    }
                    WebResourceResponse bundled = serveAsset(rel, mime);
                    if (bundled != null) {
                        return bundled;
                    }
                }
                return null;
            }
        });

        webView.loadUrl(HOME_URL);
    }

    private String guessMime(String rel) {
        if (rel.endsWith(".html")) return "text/html";
        if (rel.endsWith(".js")) return "application/javascript";
        if (rel.endsWith(".webmanifest")) return "application/manifest+json";
        if (rel.endsWith(".json")) return "application/json";
        if (rel.endsWith(".css")) return "text/css";
        if (rel.endsWith(".png")) return "image/png";
        if (rel.endsWith(".mp3")) return "audio/mpeg";
        return "application/octet-stream";
    }

    private WebResourceResponse serveAsset(String rel, String mime) {
        try {
            AssetManager am = getAssets();
            InputStream is = am.open("www/" + rel);
            return new WebResourceResponse(mime, "UTF-8", is);
        } catch (IOException e) {
            return null;
        }
    }

    private WebResourceResponse serveAssetWithRange(String rel, String mime, Map<String, String> reqHeaders) {
        try {
            byte[] data = readAssetBytes("www/" + rel);
            if (data == null) return null;
            int total = data.length;
            String range = null;
            if (reqHeaders != null) {
                for (Map.Entry<String, String> entry : reqHeaders.entrySet()) {
                    if ("Range".equalsIgnoreCase(entry.getKey())) {
                        range = entry.getValue();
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
            while ((n = is.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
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
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(5000);
            conn.setUseCaches(false);
            conn.setRequestProperty("Cache-Control", "no-cache");
            int code = conn.getResponseCode();
            if (code != 200) return null;
            try (InputStream is = conn.getInputStream();
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                }
                return bos.toByteArray();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private File cacheFileFor(String rel) {
        String safe = rel.replace('/', '_');
        return new File(hotCacheDir, safe);
    }

    private void writeHotCache(String rel, byte[] data) {
        File f = cacheFileFor(rel);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
        } catch (IOException ignored) {}
    }

    private byte[] readHotCache(String rel) {
        File f = cacheFileFor(rel);
        if (!f.exists()) return null;
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public void onBackPressed() {
        long now = System.currentTimeMillis();
        if (now - lastBackPress < 1800) {
            super.onBackPressed();
        } else {
            lastBackPress = now;
            Toast.makeText(this, "再按一次返回退出星火特训", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) webView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
