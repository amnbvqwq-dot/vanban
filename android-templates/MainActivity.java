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
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int FILE_CHOOSER_REQUEST_CODE = 1001;
    private static final String APP_HOST = "appassets.local";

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
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        setLegacyFileAccess(settings);

        // Nhường thao tác thu phóng 2 ngón tay cho giao diện web
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (url != null && APP_HOST.equals(url.getHost())) {
                    String path = url.getPath();
                    if (path == null || path.isEmpty() || "/".equals(path) || "/index.html".equals(path)) {
                        try {
                            return new WebResourceResponse(
                                    "text/html",
                                    "UTF-8",
                                    getAssets().open("index.html")
                            );
                        } catch (Exception e) {
                            return null;
                        }
                    }
                    return new WebResourceResponse(
                            "text/plain",
                            "UTF-8",
                            new ByteArrayInputStream(new byte[0])
                    );
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectNativeHooks();
                webView.postDelayed(() -> {
                    webAppReady = true;
                    dispatchPendingToWeb();
                }, 500);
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

                // Mở toàn bộ tệp (*/*) để tránh lỗi Samsung/Android làm mờ file .xlsx, .xls, .pdf
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");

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

        // Tải qua miền HTTPS ảo để không bị chặn Worker/Blob/PDF.js
        webView.loadUrl("https://" + APP_HOST + "/index.html");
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
                    byte[] rawData = bos.toByteArray();
                    String[] resolved = resolveFileInfo(rawData, fileName, mimeType);

                    pendingBase64 = Base64.encodeToString(rawData, Base64.NO_WRAP);
                    pendingFileName = resolved[0];
                    pendingMimeType = resolved[1];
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

    private String[] resolveFileInfo(byte[] data, String fileName, String mimeType) {
        String lowerName = fileName != null ? fileName.toLowerCase() : "";
        String lowerMime = mimeType != null ? mimeType.toLowerCase() : "";

        boolean hasKnownExt = lowerName.endsWith(".pdf")
                || lowerName.endsWith(".xlsx")
                || lowerName.endsWith(".xls")
                || lowerName.endsWith(".csv")
                || lowerName.endsWith(".docx")
                || lowerName.endsWith(".doc");

        if (hasKnownExt) {
            return new String[]{fileName, mimeType};
        }

        String ext = "";
        String resolvedMime = mimeType;

        if (data != null && data.length >= 4) {
            // Nhận diện PDF (%PDF)
            if (data[0] == 0x25 && data[1] == 0x50 && data[2] == 0x44 && data[3] == 0x46) {
                ext = ".pdf";
                resolvedMime = "application/pdf";
            }
            // Nhận diện ZIP (.xlsx / .docx)
            else if (data[0] == 0x50 && data[1] == 0x4B && data[2] == 0x03 && data[3] == 0x04) {
                String head = new String(data, 0, Math.min(data.length, 32768), StandardCharsets.ISO_8859_1);
                String tail = data.length > 32768
                        ? new String(data, Math.max(0, data.length - 16384), Math.min(data.length, 16384), StandardCharsets.ISO_8859_1)
                        : "";
                if (lowerMime.contains("sheet") || lowerMime.contains("excel") || head.contains("xl/") || tail.contains("xl/")) {
                    ext = ".xlsx";
                    resolvedMime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
                } else if (lowerMime.contains("word") || head.contains("word/") || tail.contains("word/")) {
                    ext = ".docx";
                    resolvedMime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
                }
            }
            // Nhận diện OLE2 (.xls / .doc)
            else if ((data[0] & 0xFF) == 0xD0 && (data[1] & 0xFF) == 0xCF
                    && (data[2] & 0xFF) == 0x11 && (data[3] & 0xFF) == 0xE0) {
                if (lowerMime.contains("excel") || lowerMime.contains("sheet")) {
                    ext = ".xls";
                    resolvedMime = "application/vnd.ms-excel";
                } else {
                    ext = ".doc";
                    resolvedMime = "application/msword";
                }
            }
        }

        if (ext.isEmpty()) {
            if (lowerMime.contains("pdf")) ext = ".pdf";
            else if (lowerMime.contains("spreadsheet")) ext = ".xlsx";
            else if (lowerMime.contains("excel")) ext = ".xls";
            else if (lowerMime.contains("csv")) ext = ".csv";
            else if (lowerMime.contains("wordprocessingml")) ext = ".docx";
            else if (lowerMime.contains("msword")) ext = ".doc";
        }

        String baseName = (fileName != null && !fileName.isEmpty()) ? fileName : "TaiLieu";
        return new String[]{baseName + ext, resolvedMime};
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
                    + "} else if(window.AndroidBridge){"
                    + "  window.AndroidBridge.showToast('Chưa cập nhật www/index.html lên bản mới nhất có Excel & PDF');"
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
        String js = "(function(){"
                + "if(window.__androidHooksInstalled) return;"
                + "window.__androidHooksInstalled = true;"
                // 1. Vá lỗi PDF.js Worker khác nguồn trên Android WebView bằng Blob URL cùng nguồn
                + "function patchPdfWorker(){"
                + "  if(window.pdfjsLib && window.pdfjsLib.GlobalWorkerOptions){"
                + "    var src = window.pdfjsLib.GlobalWorkerOptions.workerSrc;"
                + "    if(src && src.indexOf('http') === 0 && !window.__pdfWorkerPatched){"
                + "      window.__pdfWorkerPatched = true;"
                + "      fetch(src).then(function(r){ return r.text(); }).then(function(code){"
                + "        var blob = new Blob([code], {type:'application/javascript'});"
                + "        window.pdfjsLib.GlobalWorkerOptions.workerSrc = URL.createObjectURL(blob);"
                + "      }).catch(function(){ window.pdfjsLib.GlobalWorkerOptions.workerSrc = ''; });"
                + "    }"
                + "  }"
                + "}"
                + "patchPdfWorker();"
                + "setTimeout(patchPdfWorker, 1200);"
                // 2. Hiện lỗi JS trực tiếp lên màn hình để dễ xử lý
                + "window.addEventListener('error', function(e){"
                + "  if(window.AndroidBridge && e && e.message){ window.AndroidBridge.showToast('Lỗi: ' + e.message); }"
                + "});"
                // 3. Bắt tải file blob:/data: lưu vào Downloads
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
        public void showToast(String msg) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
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
