package com.usman.uspdfreader;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

public class PrefsManager {

    private static final String PREF_NAME = "US_PDF_Reader_Java_Prefs";
    private static final String KEY_LOGS = "persistent_logs";
    private static final String STATUS_PREFIX = "status_";
    private static final int MAX_LOG_LINES = 100;

    private static final List<String> FEATURE_KEYS = Arrays.asList(
            "Phone_PDF_Scan",
            "Social_PDF_Scan",
            "Offline_PDF_Read",
            "Gemini_AI_Scan",
            "Key_Fallback",
            "Key_Tester",
            "PDF_Creator",
            "Audio_Generator",
            "Copy_And_Export"
    );

    private final Context ctx;
    private final SharedPreferences prefs;
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    public PrefsManager(Context context) {
        this.ctx = context.getApplicationContext();
        this.prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    // Strip whitespace/newlines from pasted API key
    public static String cleanApiKey(String rawKey) {
        if (rawKey == null) return "";
        return rawKey.replaceAll("\\s+", "");
    }

    // ---------------- SCAN MODE & LANGUAGE ----------------
    public String getScanMode() {
        return prefs.getString("scan_mode", "offline"); // "offline" or "online"
    }

    public void setScanMode(String mode) {
        prefs.edit().putString("scan_mode", mode).apply();
    }

    public String getLanguage() {
        return prefs.getString("language", "Default Language");
    }

    public void setLanguage(String lang) {
        prefs.edit().putString("language", lang).apply();
    }

    // ---------------- GEMINI 3 API KEYS ----------------
    public String getGeminiKey(int slot) {
        String key = prefs.getString("key_Gemini_" + slot, "");
        return cleanApiKey(key);
    }

    public void setGeminiKey(int slot, String rawKey) {
        prefs.edit().putString("key_Gemini_" + slot, cleanApiKey(rawKey)).apply();
    }

    public int countGeminiKeys() {
        int c = 0;
        for (int i = 1; i <= 3; i++) {
            if (!getGeminiKey(i).isEmpty()) c++;
        }
        return c;
    }

    public String getGeminiModel() {
        return prefs.getString("model_Gemini", "");
    }

    public void setGeminiModel(String model) {
        prefs.edit().putString("model_Gemini", model == null ? "" : model).apply();
    }

    // ---------------- PDF CREATOR SETTINGS ----------------
    public int getPdfFontSize() {
        return prefs.getInt("pdf_font_size", 12);
    }

    public void setPdfFontSize(int size) {
        prefs.edit().putInt("pdf_font_size", size).apply();
    }

    public String getPdfPageSize() {
        return prefs.getString("pdf_page_size", "A4");
    }

    public void setPdfPageSize(String size) {
        prefs.edit().putString("pdf_page_size", size).apply();
    }

    // ---------------- TTS AUDIO SETTINGS ----------------
    public String getTtsEngine() {
        return prefs.getString("tts_engine", "");
    }

    public void setTtsEngine(String pkg) {
        prefs.edit().putString("tts_engine", pkg == null ? "" : pkg).apply();
    }

    public String getTtsLangTag() {
        return prefs.getString("tts_lang_tag", "");
    }

    public void setTtsLangTag(String tag) {
        prefs.edit().putString("tts_lang_tag", tag == null ? "" : tag).apply();
    }

    public float getTtsSpeed() {
        return prefs.getFloat("tts_speed", 1.0f);
    }

    public void setTtsSpeed(float speed) {
        prefs.edit().putFloat("tts_speed", speed).apply();
    }

    public String getAudioFormat() {
        return prefs.getString("audio_format", "m4a");
    }

    public void setAudioFormat(String fmt) {
        prefs.edit().putString("audio_format", fmt).apply();
    }

    // ---------------- LAST ACTIVE PDF STATE ----------------
    public void setLastPdf(String path, String name, long size, int pages) {
        prefs.edit()
                .putString("last_pdf_path", path == null ? "" : path)
                .putString("last_pdf_name", name == null ? "" : name)
                .putLong("last_pdf_size", size)
                .putInt("last_pdf_pages", pages)
                .apply();
    }

    public String getLastPdfPath() {
        return prefs.getString("last_pdf_path", "");
    }

    public String getLastPdfName() {
        return prefs.getString("last_pdf_name", "");
    }

    public long getLastPdfSize() {
        return prefs.getLong("last_pdf_size", 0L);
    }

    public int getLastPdfPages() {
        return prefs.getInt("last_pdf_pages", 0);
    }

    public void setLastJobStatus(String text) {
        prefs.edit().putString("last_job_status", text == null ? "" : text).apply();
    }

    public String getLastJobStatus() {
        return prefs.getString("last_job_status", "");
    }

    // ---------------- PER-PDF AUTO-SAVE & RESUME ----------------
    public File getProgressFile(String pdfName) {
        String safe = (pdfName == null ? "pdf" : pdfName).replaceAll("[^a-zA-Z0-9._-]", "_");
        return new File(ctx.getFilesDir(), "us_pdf_progress_" + safe + ".json");
    }

    public synchronized void savePdfProgress(String pdfName, int totalPages, Map<Integer, String> pages) {
        if (pdfName == null || pdfName.isEmpty()) return;
        try {
            JSONObject root = new JSONObject();
            root.put("name", pdfName);
            root.put("total", totalPages);
            JSONObject pagesObj = new JSONObject();
            for (Map.Entry<Integer, String> e : pages.entrySet()) {
                pagesObj.put(String.valueOf(e.getKey()), e.getValue());
            }
            root.put("pages", pagesObj);

            File outFile = getProgressFile(pdfName);
            try (FileOutputStream fos = new FileOutputStream(outFile);
                 OutputStreamWriter osw = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                osw.write(root.toString());
                osw.flush();
            }
        } catch (Exception e) {
            addLog("Offline_PDF_Read", "FAIL", "Progress save err: " + e.getMessage());
        }
    }

    public synchronized TreeMap<Integer, String> loadPdfProgress(String pdfName) {
        TreeMap<Integer, String> result = new TreeMap<>();
        if (pdfName == null || pdfName.isEmpty()) return result;
        File f = getProgressFile(pdfName);
        if (!f.exists()) return result;
        try (FileInputStream fis = new FileInputStream(f);
             BufferedReader br = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            JSONObject root = new JSONObject(sb.toString());
            JSONObject pagesObj = root.optJSONObject("pages");
            if (pagesObj != null) {
                Iterator<String> it = pagesObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    try {
                        int p = Integer.parseInt(k);
                        result.put(p, pagesObj.optString(k, ""));
                    } catch (NumberFormatException ignored) {}
                }
            }
        } catch (Exception e) {
            addLog("Offline_PDF_Read", "FAIL", "Progress load err: " + e.getMessage());
        }
        return result;
    }

    public synchronized List<File> listProgressFiles() {
        List<File> list = new ArrayList<>();
        File[] files = ctx.getFilesDir().listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.getName().startsWith("us_pdf_progress_") && f.getName().endsWith(".json")) {
                    list.add(f);
                }
            }
        }
        return list;
    }

    public synchronized boolean deletePdfProgress(String pdfName) {
        File f = getProgressFile(pdfName);
        return f.exists() && f.delete();
    }

    // ---------------- PERSISTENT DIAGNOSTIC LOGS & FEATURE STATUS ----------------
    private List<String> readLogsInternal() {
        List<String> list = new ArrayList<>();
        String saved = prefs.getString(KEY_LOGS, "");
        if (!saved.isEmpty()) {
            String[] lines = saved.split("\\n");
            Collections.addAll(list, lines);
        }
        return list;
    }

    public synchronized void addLog(String feature, String status, String detail) {
        SharedPreferences.Editor ed = prefs.edit();
        if (feature != null && FEATURE_KEYS.contains(feature)
                && ("PASS".equals(status) || "FAIL".equals(status))) {
            ed.putString(STATUS_PREFIX + feature, status);
        }

        List<String> logs = readLogsInternal();
        String safeDetail = (detail == null ? "" : detail).replace("\n", " ").replace("\r", " ");
        String entry = "[" + timeFmt.format(new Date()) + "] [" + status + "] "
                + (feature == null ? "INFO" : feature) + ": " + safeDetail;
        logs.add(entry);
        while (logs.size() > MAX_LOG_LINES) logs.remove(0);

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < logs.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(logs.get(i));
        }
        ed.putString(KEY_LOGS, sb.toString());
        ed.apply();
    }

    public synchronized void clearLogs() {
        SharedPreferences.Editor ed = prefs.edit();
        ed.putString(KEY_LOGS, "");
        for (String key : FEATURE_KEYS) {
            ed.remove(STATUS_PREFIX + key);
        }
        ed.apply();
    }

    public synchronized String buildReport(String pdfName, long pdfSize, int totalPages, int savedCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== US PDF READER (JAVA v1.1) REPORT ===\n");
        sb.append("Android SDK: ").append(Build.VERSION.SDK_INT).append(" | ABI: arm64-v8a\n");
        sb.append("Mode: ").append(getScanMode().toUpperCase(Locale.US)).append("\n");
        sb.append("Gemini Model: ").append(getGeminiModel().isEmpty() ? "Auto" : getGeminiModel())
                .append(" | Keys: ").append(countGeminiKeys()).append("/3\n");
        sb.append("AI Language: ").append(getLanguage()).append("\n");
        sb.append("TTS Engine: ").append(getTtsEngine().isEmpty() ? "System Default" : getTtsEngine())
                .append(" | Voice: ").append(getTtsLangTag().isEmpty() ? "System Default" : getTtsLangTag())
                .append(" | ").append(getAudioFormat().toUpperCase(Locale.US))
                .append(" ").append(getTtsSpeed()).append("x\n");
        sb.append("PDF: ").append(pdfName == null || pdfName.isEmpty() ? "None" : pdfName)
                .append(" (").append(String.format(Locale.US, "%.2f MB", pdfSize / (1024.0 * 1024.0)))
                .append(", Pages: ").append(totalPages)
                .append(", Saved: ").append(savedCount).append(")\n\n");

        sb.append("--- FEATURE STATUS ---\n");
        for (String key : FEATURE_KEYS) {
            sb.append(key).append(": ").append(prefs.getString(STATUS_PREFIX + key, "Not Tested")).append("\n");
        }
        sb.append("\n--- PERSISTENT LOGS ---\n");
        List<String> logs = readLogsInternal();
        if (logs.isEmpty()) {
            sb.append("No logs yet.\n");
        } else {
            for (String l : logs) sb.append(l).append("\n");
        }
        return sb.toString();
    }
}
