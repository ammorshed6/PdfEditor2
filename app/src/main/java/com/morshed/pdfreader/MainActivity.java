package com.morshed.pdfreader;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.graphics.pdf.PdfDocument;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final int PICK = 1, IMAGE = 2, SAVE = 3;
    private static final int MAX_FULL = 100;
    private volatile int paper; // 0 = original, 1 = A4, 2 = Legal
    private ValueCallback<Uri[]> imageCallback;
    // page number -> transparent PNG holding that page's edits
    private final Map<Integer, byte[]> overlays = new HashMap<>();
    private WebView web;
    private SharedPreferences prefs;
    // PdfRenderer is not thread safe, so all PDF work runs on this one thread
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private PdfRenderer renderer;
    private ParcelFileDescriptor file;
    private String current;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("reader", MODE_PRIVATE);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (imageCallback != null) imageCallback.onReceiveValue(null);
                imageCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                startActivityForResult(i, IMAGE);
                return true;
            }
        });
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
    }

    class Bridge {
        @JavascriptInterface
        public void ready() {
            String last = prefs.getString("last", null);
            if (last != null) open(Uri.parse(last));
        }

        @JavascriptInterface
        public void pick() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/pdf");
                startActivityForResult(i, PICK);
            });
        }

        @JavascriptInterface
        public void blank(int size) {
            worker.execute(() -> makeBlank(size));
        }

        @JavascriptInterface
        public void startSave() {
            worker.execute(overlays::clear);
        }

        @JavascriptInterface
        public void addOverlay(int page, String dataUrl) {
            byte[] png = Base64.decode(dataUrl.substring(dataUrl.indexOf(',') + 1), Base64.DEFAULT);
            worker.execute(() -> overlays.put(page, png));
        }

        @JavascriptInterface
        public void save(int size) {
            paper = size;
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/pdf");
                i.putExtra(Intent.EXTRA_TITLE, "edited.pdf");
                startActivityForResult(i, SAVE);
            });
        }

        @JavascriptInterface
        public void render(int page) {
            worker.execute(() -> draw(page));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == IMAGE) {
            if (imageCallback != null) {
                imageCallback.onReceiveValue(res == RESULT_OK && data != null && data.getData() != null
                        ? new Uri[]{data.getData()} : null);
                imageCallback = null;
            }
            return;
        }
        if (req == SAVE) {
            if (res == RESULT_OK && data != null && data.getData() != null) {
                Uri dest = data.getData();
                worker.execute(() -> write(dest));
            }
            return;
        }
        if (req != PICK || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) { }
        open(uri);
    }

    private void open(Uri uri) {
        worker.execute(() -> {
            try {
                ParcelFileDescriptor f = getContentResolver().openFileDescriptor(uri, "r");
                PdfRenderer r = new PdfRenderer(f);
                if (renderer != null) renderer.close();
                if (file != null) file.close();
                renderer = r;
                file = f;
                current = uri.toString();
                prefs.edit().putString("last", current).apply();
                js("onOpen(" + JSONObject.quote(name(uri)) + "," + r.getPageCount() + ","
                        + prefs.getInt("p_" + current, 0) + "," + JSONObject.quote(current) + ")");
            } catch (Exception e) {
                js("onError('ফাইলটি খোলা যায়নি। ফোনে সেভ করা পিডিএফ বেছে নিন।')");
            }
        });
    }

    private void draw(int n) {
        if (renderer == null || n < 0 || n >= renderer.getPageCount()) return;
        try (PdfRenderer.Page p = renderer.openPage(n)) {
            int w = Math.min(getResources().getDisplayMetrics().widthPixels * 2, 1800);
            int h = Math.max(1, w * p.getHeight() / p.getWidth());
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out);
            bmp.recycle();
            prefs.edit().putInt("p_" + current, n).apply();
            js("onPage(" + n + ",'data:image/jpeg;base64,"
                    + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP) + "')");
        } catch (Exception | OutOfMemoryError e) {
            js("onError('এই পাতাটি দেখানো যায়নি।')");
        }
    }

    // A new empty A4 (size 1) or Legal (size 2) page, kept inside the app
    private void makeBlank(int size) {
        int w = size == 2 ? 612 : 595;
        int h = size == 2 ? 1008 : 842;
        File f = new File(getFilesDir(), "blank_" + System.currentTimeMillis() + ".pdf");
        PdfDocument doc = new PdfDocument();
        try (FileOutputStream o = new FileOutputStream(f)) {
            PdfDocument.Page page = doc.startPage(new PdfDocument.PageInfo.Builder(w, h, 1).create());
            page.getCanvas().drawColor(Color.WHITE);
            doc.finishPage(page);
            doc.writeTo(o);
        } catch (Exception e) {
            js("onError('নতুন পাতা তৈরি করা যায়নি।')");
            return;
        } finally {
            doc.close();
        }
        open(Uri.fromFile(f));
    }

    private void write(Uri dest) {
        if (renderer == null) {
            js("onSaved('আগে বইটি খুলে আবার সেভ করুন।')");
            return;
        }
        if (dest.toString().equals(current)) {
            js("onSaved('মূল ফাইলের ওপর সেভ করা যাবে না। অন্য নাম দিন।')");
            return;
        }
        PdfDocument doc = new PdfDocument();
        try {
            int count = renderer.getPageCount();
            // Large books would run out of memory, so only the edited pages are saved
            boolean editedOnly = count > MAX_FULL;
            int made = 0;
            for (int n = 0; n < count; n++) {
                byte[] png = overlays.get(n);
                if (editedOnly && png == null) continue;
                if (++made > MAX_FULL) throw new IllegalStateException();
                try (PdfRenderer.Page p = renderer.openPage(n)) {
                    int w = 1240;
                    int h = Math.max(1, w * p.getHeight() / p.getWidth());
                    Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    bmp.eraseColor(Color.WHITE);
                    p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                    if (png != null) {
                        Bitmap over = BitmapFactory.decodeByteArray(png, 0, png.length);
                        new android.graphics.Canvas(bmp).drawBitmap(over, null, new Rect(0, 0, w, h), null);
                        over.recycle();
                    }
                    // Paper sizes are in points (1/72 inch)
                    int pw = paper == 1 ? 595 : paper == 2 ? 612 : p.getWidth();
                    int ph = paper == 1 ? 842 : paper == 2 ? 1008 : p.getHeight();
                    if (paper != 0 && p.getWidth() > p.getHeight()) {
                        int t = pw;
                        pw = ph;
                        ph = t;
                    }
                    // Fit the whole page on the paper without stretching it
                    float k = Math.min((float) pw / p.getWidth(), (float) ph / p.getHeight());
                    int dw = Math.round(p.getWidth() * k), dh = Math.round(p.getHeight() * k);
                    int x = (pw - dw) / 2, y = (ph - dh) / 2;
                    PdfDocument.Page out = doc.startPage(
                            new PdfDocument.PageInfo.Builder(pw, ph, made).create());
                    out.getCanvas().drawBitmap(bmp, null, new Rect(x, y, x + dw, y + dh), null);
                    doc.finishPage(out);
                }
            }
            try (OutputStream o = getContentResolver().openOutputStream(dest)) {
                doc.writeTo(o);
            }
            js("onSaved('নতুন পিডিএফ সেভ হয়েছে।')");
        } catch (Exception | OutOfMemoryError e) {
            js("onSaved('সেভ করা যায়নি। কম পাতার ফাইল দিয়ে চেষ্টা করুন।')");
        } finally {
            doc.close();
            overlays.clear();
        }
    }

    private String name(Uri uri) {
        if ("file".equals(uri.getScheme())) return "নতুন পাতা";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0 && c.getString(i) != null) return c.getString(i);
            }
        } catch (Exception ignored) { }
        return "বই";
    }

    private void js(String code) {
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    @Override
    protected void onDestroy() {
        worker.shutdown();
        super.onDestroy();
    }
}
