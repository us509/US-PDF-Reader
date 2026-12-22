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
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.text.PDFTextStripper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

public class PdfScanEngine {

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=UTF-8");
    private static final int GEMINI_BATCH_PAGES = 18;
    private static boolean pdfBoxReady = false;

    private final Context ctx;
    private final PrefsManager prefs;
    private final OkHttpClient http;
    private List<String> geminiModelsCache = new ArrayList<>();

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

    // ---------------- OFFLINE MODE (PDFBox Mixed Low-RAM + Bundled ML Kit OCR) ----------------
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
                // Keep RAM usage capped on large PDFs by spilling excess to app cacheDir
                MemoryUsageSetting mem = MemoryUsageSetting.setupMixed(10L * 1024L * 1024L);
                mem.setTempDir(ctx.getCacheDir());
                pdDoc = PDDocument.load(new File(filePath), mem);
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
                    // Fallback to bundled offline ML Kit OCR (Latin/English)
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
                    trimmed = "[No offline text detected on this page. Try Online Gemini Mode for scanned Urdu or handwritten pages.]";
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
                    callback.onProgress(pct, "Offline: Page " + p + "/" + totalPages, existingPages.size());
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

    // ---------------- ONLINE MODE: GEMINI ONLY (3 Keys + 18-Page Parts) ----------------
    public ApiResult verifyGeminiKey(String rawKey) {
        String key = PrefsManager.cleanApiKey(rawKey);
        if (key.isEmpty()) return new ApiResult(false, 0, "Empty Key");

        try {
            Request req = new Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models?key=" + key)
                    .build();
            try (Response resp = http.newCall(req).execute()) {
                if (resp.isSuccessful()) {
                    return new ApiResult(true, resp.code(), "Valid Key (200 OK)");
                }
                return new ApiResult(false, resp.code(), "Invalid Key (HTTP " + resp.code() + ")");
            }
        } catch (Exception e) {
            return new ApiResult(false, 0, "Network: " + e.getMessage());
        }
    }

    public List<String> fetchGeminiModels(String rawKey) throws Exception {
        String key = PrefsManager.cleanApiKey(rawKey);
        if (key.isEmpty()) throw new Exception("Empty Key");

        Request req = new Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?key=" + key)
                .build();
        String body;
        try (Response resp = http.newCall(req).execute()) {
            if (!resp.isSuccessful()) throw new Exception("HTTP " + resp.code());
            body = resp.body() != null ? resp.body().string() : "";
        }

        List<String> models = new ArrayList<>();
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

        if (models.isEmpty()) throw new Exception("No Gemini PDF/Vision models found");

        // Prioritize the model user manually selected in Settings
        String preferred = prefs.getGeminiModel();
        if (preferred != null && !preferred.isEmpty() && models.remove(preferred)) {
            models.add(0, preferred);
        } else if (preferred == null || preferred.isEmpty()) {
            prefs.setGeminiModel(models.get(0));
        }

        geminiModelsCache = models;
        return models;
    }

    public boolean scanOnlineGemini(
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
        List<int[]> slots = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (int slot = 1; slot <= 3; slot++) {
            String k = prefs.getGeminiKey(slot);
            if (!k.isEmpty()) {
                slots.add(new int[]{slot});
                keys.add(k);
            }
        }
        if (keys.isEmpty()) {
            prefs.addLog("Gemini_AI_Scan", "FAIL", "No Gemini API keys saved");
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
        int totalParts = Math.max(1, (int) Math.ceil(targetCount / (double) GEMINI_BATCH_PAGES));
        int currentPart = 1;
        boolean canDirect = isSelectAll && pdfSize < (12L * 1024L * 1024L) && totalPages <= 20;

        int curP = startPage;
        boolean anySuccess = false;

        while (curP <= endPage) {
            if (callback != null && callback.isCancelled()) {
                prefs.savePdfProgress(pdfName, totalPages, existingPages);
                return anySuccess;
            }

            boolean batchDone = false;
            for (int kIdx = 0; kIdx < keys.size(); kIdx++) {
                if (callback != null && callback.isCancelled()) break;
                int slotNum = slots.get(kIdx)[0];
                String key = keys.get(kIdx);

                List<String> models = geminiModelsCache;
                if (models == null || models.isEmpty()) {
                    try {
                        models = fetchGeminiModels(key);
                    } catch (Exception e) {
                        prefs.addLog("Key_Fallback", "FAIL", "Gemini K" + slotNum + " models err: " + e.getMessage());
                        continue;
                    }
                }

                int bEnd = canDirect ? endPage : Math.min(endPage, curP + GEMINI_BATCH_PAGES - 1);
                int pct = Math.min(99, (int) (((curP - startPage) * 100.0) / targetCount));
                if (callback != null) {
                    callback.onProgress(pct, "Part " + currentPart + "/" + totalParts
                            + " (Pages " + curP + "-" + bEnd + ") K" + slotNum, existingPages.size());
                }

                for (String model : models) {
                    if (callback != null && callback.isCancelled()) break;

                    boolean useThinkingOff = model.contains("flash") && (model.contains("2.5") || model.contains("3."));
                    ApiResult res = sendGeminiBatch(key, model, instruction, filePath, curP, bEnd, canDirect, useThinkingOff);

                    // Retry once without thinkingConfig if model rejects it with HTTP 400
                    if (!res.ok && res.code == 400 && useThinkingOff
                            && res.text.toLowerCase(Locale.US).contains("thinking")) {
                        prefs.addLog("Gemini_AI_Scan", "INFO", "Retrying " + model + " without thinkingConfig");
                        res = sendGeminiBatch(key, model, instruction, filePath, curP, bEnd, canDirect, false);
                    }

                    if (res.ok) {
                        prefs.addLog("Gemini_AI_Scan", "PASS",
                                "K" + slotNum + "/" + model + " (" + curP + "-" + bEnd + ")");
                        if (kIdx > 0) {
                            prefs.addLog("Key_Fallback", "PASS", "Switched to Gemini Key " + slotNum);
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
                        String shortErr = res.text.length() > 100 ? res.text.substring(0, 100) : res.text;
                        prefs.addLog("Gemini_AI_Scan", "FAIL",
                                "K" + slotNum + "/" + model + " Code=" + res.code + " " + shortErr);
                        // Invalid/revoked key -> skip remaining models on this key immediately
                        if (res.code == 401 || res.code == 403) {
                            break;
                        }
                    }
                }
                if (batchDone) break;
            }

            if (!batchDone) break;
        }

        prefs.savePdfProgress(pdfName, totalPages, existingPages);
        return anySuccess;
    }

    private ApiResult sendGeminiBatch(
            String key,
            String model,
            String instruction,
            String filePath,
            int startP,
            int endP,
            boolean directPdf,
            boolean disableThinking
    ) {
        try {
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

            if (disableThinking) {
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

                JSONObject root = new JSONObject(body);
                JSONArray cands = root.optJSONArray("candidates");
                if (cands == null || cands.length() == 0) {
                    return new ApiResult(false, 200, "No candidates in response");
                }
                JSONObject content = cands.getJSONObject(0).optJSONObject("content");
                JSONArray respParts = content != null ? content.optJSONArray("parts") : null;
                if (respParts == null || respParts.length() == 0) {
                    return new ApiResult(false, 200, "Empty content parts (safety block or empty page)");
                }
                String txt = respParts.getJSONObject(0).optString("text", "");
                return new ApiResult(!txt.trim().isEmpty(), 200, txt);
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
        String[] rawParts = rawText.split(Pattern.quote(delim));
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
