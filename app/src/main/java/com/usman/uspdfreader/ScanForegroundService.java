package com.usman.uspdfreader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class ScanForegroundService extends Service {

    public static final String CHANNEL_ID = "us_pdf_reader_work";
    public static final int NOTIF_ID = 1001;

    public static final String ACTION_SCAN_PDF = "com.usman.uspdfreader.ACTION_SCAN_PDF";
    public static final String ACTION_CREATE_PDF_TEXT = "com.usman.uspdfreader.ACTION_CREATE_PDF_TEXT";
    public static final String ACTION_CREATE_PDF_IMAGES = "com.usman.uspdfreader.ACTION_CREATE_PDF_IMAGES";
    public static final String ACTION_CREATE_AUDIO = "com.usman.uspdfreader.ACTION_CREATE_AUDIO";
    public static final String ACTION_CANCEL = "com.usman.uspdfreader.ACTION_CANCEL";

    public static final String BROADCAST_UPDATE = "com.usman.uspdfreader.JOB_UPDATE";
    public static final String BROADCAST_DONE = "com.usman.uspdfreader.JOB_DONE";

    public static final String EXTRA_JOB_TYPE = "job_type";
    public static final String EXTRA_PERCENT = "percent";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_SUCCESS = "success";
    public static final String EXTRA_PDF_NAME = "pdf_name";
    public static final String EXTRA_START_PAGE = "start_page";
    public static final String EXTRA_SAVED_NAME = "saved_name";
    public static final String EXTRA_IS_AUDIO = "is_audio";

    public static volatile boolean isJobRunning = false;
    public static volatile String currentJobType = "";
    public static volatile int currentPercent = 0;
    public static volatile String currentStatusText = "";
    public static volatile String currentPdfName = "";

    private final AtomicBoolean cancelFlag = new AtomicBoolean(false);
    private ExecutorService executor;
    private PrefsManager prefs;
    private PdfScanEngine scanEngine;
    private NotificationManager nm;

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = new PrefsManager(this);
        scanEngine = new PdfScanEngine(this, prefs);
        executor = Executors.newSingleThreadExecutor();
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createChannel();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "US PDF Reader Background Tasks",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Shows progress for PDF scanning, PDF creation, and audio generation");
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String title, String content, int percent, boolean ongoing) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT
        );

        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(content)
                .setContentIntent(pi)
                .setOnlyAlertOnce(true)
                .setOngoing(ongoing);

        if (ongoing) {
            b.setProgress(100, Math.max(0, Math.min(100, percent)), percent <= 0);
            Intent cancelIntent = new Intent(this, ScanForegroundService.class);
            cancelIntent.setAction(ACTION_CANCEL);
            PendingIntent cpi = PendingIntent.getService(
                    this, 1, cancelIntent,
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                            ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                            : PendingIntent.FLAG_UPDATE_CURRENT
            );
            b.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cpi);
        } else {
            b.setAutoCancel(true);
            b.setProgress(0, 0, false);
        }
        return b.build();
    }

    private void startForegroundSafe(Notification notif) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void emitProgress(String jobType, int pct, String status) {
        currentJobType = jobType;
        currentPercent = pct;
        currentStatusText = status;
        prefs.setLastJobStatus(pct + "% | " + status);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification("US PDF Reader", pct + "% • " + status, pct, true));
        }
        Intent i = new Intent(BROADCAST_UPDATE);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_JOB_TYPE, jobType);
        i.putExtra(EXTRA_PERCENT, pct);
        i.putExtra(EXTRA_STATUS, status);
        sendBroadcast(i);
    }

    private void emitDone(String jobType, boolean success, String status, String pdfName, int startPage, String savedName, boolean isAudio) {
        isJobRunning = false;
        currentPercent = success ? 100 : currentPercent;
        currentStatusText = status;
        prefs.setLastJobStatus(status);
        Intent i = new Intent(BROADCAST_DONE);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_JOB_TYPE, jobType);
        i.putExtra(EXTRA_SUCCESS, success);
        i.putExtra(EXTRA_STATUS, status);
        i.putExtra(EXTRA_PDF_NAME, pdfName);
        i.putExtra(EXTRA_START_PAGE, startPage);
        i.putExtra(EXTRA_SAVED_NAME, savedName);
        i.putExtra(EXTRA_IS_AUDIO, isAudio);
        sendBroadcast(i);

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        if (nm != null) {
            nm.notify(NOTIF_ID + 1, buildNotification("US PDF Reader", status, success ? 100 : 0, false));
        }
        stopSelf();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_NOT_STICKY;
        String action = intent.getAction();

        if (ACTION_CANCEL.equals(action)) {
            if (!isJobRunning) {
                stopSelf();
                return START_NOT_STICKY;
            }
            cancelFlag.set(true);
            emitProgress(currentJobType, currentPercent, "Cancelling...");
            return START_NOT_STICKY;
        }

        if (isJobRunning) return START_NOT_STICKY;
        cancelFlag.set(false);
        isJobRunning = true;

        if (ACTION_SCAN_PDF.equals(action)) {
            String path = intent.getStringExtra("pdf_path");
            String name = intent.getStringExtra("pdf_name");
            long size = intent.getLongExtra("pdf_size", 0);
            int total = intent.getIntExtra("total_pages", 1);
            int startP = intent.getIntExtra("start_page", 1);
            int endP = intent.getIntExtra("end_page", total);
            boolean selectAll = intent.getBooleanExtra("select_all", false);
            String mode = prefs.getScanMode();

            currentPdfName = name == null ? "" : name;
            currentJobType = "scan";
            startForegroundSafe(buildNotification("US PDF Reader", "Starting scan...", 0, true));

            executor.execute(() -> {
                TreeMap<Integer, String> pages = prefs.loadPdfProgress(name);
                boolean ok = false;
                String finalMsg;
                try {
                    if ("online".equals(mode)) {
                        ok = scanEngine.scanOnlineGemini(path, name, size, total, startP, endP, selectAll, pages,
                                new PdfScanEngine.ScanCallback() {
                                    @Override
                                    public void onProgress(int pct, String status, int savedCount) {
                                        emitProgress("scan", pct, status);
                                    }

                                    @Override
                                    public boolean isCancelled() {
                                        return cancelFlag.get();
                                    }
                                });
                    } else {
                        ok = scanEngine.scanOffline(path, name, total, startP, endP, pages,
                                new PdfScanEngine.ScanCallback() {
                                    @Override
                                    public void onProgress(int pct, String status, int savedCount) {
                                        emitProgress("scan", pct, status);
                                    }

                                    @Override
                                    public boolean isCancelled() {
                                        return cancelFlag.get();
                                    }
                                });
                    }
                    if (cancelFlag.get()) {
                        finalMsg = "Paused & saved (" + pages.size() + "/" + total + " pages)";
                    } else if (ok) {
                        boolean allDone = true;
                        for (int p = startP; p <= endP; p++) {
                            if (!pages.containsKey(p)) { allDone = false; break; }
                        }
                        finalMsg = allDone
                                ? "100% | Scan complete (" + pages.size() + " pages)"
                                : "Paused (limit reached). Saved " + pages.size() + "/" + total + " pages";
                    } else {
                        finalMsg = "Scan failed. Check Report in Settings.";
                    }
                } catch (Exception e) {
                    prefs.addLog("online".equals(mode) ? "Gemini_AI_Scan" : "Offline_PDF_Read", "FAIL", String.valueOf(e.getMessage()));
                    finalMsg = "Scan error: " + e.getMessage();
                }
                emitDone("scan", ok, finalMsg, name, startP, null, false);
            });

        } else if (ACTION_CREATE_PDF_TEXT.equals(action)) {
            String tempTextPath = intent.getStringExtra("temp_text_path");
            String fileName = intent.getStringExtra("file_name");
            String title = intent.getStringExtra("doc_title");
            currentJobType = "pdf";
            startForegroundSafe(buildNotification("US PDF Reader", "Creating PDF...", 0, true));

            executor.execute(() -> {
                try {
                    String body = readAndDeleteTemp(tempTextPath);
                    PdfCreateAndShareHelper.SavedFileItem saved = PdfCreateAndShareHelper.createPdfFromText(
                            this, fileName, title, body, prefs.getPdfFontSize(), prefs.getPdfPageSize(),
                            new PdfCreateAndShareHelper.ProgressCallback() {
                                @Override
                                public void onProgress(int pct, String status) {
                                    emitProgress("pdf", pct, status);
                                }

                                @Override
                                public boolean isCancelled() {
                                    return cancelFlag.get();
                                }
                            });
                    prefs.addLog("PDF_Creator", "PASS", "Created " + saved.name);
                    emitDone("pdf", true, "PDF saved: " + saved.name, null, 1, saved.name, false);
                } catch (Exception e) {
                    prefs.addLog("PDF_Creator", "FAIL", String.valueOf(e.getMessage()));
                    emitDone("pdf", false, "PDF error: " + e.getMessage(), null, 1, null, false);
                }
            });

        } else if (ACTION_CREATE_PDF_IMAGES.equals(action)) {
            String fileName = intent.getStringExtra("file_name");
            ArrayList<String> uriStrings = intent.getStringArrayListExtra("image_uris");
            currentJobType = "pdf";
            startForegroundSafe(buildNotification("US PDF Reader", "Creating PDF from images...", 0, true));

            executor.execute(() -> {
                try {
                    List<Uri> uris = new ArrayList<>();
                    if (uriStrings != null) {
                        for (String s : uriStrings) uris.add(Uri.parse(s));
                    }
                    PdfCreateAndShareHelper.SavedFileItem saved = PdfCreateAndShareHelper.createPdfFromImages(
                            this, fileName, uris, prefs.getPdfPageSize(),
                            new PdfCreateAndShareHelper.ProgressCallback() {
                                @Override
                                public void onProgress(int pct, String status) {
                                    emitProgress("pdf", pct, status);
                                }

                                @Override
                                public boolean isCancelled() {
                                    return cancelFlag.get();
                                }
                            });
                    prefs.addLog("PDF_Creator", "PASS", "Image PDF created: " + saved.name);
                    emitDone("pdf", true, "PDF saved: " + saved.name, null, 1, saved.name, false);
                } catch (Exception e) {
                    prefs.addLog("PDF_Creator", "FAIL", String.valueOf(e.getMessage()));
                    emitDone("pdf", false, "PDF error: " + e.getMessage(), null, 1, null, false);
                } finally {
                    if (uriStrings != null) {
                        for (String s : uriStrings) {
                            try {
                                Uri u = Uri.parse(s);
                                if ("file".equals(u.getScheme()) && u.getPath() != null) {
                                    File tf = new File(u.getPath());
                                    if (tf.getParentFile() != null && tf.getParentFile().equals(getCacheDir())) {
                                        tf.delete();
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                    }
                }
            });

        } else if (ACTION_CREATE_AUDIO.equals(action)) {
            String tempTextPath = intent.getStringExtra("temp_text_path");
            String fileName = intent.getStringExtra("file_name");
            currentJobType = "audio";
            startForegroundSafe(buildNotification("US PDF Reader", "Generating audio...", 0, true));

            executor.execute(() -> {
                try {
                    String text = readAndDeleteTemp(tempTextPath);
                    PdfCreateAndShareHelper.SavedFileItem saved = TtsAudioHelper.generateAudioFromText(
                            this, fileName, text,
                            prefs.getTtsEngine(), prefs.getTtsLangTag(),
                            prefs.getTtsSpeed(), prefs.getAudioFormat(),
                            new TtsAudioHelper.AudioCallback() {
                                @Override
                                public void onProgress(int pct, String status) {
                                    emitProgress("audio", pct, status);
                                }

                                @Override
                                public boolean isCancelled() {
                                    return cancelFlag.get();
                                }

                                @Override
                                public void onLog(String detail) {
                                    prefs.addLog("Audio_Generator", "INFO", detail);
                                }
                            });
                    prefs.addLog("Audio_Generator", "PASS", "Created " + saved.name);
                    emitDone("audio", true, "Audio saved: " + saved.name, null, 1, saved.name, true);
                } catch (InterruptedException ie) {
                    prefs.addLog("Audio_Generator", "INFO", "Cancelled by user");
                    emitDone("audio", false, "Audio cancelled", null, 1, null, true);
                } catch (Exception e) {
                    prefs.addLog("Audio_Generator", "FAIL", String.valueOf(e.getMessage()));
                    emitDone("audio", false, "Audio error: " + e.getMessage(), null, 1, null, true);
                }
            });
        } else {
            isJobRunning = false;
            stopSelf();
        }

        return START_NOT_STICKY;
    }

    private String readAndDeleteTemp(String path) throws Exception {
        if (path == null) return "";
        File f = new File(path);
        StringBuilder sb = new StringBuilder();
        try (FileInputStream fis = new FileInputStream(f);
             BufferedReader br = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        } finally {
            if (f.exists()) f.delete();
        }
        return sb.toString();
    }

    @Override
    public void onDestroy() {
        cancelFlag.set(true);
        if (executor != null) executor.shutdownNow();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
