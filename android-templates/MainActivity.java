package com.officesuite.vn;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int FILE_CHOOSER_REQUEST_CODE = 1001;

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private volatile boolean webAppReady = false;
    private volatile String pendingBase64 = null;
    private volatile String pendingFileName = null;
    private volatile String pendingMimeType = null;
    private volatile String pendingUrl = null;
    private long lastBackPressed = 0;

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        window.setStatusBarColor(0xFF2B579A);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        setLegacyFileAccess(settings);

        // Tắt zoom mặc định của WebView để ưu tiên cảm ứng 2 ngón tay trong web app
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectNativeHooks();
                // Dự phòng nếu trang không chủ động gọi onWebAppReady()
                webView.postDelayed(() -> {
                    webAppReady = true;
                    dispatchPendingToWeb();
                }, 400);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams fileChooserParams
            ) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;

                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                String[] mimeTypes = new String[]{
                        "application/pdf",
                        "application/msword",
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "application/vnd.ms-excel",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "text/csv",
                        "text/comma-separated-values",
                        "application/octet-stream"
                };
                intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);

                try {
                    startActivityForResult(
                            Intent.createChooser(intent, "Chọn tệp Word, Excel hoặc PDF"),
                            FILE_CHOOSER_REQUEST_CODE
                    );
                } catch (Exception e) {
                    filePathCallback = null;
                    Toast.makeText(MainActivity.this, "Không mở được trình chọn tệp", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }
        });

        webView.loadUrl("file:///android_asset/index.html");
        handleIntent(getIntent());
    }

    @SuppressWarnings("deprecation")
    private void setLegacyFileAccess(WebSettings settings) {
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @SuppressWarnings("deprecation")
    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();

        if (Intent.ACTION_VIEW.equals(action)) {
            Uri uri = intent.getData();
            if (uri != null) {
                processIncomingUri(uri, intent.getType());
            }
        } else if (Intent.ACTION_SEND.equals(action)) {
            Uri streamUri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (streamUri != null) {
                processIncomingUri(streamUri, intent.getType());
            } else {
                String sharedText = intent.getStringExtra(Intent.EXTRA_TEXT);
                if (sharedText != null && (sharedText.contains("http://") || sharedText.contains("https://"))) {
                    String extracted = extractFirstUrl(sharedText);
                    if (extracted != null) {
                        pendingUrl = extracted;
                        pendingBase64 = null;
                        if (webAppReady) dispatchPendingToWeb();
                    }
                }
            }
        }
    }

    private String extractFirstUrl(String text) {
        for (String token : text.split("\\s+")) {
            if (token.startsWith("http://") || token.startsWith("https://")) {
                return token.trim();
            }
        }
        return null;
    }

    private void processIncomingUri(Uri uri, String intentMime) {
        String scheme = uri.getScheme();
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
            pendingUrl = uri.toString();
            pendingBase64 = null;
            if (webAppReady) dispatchPendingToWeb();
            return;
        }

        executor.execute(() -> {
            try {
                ContentResolver resolver = getContentResolver();
                String fileName = queryFileName(resolver, uri);
                String mimeType = resolver.getType(uri);
                if (mimeType == null || mimeType.isEmpty()) {
                    mimeType = (intentMime != null) ? intentMime : "application/octet-stream";
                }

                try (InputStream is = resolver.openInputStream(uri);
                     ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                    if (is == null) return;
                    byte[] buffer = new byte[16384];
                    int bytesRead;
                    while ((bytesRead = is.read(buffer)) != -1) {
                        bos.write(buffer, 0, bytesRead);
                    }
                    String base64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                    pendingBase64 = base64;
                    pendingFileName = fileName;
                    pendingMimeType = mimeType;
                    pendingUrl = null;

                    runOnUiThread(() -> {
                        if (webAppReady) dispatchPendingToWeb();
                    });
                }
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(
                        MainActivity.this,
                        "Không đọc được tệp: " + e.getMessage(),
                        Toast.LENGTH_LONG
                ).show());
            }
        });
    }

    private String queryFileName(ContentResolver resolver, Uri uri) {
        String result = null;
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = resolver.query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) result = cursor.getString(idx);
                }
            } catch (Exception ignored) {
            }
        }
        if (result == null || result.isEmpty()) {
            String path = uri.getPath();
            if (path != null) {
                int cut = path.lastIndexOf('/');
                result = (cut != -1) ? path.substring(cut + 1) : path;
            }
        }
        return (result != null && !result.isEmpty()) ? result : "TaiLieu";
    }

    private void dispatchPendingToWeb() {
        if (pendingBase64 != null) {
            String js = "(function(){"
                    + "if(window.AndroidBridge && typeof window.openFileFromAndroid==='function'){"
                    + "  var b64 = window.AndroidBridge.consumePendingBase64();"
                    + "  var name = window.AndroidBridge.getPendingFileName();"
                    + "  var mime = window.AndroidBridge.getPendingMimeType();"
                    + "  if(b64){ window.openFileFromAndroid(b64, name, mime); }"
                    + "}"
                    + "})();";
            webView.evaluateJavascript(js, null);
        } else if (pendingUrl != null) {
            String js = "(function(){"
                    + "if(window.AndroidBridge && typeof window.openUrlFromAndroid==='function'){"
                    + "  var u = window.AndroidBridge.consumePendingUrl();"
                    + "  if(u){ window.openUrlFromAndroid(u); }"
                    + "}"
                    + "})();";
            webView.evaluateJavascript(js, null);
        }
    }

    private void injectNativeHooks() {
        // Bắt các lệnh tải file blob:/data: và lệnh in window.print() để xử lý bằng Android Native
        String js = "(function(){"
                + "if(window.__androidHooksInstalled) return;"
                + "window.__androidHooksInstalled = true;"
                + "var origClick = HTMLAnchorElement.prototype.click;"
                + "HTMLAnchorElement.prototype.click = function(){"
                + "  var href = this.getAttribute('href') || '';"
                + "  var dl = this.getAttribute('download');"
                + "  if(dl && (href.startsWith('blob:') || href.startsWith('data:')) && window.AndroidBridge){"
                + "    fetch(href).then(function(r){ return r.blob(); }).then(function(blob){"
                + "      var reader = new FileReader();"
                + "      reader.onloadend = function(){"
                + "        var res = String(reader.result || '');"
                + "        var idx = res.indexOf(',');"
                + "        var b64 = idx >= 0 ? res.slice(idx + 1) : res;"
                + "        window.AndroidBridge.saveBase64File(b64, dl, blob.type || 'application/octet-stream');"
                + "      };"
                + "      reader.readAsDataURL(blob);"
                + "    });"
                + "    return;"
                + "  }"
                + "  return origClick.apply(this, arguments);"
                + "};"
                + "window.print = function(){"
                + "  if(window.AndroidBridge){ window.AndroidBridge.printPage(document.title || 'OfficeSuiteVN'); }"
                + "};"
                + "})();";
        webView.evaluateJavascript(js, null);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == FILE_CHOOSER_REQUEST_CODE) {
            if (filePathCallback != null) {
                Uri[] results = null;
                if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        long now = System.currentTimeMillis();
        if (now - lastBackPressed < 2000) {
            super.onBackPressed();
        } else {
            lastBackPressed = now;
            Toast.makeText(this, "Nhấn Quay lại thêm lần nữa để thoát", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }

    public class AndroidBridge {
        @JavascriptInterface
        public void onWebAppReady() {
            runOnUiThread(() -> {
                webAppReady = true;
                dispatchPendingToWeb();
            });
        }

        @JavascriptInterface
        public String consumePendingBase64() {
            String data = pendingBase64;
            pendingBase64 = null;
            return data;
        }

        @JavascriptInterface
        public String getPendingFileName() {
            return pendingFileName != null ? pendingFileName : "TaiLieu";
        }

        @JavascriptInterface
        public String getPendingMimeType() {
            return pendingMimeType != null ? pendingMimeType : "application/octet-stream";
        }

        @JavascriptInterface
        public String consumePendingUrl() {
            String url = pendingUrl;
            pendingUrl = null;
            return url;
        }

        @JavascriptInterface
        public void saveBase64File(String base64Data, String fileName, String mimeType) {
            executor.execute(() -> {
                try {
                    byte[] bytes = Base64.decode(base64Data, Base64.DEFAULT);
                    String safeName = (fileName == null || fileName.trim().isEmpty())
                            ? "OfficeSuite_Export"
                            : fileName.replaceAll("[\\\\/:*?\"<>|]", "_");

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ContentValues values = new ContentValues();
                        values.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName);
                        values.put(MediaStore.MediaColumns.MIME_TYPE,
                                (mimeType != null && !mimeType.isEmpty()) ? mimeType : "application/octet-stream");
                        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);

                        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                        if (uri != null) {
                            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                                if (os != null) os.write(bytes);
                            }
                        }
                    } else {
                        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        if (!dir.exists()) dir.mkdirs();
                        File outFile = new File(dir, safeName);
                        try (FileOutputStream fos = new FileOutputStream(outFile)) {
                            fos.write(bytes);
                        }
                    }
                    runOnUiThread(() -> Toast.makeText(
                            MainActivity.this,
                            "Đã lưu vào Downloads: " + safeName,
                            Toast.LENGTH_LONG
                    ).show());
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(
                            MainActivity.this,
                            "Lỗi lưu tệp: " + e.getMessage(),
                            Toast.LENGTH_LONG
                    ).show());
                }
            });
        }

        @JavascriptInterface
        public void printPage(String jobName) {
            runOnUiThread(() -> {
                PrintManager printManager = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                if (printManager != null) {
                    String safeJob = (jobName != null && !jobName.isEmpty()) ? jobName : "OfficeSuiteVN";
                    PrintDocumentAdapter adapter = webView.createPrintDocumentAdapter(safeJob);
                    printManager.print(safeJob, adapter, new PrintAttributes.Builder().build());
                }
            });
        }
    }
}
