package com.usman.uspdfreader;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Base64;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.text.PDFTextStripper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public class PdfScanEngine {

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=UTF-8");
    private static boolean pdfBoxReady = false;

    private final Context ctx;
    private final PrefsManager prefs;
    private final OkHttpClient http;
    private final Map<String, List<String>> modelsCache = new HashMap<>();

    public static class PdfFileEntry {
        public final String name;
        public final String path;
        public final long size;

        public PdfFileEntry(String name, String path, long size) {
            this.name = name;
            this.path = path;
            this.size = size;
        }
    }

    public static class KeyEntry {
        public final String provider;
        public final int slot;
        public final String key;

        public KeyEntry(String provider, int slot, String key) {
            this.provider = provider;
            this.slot = slot;
            this.key = key;
        }
    }

    public static class ApiResult {
        public final boolean ok;
        public final int code;
        public final String text;

        public ApiResult(boolean ok, int code, String text) {
            this.ok = ok;
            this.code = code;
            this.text = text;
        }
    }

    public interface ScanCallback {
        void onProgress(int percent, String status, int savedCount);
        boolean isCancelled();
    }

    public PdfScanEngine(Context ctx, PrefsManager prefs) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = prefs;
        this.http = new OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .build();
    }

    private void ensurePdfBox() {
        if (!pdfBoxReady) {
            PDFBoxResourceLoader.init(ctx);
            pdfBoxReady = true;
        }
    }

    // ---------------- STORAGE PDF SCANNERS ----------------
    public List<PdfFileEntry> scanPhoneStoragePdfs() {
        List<PdfFileEntry> list = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try {
            Uri uri = MediaStore.Files.getContentUri("external");
            String[] proj = {"_data", "_display_name"};
            String sel = "mime_type = ? OR _data LIKE ?";
            String[] args = {"application/pdf", "%.pdf"};
            try (Cursor c = ctx.getContentResolver().query(uri, proj, sel, args, "date_modified DESC")) {
                if (c != null) {
                    int dIdx = c.getColumnIndex("_data");
                    int nIdx = c.getColumnIndex("_display_name");
                    while (c.moveToNext()) {
                        String p = dIdx >= 0 ? c.getString(dIdx) : null;
                        if (p != null && !p.isEmpty() && !seen.contains(p)) {
                            File f = new File(p);
                            if (f.exists() && f.isFile()) {
                                seen.add(p);
                                String n = nIdx >= 0 ? c.getString(nIdx) : f.getName();
                                list.add(new PdfFileEntry(n, p, f.length()));
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

        if (list.isEmpty()) {
            File root = Environment.getExternalStorageDirectory();
            File[] dirs = {
                    root,
                    new File(root, "Download"),
                    new File(root, "Documents"),
                    new File(root, "Documents/" + PdfCreateAndShareHelper.FOLDER_NAME)
            };
            for (File d : dirs) {
                scanDirForPdfs(d, seen, list);
            }
        }
        prefs.addLog("Phone_PDF_Scan", list.isEmpty() ? "FAIL" : "PASS", "Found " + list.size() + " PDFs");
        return list;
    }

    public List<PdfFileEntry> scanSocialAppsPdfs() {
        List<PdfFileEntry> list = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        File root = Environment.getExternalStorageDirectory();
        File[] dirs = {
                new File(root, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"),
                new File(root, "WhatsApp/Media/WhatsApp Documents"),
                new File(root, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Documents"),
                new File(root, "Telegram/Telegram Documents"),
                new File(root, "Android/data/org.telegram.messenger/files/Telegram/Telegram Documents"),
                new File(root, "Download/Telegram")
        };
        for (File d : dirs) {
            scanDirForPdfs(d, seen, list);
        }
        prefs.addLog("Social_PDF_Scan", list.isEmpty() ? "FAIL" : "PASS", "Found " + list.size() + " Social PDFs");
        return list;
    }

    private void scanDirForPdfs(File dir, Set<String> seen, List<PdfFileEntry> out) {
        if (dir == null || !dir.exists() || !dir.canRead()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && f.getName().toLowerCase(Locale.US).endsWith(".pdf")) {
                String p = f.getAbsolutePath();
                if (!seen.contains(p)) {
                    seen.add(p);
                    out.add(new PdfFileEntry(f.getName(), p, f.length()));
                }
            }
        }
    }

    public int getPdfPageCount(String filePath) {
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(new File(filePath), ParcelFileDescriptor.MODE_READ_ONLY);
             PdfRenderer renderer = new PdfRenderer(pfd)) {
            return renderer.getPageCount();
        } catch (Exception e) {
            prefs.addLog("Offline_PDF_Read", "FAIL", "Page count error: " + e.getMessage());
            return 0;
        }
    }

    // ---------------- OFFLINE MODE (PDFBox + ML Kit OCR) ----------------
    public boolean scanOffline(
            String filePath,
            String pdfName,
            int totalPages,
            int startPage,
            int endPage,
            TreeMap<Integer, String> existingPages,
            ScanCallback callback
    ) throws Exception {
        ensurePdfBox();
        int targetCount = Math.max(1, endPage - startPage + 1);
        int done = 0;
        boolean anyOk = false;

        PDDocument pdDoc = null;
        PdfRenderer renderer = null;
        ParcelFileDescriptor pfd = null;
        TextRecognizer recognizer = null;

        try {
            try {
                pdDoc = PDDocument.load(new File(filePath));
            } catch (InvalidPasswordException e) {
                prefs.addLog("Offline_PDF_Read", "FAIL", "Password-protected PDF");
                throw new Exception("PDF is password-protected. Unlock it first.");
            }
            if (pdDoc.isEncrypted()) {
                prefs.addLog("Offline_PDF_Read", "FAIL", "Encrypted PDF");
                throw new Exception("PDF is password-protected. Unlock it first.");
            }

            PDFTextStripper stripper = new PDFTextStripper();

            for (int p = startPage; p <= endPage; p++) {
                if (callback != null && callback.isCancelled()) {
                    prefs.savePdfProgress(pdfName, totalPages, existingPages);
                    return anyOk;
                }

                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String text = stripper.getText(pdDoc);
                String trimmed = text == null ? "" : text.trim();

                if (trimmed.length() < 15) {
                    // Fallback to offline ML Kit OCR for scanned/image page
                    if (renderer == null) {
                        pfd = ParcelFileDescriptor.open(new File(filePath), ParcelFileDescriptor.MODE_READ_ONLY);
                        renderer = new PdfRenderer(pfd);
                    }
                    if (recognizer == null) {
                        recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
                    }
                    if (p - 1 < renderer.getPageCount()) {
                        PdfRenderer.Page page = renderer.openPage(p - 1);
                        int pw = page.getWidth();
                        int ph = page.getHeight();
                        float scale = Math.min(1.8f, 1200f / Math.max(1, pw));
                        Bitmap bmp = Bitmap.createBitmap(
                                Math.max(1, Math.round(pw * scale)),
                                Math.max(1, Math.round(ph * scale)),
                                Bitmap.Config.RGB_565
                        );
                        try {
                            Canvas canvas = new Canvas(bmp);
                            canvas.drawColor(Color.WHITE);
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                            InputImage img = InputImage.fromBitmap(bmp, 0);
                            Text ocrResult = Tasks.await(recognizer.process(img), 30, TimeUnit.SECONDS);
                            if (ocrResult != null && ocrResult.getText() != null && !ocrResult.getText().trim().isEmpty()) {
                                trimmed = ocrResult.getText().trim();
                            }
                        } finally {
                            bmp.recycle();
                            page.close();
                        }
                    }
                }

                if (trimmed.isEmpty()) {
                    trimmed = "[No offline text detected on this page. Try Online AI Mode for scanned Urdu/handwritten pages.]";
                }
                existingPages.put(p, trimmed);
                anyOk = true;
                done++;

                if (done % 3 == 0 || p == endPage) {
                    prefs.savePdfProgress(pdfName, totalPages, existingPages);
                }
                if (done % 5 == 0) System.gc();

                int pct = Math.min(100, (int) ((done * 100.0) / targetCount));
                if (callback != null) {
                    callback.onProgress(pct, "Offline: Page " + p + " of " + totalPages, existingPages.size());
                }
            }

            prefs.savePdfProgress(pdfName, totalPages, existingPages);
            prefs.addLog("Offline_PDF_Read", anyOk ? "PASS" : "FAIL", "Read pages " + startPage + "-" + endPage);
            return anyOk;
        } finally {
            if (recognizer != null) {
                try { recognizer.close(); } catch (Exception ignored) {}
            }
            if (renderer != null) {
                try { renderer.close(); } catch (Exception ignored) {}
            }
            if (pfd != null) {
                try { pfd.close(); } catch (Exception ignored) {}
            }
            if (pdDoc != null) {
                try { pdDoc.close(); } catch (Exception ignored) {}
            }
            System.gc();
        }
    }

    // ---------------- ONLINE AI MODE (9-Key Rotation + 18-Page Gemini Parts) ----------------
    public ApiResult verifyApiKey(String provider, String rawKey) {
        String key = PrefsManager.cleanApiKey(provider, rawKey);
        if (key.isEmpty()) return new ApiResult(false, 0, "Empty Key");

        try {
            Request.Builder rb = new Request.Builder();
            if ("Gemini".equals(provider)) {
                rb.url("https://generativelanguage.googleapis.com/v1beta/models?key=" + key);
            } else if ("Groq".equals(provider)) {
                rb.url("https://api.groq.com/openai/v1/models")
                        .addHeader("Authorization", "Bearer " + key);
            } else {
                rb.url("https://openrouter.ai/api/v1/auth/key")
                        .addHeader("Authorization", "Bearer " + key);
            }
            try (Response resp = http.newCall(rb.build()).execute()) {
                if (resp.isSuccessful()) {
                    return new ApiResult(true, resp.code(), "Valid Key (200 OK)");
                }
                return new ApiResult(false, resp.code(), "Invalid Key (HTTP " + resp.code() + ")");
            }
        } catch (Exception e) {
            return new ApiResult(false, 0, "Network: " + e.getMessage());
        }
    }

    public List<String> fetchLiveModels(String provider, String rawKey) throws Exception {
        String key = PrefsManager.cleanApiKey(provider, rawKey);
        if (key.isEmpty()) throw new Exception("Empty Key");

        if ("OpenRouter".equals(provider)) {
            ApiResult check = verifyApiKey("OpenRouter", key);
            if (!check.ok) throw new Exception(check.text);
        }

        Request.Builder rb = new Request.Builder();
        if ("Gemini".equals(provider)) {
            rb.url("https://generativelanguage.googleapis.com/v1beta/models?key=" + key);
        } else if ("Groq".equals(provider)) {
            rb.url("https://api.groq.com/openai/v1/models")
                    .addHeader("Authorization", "Bearer " + key);
        } else {
            rb.url("https://openrouter.ai/api/v1/models")
                    .addHeader("Authorization", "Bearer " + key);
        }

        String body;
        try (Response resp = http.newCall(rb.build()).execute()) {
            if (!resp.isSuccessful()) throw new Exception("HTTP " + resp.code());
            body = resp.body() != null ? resp.body().string() : "";
        }

        List<String> models = new ArrayList<>();
        if ("Gemini".equals(provider)) {
            JSONArray arr = new JSONObject(body).getJSONArray("models");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject m = arr.getJSONObject(i);
                String name = m.getString("name").replaceFirst("^models/", "");
                String methods = String.valueOf(m.optJSONArray("supportedGenerationMethods"));
                if (methods.contains("generateContent") && name.contains("gemini")
                        && !name.contains("embedding") && !name.contains("tts")
                        && !name.contains("imagen") && !name.contains("aqa") && !name.contains("veo")) {
                    if (name.contains("flash")) models.add(0, name);
                    else models.add(name);
                }
            }
        } else if ("Groq".equals(provider)) {
            JSONArray arr = new JSONObject(body).getJSONArray("data");
            for (int i = 0; i < arr.length(); i++) {
                String id = arr.getJSONObject(i).getString("id");
                String low = id.toLowerCase(Locale.US);
                boolean blocked = low.contains("whisper") || low.contains("tts") || low.contains("guard")
                        || low.contains("audio") || low.contains("orpheus");
                if (!blocked) {
                    if (low.contains("qwen") || low.contains("vision") || low.contains("scout")
                            || low.contains("maverick") || low.contains("muse") || low.contains("vl")) {
                        models.add(0, id);
                    }
                }
            }
        } else {
            JSONArray arr = new JSONObject(body).getJSONArray("data");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject m = arr.getJSONObject(i);
                String id = m.getString("id");
                JSONObject arch = m.optJSONObject("architecture");
                String mod = arch != null ? arch.optString("modality", "") : "";
                String low = id.toLowerCase(Locale.US);
                if (mod.contains("image") || low.contains("vision") || low.contains("gemini")) {
                    if (id.contains(":free")) models.add(0, id);
                    else models.add(id);
                }
            }
        }

        if (models.isEmpty()) throw new Exception("No PDF/Vision models on " + provider);
        modelsCache.put(provider, models);
        prefs.setSavedModel(provider, models.get(0));
        return models;
    }

    public boolean scanOnline(
            String filePath,
            String pdfName,
            long pdfSize,
            int totalPages,
            int startPage,
            int endPage,
            boolean isSelectAll,
            TreeMap<Integer, String> existingPages,
            ScanCallback callback
    ) {
        List<KeyEntry> queue = buildKeyQueue();
        if (queue.isEmpty()) {
            prefs.addLog("Online_AI_Scan", "FAIL", "No API keys saved");
            return false;
        }

        String lang = prefs.getLanguage();
        String instruction;
        if ("Default Language".equals(lang)) {
            instruction = "Extract all text accurately page by page in its original language. Separate each page strictly with ===PAGE_BREAK=== on its own line. No extra commentary.";
        } else {
            instruction = "Extract all text page by page and translate accurately into " + lang + ". Separate each translated page strictly with ===PAGE_BREAK=== on its own line. No extra commentary.";
        }

        int targetCount = Math.max(1, endPage - startPage + 1);
        String firstProv = queue.get(0).provider;
        int estBatch = "Gemini".equals(firstProv) ? 18 : ("Groq".equals(firstProv) ? 3 : 5);
        int totalParts = Math.max(1, (int) Math.ceil(targetCount / (double) estBatch));
        int currentPart = 1;
        boolean canDirect = isSelectAll && "Gemini".equals(firstProv)
                && pdfSize < (12L * 1024 * 1024) && totalPages <= 20;

        int curP = startPage;
        boolean anySuccess = false;

        while (curP <= endPage) {
            if (callback != null && callback.isCancelled()) {
                prefs.savePdfProgress(pdfName, totalPages, existingPages);
                return anySuccess;
            }

            boolean batchDone = false;
            for (KeyEntry entry : queue) {
                if (callback != null && callback.isCancelled()) break;

                List<String> models = modelsCache.get(entry.provider);
                if (models == null || models.isEmpty()) {
                    try {
                        models = fetchLiveModels(entry.provider, entry.key);
                    } catch (Exception e) {
                        prefs.addLog("Auto_Fallback", "FAIL", entry.provider + " K" + entry.slot + ": " + e.getMessage());
                        continue;
                    }
                }

                int maxBatch = "Gemini".equals(entry.provider) ? 18 : ("Groq".equals(entry.provider) ? 3 : 5);
                int bEnd = (canDirect && "Gemini".equals(entry.provider))
                        ? endPage
                        : Math.min(endPage, curP + maxBatch - 1);
                boolean directThisBatch = canDirect && "Gemini".equals(entry.provider);

                int pct = Math.min(99, (int) (((curP - startPage) * 100.0) / targetCount));
                if (callback != null) {
                    callback.onProgress(pct, "Part " + currentPart + "/" + totalParts
                            + " (Pages " + curP + "-" + bEnd + ") • " + entry.provider, existingPages.size());
                }

                for (String model : models) {
                    if (callback != null && callback.isCancelled()) break;
                    ApiResult res = sendBatch(entry.provider, entry.key, model, instruction, filePath, curP, bEnd, directThisBatch);
                    if (res.ok) {
                        prefs.addLog("Online_AI_Scan", "PASS",
                                entry.provider + " K" + entry.slot + "/" + model + " (" + curP + "-" + bEnd + ")");
                        if (!entry.provider.equals(prefs.getActiveProvider()) || entry.slot > 1) {
                            prefs.addLog("Auto_Fallback", "PASS", "Used " + entry.provider + " Key " + entry.slot);
                        }
                        List<String> parsed = parsePages(res.text);
                        for (int i = 0; i < parsed.size(); i++) {
                            existingPages.put(curP + i, parsed.get(i));
                        }
                        prefs.savePdfProgress(pdfName, totalPages, existingPages);

                        anySuccess = true;
                        batchDone = true;
                        curP = bEnd + 1;
                        currentPart++;
                        canDirect = false;

                        int newPct = Math.min(100, (int) (((curP - startPage) * 100.0) / targetCount));
                        if (callback != null) {
                            callback.onProgress(newPct, "Saved up to Page " + bEnd, existingPages.size());
                        }
                        break;
                    } else {
                        prefs.addLog("Online_AI_Scan", "FAIL",
                                entry.provider + " K" + entry.slot + "/" + model + " Code=" + res.code);
                    }
                }
                if (batchDone) break;
            }

            if (!batchDone) break;
        }

        prefs.savePdfProgress(pdfName, totalPages, existingPages);
        return anySuccess;
    }

    private List<KeyEntry> buildKeyQueue() {
        List<KeyEntry> queue = new ArrayList<>();
        String active = prefs.getActiveProvider();
        List<String> order = Arrays.asList(active, "Gemini", "Groq", "OpenRouter");
        Set<String> seen = new HashSet<>();
        for (String p : order) {
            if (seen.add(p)) {
                for (int slot = 1; slot <= 3; slot++) {
                    String k = prefs.getApiKey(p, slot);
                    if (!k.isEmpty()) queue.add(new KeyEntry(p, slot, k));
                }
            }
        }
        return queue;
    }

    private ApiResult sendBatch(
            String provider,
            String key,
            String model,
            String instruction,
            String filePath,
            int startP,
            int endP,
            boolean directPdf
    ) {
        try {
            if ("Gemini".equals(provider)) {
                JSONObject reqObj = new JSONObject();
                JSONArray parts = new JSONArray();
                parts.put(new JSONObject().put("text", instruction));

                if (directPdf) {
                    JSONObject inData = new JSONObject();
                    inData.put("mime_type", "application/pdf");
                    inData.put("data", encodeFileToBase64(filePath));
                    parts.put(new JSONObject().put("inline_data", inData));
                } else {
                    List<String> imgs = renderPagesToBase64(filePath, startP, endP);
                    for (String b64 : imgs) {
                        JSONObject inData = new JSONObject();
                        inData.put("mime_type", "image/jpeg");
                        inData.put("data", b64);
                        parts.put(new JSONObject().put("inline_data", inData));
                    }
                }

                JSONObject contentObj = new JSONObject().put("parts", parts);
                reqObj.put("contents", new JSONArray().put(contentObj));

                // Fast speed: disable thinking delay on Flash 2.5 / 3.x models
                if (model.contains("flash") && (model.contains("2.5") || model.contains("3."))) {
                    JSONObject tCfg = new JSONObject().put("thinkingBudget", 0);
                    reqObj.put("generationConfig", new JSONObject().put("thinkingConfig", tCfg));
                }

                String url = "https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent?key=" + key;
                Request req = new Request.Builder()
                        .url(url)
                        .post(RequestBody.create(reqObj.toString(), JSON_MEDIA))
                        .build();

                try (Response resp = http.newCall(req).execute()) {
                    String body = resp.body() != null ? resp.body().string() : "";
                    if (!resp.isSuccessful()) return new ApiResult(false, resp.code(), body);
                    String txt = new JSONObject(body)
                            .getJSONArray("candidates").getJSONObject(0)
                            .getJSONObject("content")
                            .getJSONArray("parts").getJSONObject(0)
                            .getString("text");
                    return new ApiResult(txt != null && !txt.trim().isEmpty(), 200, txt);
                }
            } else {
                List<String> imgs = renderPagesToBase64(filePath, startP, endP);
                JSONArray cArr = new JSONArray();
                cArr.put(new JSONObject().put("type", "text").put("text", instruction));
                for (String b64 : imgs) {
                    JSONObject uObj = new JSONObject().put("url", "data:image/jpeg;base64," + b64);
                    cArr.put(new JSONObject().put("type", "image_url").put("image_url", uObj));
                }
                JSONObject msg = new JSONObject().put("role", "user").put("content", cArr);
                JSONObject reqObj = new JSONObject()
                        .put("model", model)
                        .put("messages", new JSONArray().put(msg));

                String url = "Groq".equals(provider)
                        ? "https://api.groq.com/openai/v1/chat/completions"
                        : "https://openrouter.ai/api/v1/chat/completions";
                Request req = new Request.Builder()
                        .url(url)
                        .addHeader("Authorization", "Bearer " + key)
                        .post(RequestBody.create(reqObj.toString(), JSON_MEDIA))
                        .build();

                try (Response resp = http.newCall(req).execute()) {
                    String body = resp.body() != null ? resp.body().string() : "";
                    if (!resp.isSuccessful()) return new ApiResult(false, resp.code(), body);
                    String txt = new JSONObject(body)
                            .getJSONArray("choices").getJSONObject(0)
                            .getJSONObject("message").getString("content");
                    return new ApiResult(txt != null && !txt.trim().isEmpty(), 200, txt);
                }
            }
        } catch (Exception e) {
            return new ApiResult(false, 0, String.valueOf(e.getMessage()));
        }
    }

    private List<String> renderPagesToBase64(String filePath, int startP, int endP) throws Exception {
        List<String> images = new ArrayList<>();
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.open(new File(filePath), ParcelFileDescriptor.MODE_READ_ONLY);
             PdfRenderer renderer = new PdfRenderer(pfd)) {
            int maxP = renderer.getPageCount();
            for (int i = Math.max(0, startP - 1); i <= Math.min(maxP - 1, endP - 1); i++) {
                PdfRenderer.Page page = renderer.openPage(i);
                int pw = page.getWidth();
                int ph = page.getHeight();
                float scale = Math.min(1.4f, 720f / Math.max(1, pw));
                Bitmap bmp = Bitmap.createBitmap(
                        Math.max(1, Math.round(pw * scale)),
                        Math.max(1, Math.round(ph * scale)),
                        Bitmap.Config.RGB_565
                );
                try {
                    Canvas canvas = new Canvas(bmp);
                    canvas.drawColor(Color.WHITE);
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 65, baos);
                    images.add(Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP));
                } finally {
                    bmp.recycle();
                    page.close();
                }
            }
        } finally {
            System.gc();
        }
        return images;
    }

    private String encodeFileToBase64(String filePath) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(new File(filePath))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
        }
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
    }

    public static List<String> parsePages(String rawText) {
        String delim = "===PAGE_BREAK===";
        String[] rawParts = rawText.split(java.util.regex.Pattern.quote(delim));
        List<String> out = new ArrayList<>();
        for (String p : rawParts) {
            String t = p.trim();
            if (!t.isEmpty()) out.add(t);
        }
        if (out.isEmpty() && !rawText.trim().isEmpty()) {
            out.add(rawText.trim());
        }
        return out;
    }
}
