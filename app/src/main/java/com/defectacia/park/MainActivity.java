package com.defectacia.park;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class MainActivity extends Activity {
    private static final int FILE_CHOOSER_REQUEST = 1001;
    private ValueCallback<Uri[]> filePathCallback;
    private WebView webView;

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

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent intent = params.createIntent();
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "application/vnd.ms-excel",
                        ".xlsx"
                });
                try {
                    startActivityForResult(intent, FILE_CHOOSER_REQUEST);
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
                return true;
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
        public void parseXlsx(String base64) {
            byte[] data = Base64.decode(base64, Base64.DEFAULT);
            try {
                JSONObject state = parseXlsxState(data);
                String json = state.toString();
                runOnUiThread(() -> webView.evaluateJavascript(
                        "importXlsxJson(" + JSONObject.quote(json) + ");", null));
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Не удалось прочитать XLSX: " + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        }
    }

    private void saveBlob(byte[] data, String fileName, String mimeType) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.content.ContentValues values = new android.content.ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
                values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
                values.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri != null) {
                    try (OutputStream stream = getContentResolver().openOutputStream(uri)) {
                        if (stream == null) throw new IllegalStateException("Cannot open output");
                        stream.write(data);
                    }
                    values.clear();
                    values.put(MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(uri, values, null, null);
                    Toast.makeText(this, "Файл сохранён в Загрузки", Toast.LENGTH_LONG).show();
                    return;
                }
            }
            java.io.File downloads = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS);
            if (!downloads.exists()) downloads.mkdirs();
            java.io.File output = new java.io.File(downloads, fileName);
            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(output)) {
                stream.write(data);
            }
            Toast.makeText(this, "Файл сохранён в Загрузки", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Не удалось сохранить файл", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER_REQUEST) {
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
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
}
