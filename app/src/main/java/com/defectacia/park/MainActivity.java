package com.defectacia.park;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class MainActivity extends Activity {
    private static final int XLSX_PICKER_REQUEST = 1001;
    private static final int STORAGE_PERMISSION_REQUEST = 1002;
    private static final String XLSX_MIME_TYPE =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String XLSX_FOLDER_NAME = "Дефектация";
    private WebView webView;
    private final List<WebView> printWebViews = new ArrayList<>();
    private byte[] pendingArchiveData;
    private boolean pendingLatestImport;
    private final ArrayDeque<PendingPdf> pendingPdfs = new ArrayDeque<>();
    private boolean pdfPermissionRequested;
    private boolean pdfSaveInProgress;

    private static final class PendingPdf {
        final String title;
        final String html;
        final String folder;
        final String fileName;

        PendingPdf(String title, String html, String folder, String fileName) {
            this.title = title;
            this.html = html;
            this.folder = folder;
            this.fileName = fileName;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new BlobDownloadInterface(), "AndroidBlob");
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                if (url.startsWith("blob:") || url.startsWith("data:")) {
                    String safeUrl = url.replace("\\", "\\\\").replace("'", "\\'");
                    webView.evaluateJavascript(
                            "(function(){fetch('" + safeUrl + "').then(function(r){return r.arrayBuffer();})"
                            + ".then(function(b){var u=new Uint8Array(b),c='',n=8192;"
                            + "for(var i=0;i<u.length;i+=n)c+=String.fromCharCode.apply(null,u.subarray(i,i+n));"
                            + "AndroidBlob.saveBase64(btoa(c),'Дефектация_парк.xlsx','application/vnd.openxmlformats-officedocument.spreadsheetml.sheet');"
                            + "}).catch(function(e){AndroidBlob.error(String(e));});})()", null);
                    return;
                }
                DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
                request.setMimeType(mimeType);
                request.setNotificationVisibility(
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                request.setDestinationInExternalPublicDir(
                        Environment.DIRECTORY_DOWNLOADS,
                        guessFileName(url, contentDisposition, mimeType));
                ((DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE)).enqueue(request);
            }
        });

        webView.loadUrl("file:///android_asset/index.html");
    }

    private String guessFileName(String url, String contentDisposition, String mimeType) {
        String name = null;
        if (contentDisposition != null) {
            int start = contentDisposition.indexOf("filename=");
            if (start >= 0) {
                name = contentDisposition.substring(start + 9).replace("\"", "").trim();
            }
        }
        if (name == null || name.isEmpty()) {
            Uri uri = Uri.parse(url);
            name = uri.getLastPathSegment();
        }
        if (name == null || name.isEmpty()) {
            String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType);
            name = "download" + (extension == null ? "" : "." + extension);
        }
        return name;
    }

    private final class BlobDownloadInterface {
        @JavascriptInterface
        public void saveBase64(String base64, String fileName, String mimeType) {
            runOnUiThread(() -> saveBlob(Base64.decode(base64, Base64.DEFAULT), fileName, mimeType));
        }

        @JavascriptInterface
        public void error(String message) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    "Не удалось сохранить файл", Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public void openXlsxPicker() {
            runOnUiThread(MainActivity.this::launchXlsxPicker);
        }

        @JavascriptInterface
        public void importLatestXlsx() {
            if (needsLegacyStoragePermission()) {
                runOnUiThread(() -> requestArchiveStoragePermission(null, true));
                return;
            }
            loadLatestXlsx();
        }

        @JavascriptInterface
        public void printPdf(String title, String html) {
            runOnUiThread(() -> startPdfPrint(title, html));
        }

        @JavascriptInterface
        public void savePdf(String title, String html, String folder, String fileName) {
            runOnUiThread(() -> {
                pendingPdfs.add(new PendingPdf(title, html, folder, fileName));
                if (needsLegacyStoragePermission() && !pdfPermissionRequested) {
                    pdfPermissionRequested = true;
                    requestArchiveStoragePermission(null, false);
                }
                saveNextPdf();
            });
        }
    }

    private void saveNextPdf() {
        if (pdfSaveInProgress || pendingPdfs.isEmpty()) return;
        if (needsLegacyStoragePermission()) {
            if (!pdfPermissionRequested) {
                pdfPermissionRequested = true;
                requestArchiveStoragePermission(null, false);
            }
            return;
        }
        pdfSaveInProgress = true;
        startPdfSave(pendingPdfs.remove());
    }

    private void completePdfSave() {
        pdfSaveInProgress = false;
        saveNextPdf();
    }

    private void startPdfSave(PendingPdf request) {
        PdfDestination destination;
        try {
            destination = createPdfDestination(request.folder, request.fileName);
        } catch (Exception e) {
            showPdfError(e);
            completePdfSave();
            return;
        }

        WebView pdfWebView = new WebView(this);
        printWebViews.add(pdfWebView);
        pdfWebView.setWebViewClient(new WebViewClient() {
            private boolean saveStarted;

            @Override
            public void onPageFinished(WebView view, String url) {
                if (saveStarted) return;
                saveStarted = true;
                PrintAttributes attributes = new PrintAttributes.Builder()
                        .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                        .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                        .build();
                PrintDocumentAdapter adapter =
                        view.createPrintDocumentAdapter(request.fileName);
                adapter.onLayout(null, attributes, new CancellationSignal(),
                        new PrintDocumentAdapter.LayoutResultCallback() {
                            @Override
                            public void onLayoutFinished(PrintDocumentInfo info,
                                                         boolean changed) {
                                writePdf(adapter, destination, pdfWebView, request);
                            }

                            @Override
                            public void onLayoutFailed(CharSequence error) {
                                failPdfSave(destination, pdfWebView,
                                        new IllegalStateException(String.valueOf(error)));
                            }

                            @Override
                            public void onLayoutCancelled() {
                                failPdfSave(destination, pdfWebView,
                                        new IllegalStateException("Создание PDF отменено"));
                            }
                        }, null);
            }
        });
        pdfWebView.loadDataWithBaseURL(null, request.html, "text/html", "UTF-8", null);
    }

    private void writePdf(PrintDocumentAdapter adapter, PdfDestination destination,
                          WebView pdfWebView, PendingPdf request) {
        try {
            ParcelFileDescriptor descriptor = destination.file != null
                    ? ParcelFileDescriptor.open(destination.file,
                    ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE
                            | ParcelFileDescriptor.MODE_WRITE_ONLY)
                    : getContentResolver().openFileDescriptor(destination.uri, "w");
            if (descriptor == null) throw new IllegalStateException("Не удалось открыть PDF");
            adapter.onWrite(new PageRange[]{PageRange.ALL_PAGES}, descriptor,
                    new CancellationSignal(), new PrintDocumentAdapter.WriteResultCallback() {
                        @Override
                        public void onWriteFinished(PageRange[] pages) {
                            try {
                                finishPdfDestination(destination);
                                Toast.makeText(MainActivity.this,
                                        "PDF сохранён в Загрузки/Дефектация/Документы/"
                                                + request.folder,
                                        Toast.LENGTH_LONG).show();
                            } catch (Exception e) {
                                showPdfError(e);
                            } finally {
                                destroyPdfWebView(pdfWebView);
                                completePdfSave();
                            }
                        }

                        @Override
                        public void onWriteFailed(CharSequence error) {
                            failPdfSave(destination, pdfWebView,
                                    new IllegalStateException(String.valueOf(error)));
                        }

                        @Override
                        public void onWriteCancelled() {
                            failPdfSave(destination, pdfWebView,
                                    new IllegalStateException("Создание PDF отменено"));
                        }
                    });
        } catch (Exception e) {
            failPdfSave(destination, pdfWebView, e);
        }
    }

    private static final class PdfDestination {
        final Uri uri;
        final java.io.File file;
        final boolean isNew;

        PdfDestination(Uri uri, java.io.File file, boolean isNew) {
            this.uri = uri;
            this.file = file;
            this.isNew = isNew;
        }
    }

    private PdfDestination createPdfDestination(String folder, String fileName) throws Exception {
        String safeFolder = folder.replaceAll("[^\\p{L}\\p{N} _-]", "");
        String safeFileName = fileName.replaceAll("[^\\p{L}\\p{N}._ -]", "_");
        if (safeFolder.isEmpty() || !safeFileName.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            throw new IllegalArgumentException("Некорректное имя PDF");
        }
        String relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + XLSX_FOLDER_NAME
                + "/Документы/" + safeFolder + "/";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Uri uri = findArchivedPdf(safeFileName, relativePath);
            android.content.ContentValues values = new android.content.ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, safeFileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "application/pdf");
            values.put(MediaStore.Downloads.RELATIVE_PATH, relativePath);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            boolean isNewFile = uri == null;
            if (isNewFile) {
                uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            } else if (getContentResolver().update(uri, values, null, null) == 0) {
                throw new IllegalStateException("Не удалось обновить PDF");
            }
            if (uri == null) throw new IllegalStateException("Не удалось создать PDF");
            return new PdfDestination(uri, null, isNewFile);
        }

        java.io.File documents = new java.io.File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                XLSX_FOLDER_NAME + "/Документы/" + safeFolder);
        if (!documents.mkdirs() && !documents.isDirectory()) {
            throw new IllegalStateException("Не удалось создать папку для PDF");
        }
        return new PdfDestination(null, new java.io.File(documents, safeFileName), false);
    }

    private Uri findArchivedPdf(String fileName, String relativePath) throws Exception {
        try (Cursor cursor = getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Downloads._ID},
                MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                        + MediaStore.Downloads.RELATIVE_PATH + "=?",
                new String[]{fileName, relativePath}, null)) {
            if (cursor == null) throw new IllegalStateException("Не удалось проверить папку PDF");
            if (!cursor.moveToFirst()) return null;
            return Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    Long.toString(cursor.getLong(0)));
        }
    }

    private void finishPdfDestination(PdfDestination destination) throws Exception {
        if (destination.uri == null) return;
        android.content.ContentValues values = new android.content.ContentValues();
        values.put(MediaStore.Downloads.IS_PENDING, 0);
        if (getContentResolver().update(destination.uri, values, null, null) == 0) {
            throw new IllegalStateException("Не удалось завершить сохранение PDF");
        }
    }

    private void failPdfSave(PdfDestination destination, WebView pdfWebView, Exception error) {
        if (destination.uri != null) {
            if (destination.isNew) {
                getContentResolver().delete(destination.uri, null, null);
            } else {
                android.content.ContentValues values = new android.content.ContentValues();
                values.put(MediaStore.Downloads.IS_PENDING, 0);
                getContentResolver().update(destination.uri, values, null, null);
            }
        }
        runOnUiThread(() -> showPdfError(error));
        destroyPdfWebView(pdfWebView);
        completePdfSave();
    }

    private void showPdfError(Exception error) {
        Toast.makeText(this, "Не удалось сохранить PDF: " + error.getMessage(),
                Toast.LENGTH_LONG).show();
    }

    private void destroyPdfWebView(WebView pdfWebView) {
        runOnUiThread(() -> {
            printWebViews.remove(pdfWebView);
            pdfWebView.destroy();
        });
    }

    private void startPdfPrint(String title, String html) {
        PrintManager printManager = (PrintManager) getSystemService(Context.PRINT_SERVICE);
        if (printManager == null) {
            Toast.makeText(this, "Служба печати недоступна", Toast.LENGTH_LONG).show();
            return;
        }
        WebView printWebView = new WebView(this);
        printWebViews.add(printWebView);
        printWebView.setWebViewClient(new WebViewClient() {
            private boolean printStarted;

            @Override
            public void onPageFinished(WebView view, String url) {
                if (printStarted) return;
                printStarted = true;
                PrintAttributes attributes = new PrintAttributes.Builder()
                        .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                        .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                        .build();
                printManager.print(title, view.createPrintDocumentAdapter(title), attributes);
            }
        });
        printWebView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    private void loadLatestXlsx() {
        new Thread(() -> {
            try {
                Uri latest = findLatestXlsx();
                if (latest == null) {
                    runOnUiThread(MainActivity.this::launchXlsxPicker);
                } else {
                    importXlsx(latest);
                }
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Не удалось найти последний XLSX: " + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        }, "latest-xlsx").start();
    }

    private void launchXlsxPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(XLSX_MIME_TYPE);
        try {
            startActivityForResult(intent, XLSX_PICKER_REQUEST);
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось открыть выбор файла", Toast.LENGTH_LONG).show();
        }
    }

    private void importXlsx(Uri uri) {
        new Thread(() -> {
            try {
                java.io.InputStream input = getContentResolver().openInputStream(uri);
                if (input == null) throw new IllegalStateException("Не удалось открыть файл");
                byte[] data;
                try (input; java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
                    data = output.toByteArray();
                }
                importXlsxBytes(data);
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Не удалось прочитать XLSX: " + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        }, "xlsx-import").start();
    }

    private void importXlsxBytes(byte[] data) {
        try {
            JSONObject state = parseXlsxState(data);
            String saveError = null;
            boolean permissionRequired = needsLegacyStoragePermission();
            if (!permissionRequired) {
                try {
                    saveXlsxToArchive(data);
                } catch (Exception e) {
                    saveError = e.getMessage();
                }
            }
            String json = state.toString();
            String finalSaveError = saveError;
            runOnUiThread(() -> {
                webView.evaluateJavascript(
                        "importXlsxJson(" + JSONObject.quote(json) + ");", null);
                if (permissionRequired) {
                    requestArchiveStoragePermission(data, false);
                } else if (finalSaveError == null) {
                    Toast.makeText(MainActivity.this,
                            "Копия импорта сохранена в Загрузки/" + XLSX_FOLDER_NAME,
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(MainActivity.this,
                            "Данные импортированы, но не удалось сохранить копию: "
                                    + finalSaveError,
                            Toast.LENGTH_LONG).show();
                }
            });
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    "Не удалось прочитать XLSX: " + e.getMessage(),
                    Toast.LENGTH_LONG).show());
        }
    }

    private boolean needsLegacyStoragePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
            return false;
        }
        return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void requestArchiveStoragePermission(byte[] data, boolean importLatest) {
        pendingArchiveData = data;
        pendingLatestImport = importLatest;
        requestPermissions(new String[]{
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        }, STORAGE_PERMISSION_REQUEST);
    }

    private Uri findLatestXlsx() throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            String relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + XLSX_FOLDER_NAME + "/";
            try (Cursor cursor = getContentResolver().query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Downloads._ID},
                    MediaStore.Downloads.RELATIVE_PATH + "=?",
                    new String[]{relativePath},
                    MediaStore.Downloads.DATE_MODIFIED + " DESC, "
                            + MediaStore.Downloads._ID + " DESC")) {
                if (cursor == null) {
                    throw new IllegalStateException("Не удалось проверить папку с XLSX");
                }
                if (!cursor.moveToFirst()) return null;
                return Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        Long.toString(cursor.getLong(0)));
            }
        }

        java.io.File folder = new java.io.File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                XLSX_FOLDER_NAME);
        java.io.File[] files = folder.listFiles((dir, name) ->
                name.toLowerCase(Locale.ROOT).endsWith(".xlsx"));
        if (files == null || files.length == 0) return null;
        java.util.Arrays.sort(files, (left, right) ->
                Long.compare(right.lastModified(), left.lastModified()));
        return Uri.fromFile(files[0]);
    }

    private void saveXlsxToArchive(byte[] data) throws Exception {
        String date = new SimpleDateFormat("dd.MM.yy", Locale.ROOT).format(new Date());
        String fileName = "Дефектация парка " + date + ".xlsx";

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            String relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + XLSX_FOLDER_NAME + "/";
            Uri uri = findArchivedXlsx(fileName, relativePath);
            android.content.ContentValues values = new android.content.ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, XLSX_MIME_TYPE);
            values.put(MediaStore.Downloads.RELATIVE_PATH, relativePath);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            boolean isNewFile = uri == null;
            if (isNewFile) {
                uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            } else if (getContentResolver().update(uri, values, null, null) == 0) {
                throw new IllegalStateException("Не удалось обновить файл XLSX");
            }
            if (uri == null) throw new IllegalStateException("Не удалось создать файл XLSX");
            try {
                try (OutputStream stream = getContentResolver().openOutputStream(uri, "wt")) {
                    if (stream == null) throw new IllegalStateException("Не удалось открыть файл XLSX");
                    stream.write(data);
                }
                values.clear();
                values.put(MediaStore.Downloads.IS_PENDING, 0);
                if (getContentResolver().update(uri, values, null, null) == 0) {
                    throw new IllegalStateException("Не удалось завершить сохранение файла XLSX");
                }
            } catch (Exception e) {
                if (isNewFile) {
                    getContentResolver().delete(uri, null, null);
                } else {
                    values.clear();
                    values.put(MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(uri, values, null, null);
                }
                throw e;
            }
        } else {
            java.io.File downloads = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            java.io.File folder = new java.io.File(downloads, XLSX_FOLDER_NAME);
            if (!folder.mkdirs() && !folder.isDirectory()) {
                throw new IllegalStateException("Не удалось создать папку Дефектация");
            }
            java.io.File output = new java.io.File(folder, fileName);
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(output)) {
                stream.write(data);
            }
        }
    }

    private Uri findArchivedXlsx(String fileName, String relativePath) throws Exception {
        try (Cursor cursor = getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Downloads._ID},
                MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                        + MediaStore.Downloads.RELATIVE_PATH + "=?",
                new String[]{fileName, relativePath},
                null)) {
            if (cursor == null) {
                throw new IllegalStateException("Не удалось проверить архив XLSX");
            }
            if (!cursor.moveToFirst()) return null;
            return Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    Long.toString(cursor.getLong(0)));
        }
    }

    private void saveBlob(byte[] data, String fileName, String mimeType) {
        if (needsLegacyStoragePermission()) {
            requestArchiveStoragePermission(data, false);
            return;
        }
        try {
            saveXlsxToArchive(data);
            Toast.makeText(this, "Файл сохранён в Загрузки/" + XLSX_FOLDER_NAME,
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось сохранить XLSX: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != STORAGE_PERMISSION_REQUEST) return;

        if (grantResults.length > 0
                && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
                && grantResults.length > 1
                && grantResults[1] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            if (pendingLatestImport) {
                pendingLatestImport = false;
                loadLatestXlsx();
            } else if (pendingArchiveData != null) {
                byte[] data = pendingArchiveData;
                pendingArchiveData = null;
                new Thread(() -> {
                    try {
                        saveXlsxToArchive(data);
                        runOnUiThread(() -> Toast.makeText(MainActivity.this,
                                "Файл сохранён в Загрузки/" + XLSX_FOLDER_NAME,
                                Toast.LENGTH_LONG).show());
                    } catch (Exception e) {
                        runOnUiThread(() -> Toast.makeText(MainActivity.this,
                                "Не удалось сохранить XLSX: " + e.getMessage(),
                                Toast.LENGTH_LONG).show());
                    }
                }, "xlsx-save").start();
            }
            pdfPermissionRequested = false;
            saveNextPdf();
        } else {
            pendingArchiveData = null;
            pendingLatestImport = false;
            pendingPdfs.clear();
            pdfPermissionRequested = false;
            Toast.makeText(this, "Не выдан доступ к папке «Загрузки»",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == XLSX_PICKER_REQUEST) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                importXlsx(data.getData());
            }
        }
    }

    private JSONObject parseXlsxState(byte[] xlsx) throws Exception {
        LinkedHashMap<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(xlsx))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                while ((read = zip.read(buffer)) != -1) out.write(buffer, 0, read);
                entries.put(entry.getName(), out.toByteArray());
            }
        }

        byte[] workbook = entries.get("xl/workbook.xml");
        if (workbook == null) throw new IllegalStateException("В книге отсутствует workbook.xml");
        LinkedHashMap<Integer, String> sheetNames = parseWorkbookSheetNames(workbook);
        JSONArray sharedStrings = parseSharedStrings(entries.get("xl/sharedStrings.xml"));

        JSONObject state = new JSONObject();
        JSONArray linesArray = new JSONArray();
        LinkedHashMap<String, JSONObject> lineById = new LinkedHashMap<>();
        LinkedHashMap<String, JSONObject> unitByCode = new LinkedHashMap<>();

        for (Map.Entry<Integer, String> sheet : sheetNames.entrySet()) {
            if ("Реестр".equals(sheet.getValue())) {
                Map<Integer, LinkedHashMap<String, String>> registry =
                        parseWorksheet(entries.get("xl/worksheets/sheet" + sheet.getKey() + ".xml"),
                                sharedStrings);
                for (Map.Entry<Integer, LinkedHashMap<String, String>> row : registry.entrySet()) {
                    if (row.getKey() < 3) continue;
                    LinkedHashMap<String, String> c = row.getValue();
                    String code = c.get("A");
                    if (code == null || code.trim().isEmpty()) continue;
                    code = code.trim();
                    String[] codeParts = code.split("-");
                    String lineId = codeParts.length > 0 ? codeParts[0] : code;
                    String type = codeParts.length > 1 ? codeParts[1] : "";
                    String name = c.getOrDefault("B", "").trim();
                    String lineName = c.getOrDefault("C", "").trim();
                    String year = c.getOrDefault("E", "").trim();
                    if (!year.isEmpty() && name.endsWith(" г.в.)")) {
                        int start = name.lastIndexOf(" (");
                        if (start >= 0) name = name.substring(0, start).trim();
                    }
                    JSONObject unit = new JSONObject();
                    unit.put("code", code);
                    unit.put("name", name);
                    unit.put("type", type);
                    unit.put("year", year);
                    unit.put("mark", c.getOrDefault("F", "").trim());
                    unit.put("rows", new JSONArray());
                    unitByCode.put(code, unit);

                    JSONObject line = lineById.get(lineId);
                    if (line == null) {
                        line = new JSONObject();
                        line.put("id", lineId);
                        line.put("name", lineName.isEmpty() ? lineId : lineName);
                        line.put("units", new JSONArray());
                        lineById.put(lineId, line);
                        linesArray.put(line);
                    }
                    ((JSONArray) line.get("units")).put(unit);
                }
            }
        }

        for (Map.Entry<Integer, String> sheet : sheetNames.entrySet()) {
            String code = sheet.getValue();
            JSONObject unit = unitByCode.get(code);
            if (unit == null) continue;
            Map<Integer, LinkedHashMap<String, String>> worksheet =
                    parseWorksheet(entries.get("xl/worksheets/sheet" + sheet.getKey() + ".xml"),
                            sharedStrings);
            LinkedHashMap<String, String> inspection = worksheet.get(2);
            if (inspection != null) {
                unit.put("inspectionDate", inspection.getOrDefault("D", ""));
                unit.put("inspectedBy", inspection.getOrDefault("F", ""));
            }
            JSONArray rows = new JSONArray();
            LinkedHashMap<String, JSONObject> rowByNum = new LinkedHashMap<>();
            for (Map.Entry<Integer, LinkedHashMap<String, String>> entry : worksheet.entrySet()) {
                if (entry.getKey() < 6) continue;
                LinkedHashMap<String, String> c = entry.getValue();
                String num = c.get("A");
                String node = c.get("B");
                if (num == null || num.trim().isEmpty() || node == null) continue;
                num = num.trim();
                JSONObject row = new JSONObject();
                row.put("num", num);
                row.put("n", node);
                row.put("m", c.getOrDefault("C", ""));
                row.put("c", c.getOrDefault("D", ""));
                row.put("d", c.getOrDefault("E", ""));
                row.put("f", c.getOrDefault("F", ""));
                row.put("p", c.getOrDefault("G", ""));
                String kind = c.getOrDefault("H", "").trim();
                if ("fg".equals(kind) || "assembly1".equals(kind)
                        || "assembly2".equals(kind) || "part".equals(kind)) {
                    row.put("kind", kind);
                }
                row.put("multi", false);
                row.put("kids", new JSONArray());
                rowByNum.put(num, row);

                String normalizedNum = num.endsWith(".")
                        ? num.substring(0, num.length() - 1) : num;
                int dot = normalizedNum.lastIndexOf('.');
                if (dot >= 0) {
                    String parentNum = normalizedNum.substring(0, dot);
                    JSONObject parent = rowByNum.get(parentNum);
                    if (parent != null) {
                        ((JSONArray) parent.get("kids")).put(row);
                        parent.put("multi", true);
                    } else {
                        rows.put(row);
                    }
                } else {
                    rows.put(row);
                }
                rowByNum.put(normalizedNum, row);
            }
            unit.put("rows", rows);
        }

        state.put("lines", linesArray);
        return state;
    }

    private LinkedHashMap<Integer, String> parseWorkbookSheetNames(byte[] workbook) throws Exception {
        LinkedHashMap<Integer, String> names = new LinkedHashMap<>();
        XmlPullParser parser = XmlPullParserFactory.newInstance().newPullParser();
        parser.setInput(new ByteArrayInputStream(workbook), "UTF-8");
        int event;
        int index = 1;
        while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && "sheet".equals(parser.getName())) {
                String name = parser.getAttributeValue(null, "name");
                if (name != null) names.put(index++, name);
            }
        }
        return names;
    }

    private JSONArray parseSharedStrings(byte[] sharedStrings) throws Exception {
        JSONArray strings = new JSONArray();
        if (sharedStrings == null) return strings;
        XmlPullParser parser = XmlPullParserFactory.newInstance().newPullParser();
        parser.setInput(new ByteArrayInputStream(sharedStrings), "UTF-8");
        int event;
        boolean inString = false;
        StringBuilder text = new StringBuilder();
        while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && "si".equals(parser.getName())) {
                inString = true;
                text.setLength(0);
            } else if (event == XmlPullParser.TEXT && inString) {
                text.append(parser.getText());
            } else if (event == XmlPullParser.END_TAG && "si".equals(parser.getName())) {
                strings.put(text.toString());
                inString = false;
            }
        }
        return strings;
    }

    private Map<Integer, LinkedHashMap<String, String>> parseWorksheet(
            byte[] worksheet, JSONArray sharedStrings) throws Exception {
        LinkedHashMap<Integer, LinkedHashMap<String, String>> rows = new LinkedHashMap<>();
        if (worksheet == null) return rows;
        XmlPullParser parser = XmlPullParserFactory.newInstance().newPullParser();
        parser.setInput(new ByteArrayInputStream(worksheet), "UTF-8");
        int event;
        int rowNumber = 0;
        LinkedHashMap<String, String> currentRow = null;
        while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && "row".equals(parser.getName())) {
                rowNumber = Integer.parseInt(valueOrZero(parser.getAttributeValue(null, "r")));
                currentRow = new LinkedHashMap<>();
            } else if (event == XmlPullParser.START_TAG && "c".equals(parser.getName()) && currentRow != null) {
                String ref = parser.getAttributeValue(null, "r");
                String col = ref == null ? "" : ref.replaceAll("[0-9]", "");
                String type = parser.getAttributeValue(null, "t");
                StringBuilder text = new StringBuilder();
                int depth = parser.getDepth();
                while (true) {
                    event = parser.next();
                    if (event == XmlPullParser.TEXT) text.append(parser.getText());
                    if (event == XmlPullParser.END_TAG && parser.getDepth() == depth
                            && "c".equals(parser.getName())) break;
                }
                String value = text.toString();
                if ("s".equals(type)) {
                    value = sharedStrings.getString(Integer.parseInt(value));
                }
                if (!col.isEmpty()) currentRow.put(col, value);
            } else if (event == XmlPullParser.END_TAG && "row".equals(parser.getName()) && currentRow != null) {
                rows.put(rowNumber, currentRow);
                currentRow = null;
            }
        }
        return rows;
    }

    private String valueOrZero(String value) {
        if (value == null) return "0";
        try {
            Integer.parseInt(value);
            return value;
        } catch (Exception e) {
            return "0";
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        for (WebView printView : printWebViews) {
            printView.destroy();
        }
        printWebViews.clear();
        super.onDestroy();
    }
}
