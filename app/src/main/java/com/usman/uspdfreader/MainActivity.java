package com.usman.uspdfreader;

import android.Manifest;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    // Safe clipboard ceiling to avoid Android TransactionTooLargeException (~1 MB Binder pool)
    private static final int MAX_CLIPBOARD_BYTES = 400_000;

    private PrefsManager prefs;
    private PdfScanEngine scanEngine;
    private ExecutorService uiBgExecutor;

    // PDF State
    private String selectedPdfPath = "";
    private String selectedPdfName = "";
    private long selectedPdfSize = 0;
    private int totalPdfPages = 0;
    private TreeMap<Integer, String> scannedPages = new TreeMap<>();
    private List<Integer> scannedPageOrder = new ArrayList<>();
    private int currentViewIdx = 0;

    // UI References
    private LinearLayout rootLayout;
    private TextView titleView, statusView;
    private TextView mainInfoText, resultText, reportTextView, activeModelText, createCharCountText;
    private ScrollView mainScroll, resultScroll, createScroll, settingsScroll, reportScroll;
    private LinearLayout mainBar, resultBar, createBar, settingsBar, filesBar, reportBar;
    private Button btnSelect, btnScan, btnCreate, btnSettings;
    private Button btnPrev, btnNext, btnCopy, btnAudio, btnResultBack;
    private Button btnModeToggle, btnModels, btnLanguage, btnPdfSettings, btnTtsSettings;
    private EditText createNameEt, createTitleEt, createBodyEt;
    private ListView filesListView;
    private String activeFilesTab = "docs"; // "docs", "audio", "cache"
    private String currentScreen = "main";
    private final List<PdfCreateAndShareHelper.SavedFileItem> currentFileItems = new ArrayList<>();

    private final String[] languagesList = {
            "Default Language", "Urdu (اردو)", "English", "Arabic (العربية)", "Hindi (हिन्दी)",
            "Punjabi (پنجابی)", "Pashto (پښتو)", "Sindhi (سنڌي)", "Saraiki (سرائیکی)", "Balochi (بلوچی)",
            "Persian (فارسی)", "Turkish (Türkçe)", "Bengali (বাংলা)", "Spanish (Español)", "French (Français)",
            "German (Deutsch)", "Russian (Русский)", "Chinese Simplified (简体中文)", "Japanese (日本語)", "Korean (한국어)"
    };

    // File Pickers
    private ActivityResultLauncher<Intent> pdfPickerLauncher;
    private ActivityResultLauncher<Intent> txtPickerLauncher;
    private ActivityResultLauncher<Intent> imgPickerLauncher;

    // Background Service Broadcast Receiver
    private final BroadcastReceiver serviceReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ScanForegroundService.BROADCAST_UPDATE.equals(action)) {
                int pct = intent.getIntExtra(ScanForegroundService.EXTRA_PERCENT, 0);
                String st = intent.getStringExtra(ScanForegroundService.EXTRA_STATUS);
                setStatus(pct + "% | " + (st == null ? "Working..." : st), false);
                setJobButtonsDisabled(true);
            } else if (ScanForegroundService.BROADCAST_DONE.equals(action)) {
                setJobButtonsDisabled(false);
                String jobType = intent.getStringExtra(ScanForegroundService.EXTRA_JOB_TYPE);
                boolean ok = intent.getBooleanExtra(ScanForegroundService.EXTRA_SUCCESS, false);
                String st = intent.getStringExtra(ScanForegroundService.EXTRA_STATUS);
                String pdfName = intent.getStringExtra(ScanForegroundService.EXTRA_PDF_NAME);
                int startPage = intent.getIntExtra(ScanForegroundService.EXTRA_START_PAGE, 1);

                setStatus(st == null ? "Done" : st, true);
                announce(st == null ? "Completed" : st);

                if ("scan".equals(jobType) && pdfName != null && !pdfName.isEmpty()) {
                    loadSavedPagesIntoMemory(pdfName);
                    refreshMainInfo();
                    if (ok && !scannedPageOrder.isEmpty()) {
                        for (int i = 0; i < scannedPageOrder.size(); i++) {
                            if (scannedPageOrder.get(i) == startPage) {
                                currentViewIdx = i;
                                break;
                            }
                        }
                        showScreen("result");
                        refreshResultPage();
                    }
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new PrefsManager(this);
        scanEngine = new PdfScanEngine(this, prefs);
        uiBgExecutor = Executors.newSingleThreadExecutor();

        setupActivityResultLaunchers();
        buildUi();
        requestEssentialPermissions();

        // Restore last selected PDF & saved progress
        String lastPath = prefs.getLastPdfPath();
        String lastName = prefs.getLastPdfName();
        if (!lastPath.isEmpty() && new File(lastPath).exists()) {
            selectedPdfPath = lastPath;
            selectedPdfName = lastName;
            selectedPdfSize = prefs.getLastPdfSize();
            totalPdfPages = prefs.getLastPdfPages();
            if (totalPdfPages <= 0) totalPdfPages = scanEngine.getPdfPageCount(selectedPdfPath);
            loadSavedPagesIntoMemory(selectedPdfName);
            refreshMainInfo();
        }

        // Restore live running status if user minimized/backed out during a background task
        syncServiceUiState();

        IntentFilter filter = new IntentFilter();
        filter.addAction(ScanForegroundService.BROADCAST_UPDATE);
        filter.addAction(ScanForegroundService.BROADCAST_DONE);
        ContextCompat.registerReceiver(this, serviceReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);

        // Phone Back button handles sub-screen navigation and exiting cleanly (no separate Close button)
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if ("files".equals(currentScreen) || "report".equals(currentScreen)) {
                    showScreen("settings");
                } else if (!"main".equals(currentScreen)) {
                    showScreen("main");
                } else {
                    if (ScanForegroundService.isJobRunning) {
                        announce("Closed. Task continues in background.");
                    }
                    finish();
                }
            }
        });

        announce("US PDF Reader opened");
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncServiceUiState();
        if (!ScanForegroundService.isJobRunning && !selectedPdfName.isEmpty()) {
            loadSavedPagesIntoMemory(selectedPdfName);
            refreshMainInfo();
        }
    }

    private void syncServiceUiState() {
        if (ScanForegroundService.isJobRunning) {
            setJobButtonsDisabled(true);
            setStatus(ScanForegroundService.currentPercent + "% | " + ScanForegroundService.currentStatusText, false);
        } else {
            setJobButtonsDisabled(false);
            if ("main".equals(currentScreen)) {
                if (!selectedPdfName.isEmpty()) {
                    setStatus(selectedPdfName + " | Pages: " + totalPdfPages, false);
                } else if (!prefs.getLastJobStatus().isEmpty()) {
                    setStatus(prefs.getLastJobStatus(), false);
                } else {
                    setStatus("Ready", false);
                }
            }
        }
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(serviceReceiver); } catch (Exception ignored) {}
        if (uiBgExecutor != null) uiBgExecutor.shutdownNow();
        super.onDestroy();
    }

    private void setupActivityResultLaunchers() {
        pdfPickerLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
            if (res.getResultCode() == RESULT_OK && res.getData() != null && res.getData().getData() != null) {
                Uri uri = res.getData().getData();
                setStatus("Loading PDF...", false);
                uiBgExecutor.execute(() -> {
                    try {
                        String localPath = PdfCreateAndShareHelper.copyUriToTempFile(this, uri, ".pdf");
                        File f = new File(localPath);
                        String displayName = queryDisplayName(uri, f.getName());
                        int pages = scanEngine.getPdfPageCount(localPath);
                        runOnUiThread(() -> setSelectedPdf(localPath, displayName, f.length(), pages));
                    } catch (Exception e) {
                        runOnUiThread(() -> announce("Error opening PDF: " + e.getMessage()));
                    }
                });
            }
        });

        txtPickerLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
            if (res.getResultCode() == RESULT_OK && res.getData() != null && res.getData().getData() != null) {
                Uri uri = res.getData().getData();
                uiBgExecutor.execute(() -> {
                    try {
                        String txt = PdfCreateAndShareHelper.readTextFromUri(this, uri);
                        String name = queryDisplayName(uri, "document");
                        runOnUiThread(() -> {
                            createBodyEt.setText(txt);
                            if (createNameEt.getText().toString().trim().isEmpty()) {
                                createNameEt.setText(name.replaceAll("(?i)\\.txt$", ""));
                            }
                            announce("Text imported (" + txt.length() + " chars)");
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> announce("Import failed: " + e.getMessage()));
                    }
                });
            }
        });

        imgPickerLauncher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
            if (res.getResultCode() == RESULT_OK && res.getData() != null) {
                Intent data = res.getData();
                ArrayList<String> uriStrings = new ArrayList<>();
                if (data.getClipData() != null) {
                    ClipData cd = data.getClipData();
                    for (int i = 0; i < cd.getItemCount(); i++) {
                        uriStrings.add(cd.getItemAt(i).getUri().toString());
                    }
                } else if (data.getData() != null) {
                    uriStrings.add(data.getData().toString());
                }
                if (uriStrings.isEmpty()) return;
                String name = createNameEt.getText().toString().trim();
                if (name.isEmpty()) name = "US_Images_" + System.currentTimeMillis();
                final String finalImgName = name;
                setStatus("Preparing " + uriStrings.size() + " images...", false);
                uiBgExecutor.execute(() -> {
                    ArrayList<String> localUris = new ArrayList<>();
                    for (String us : uriStrings) {
                        try {
                            String lp = PdfCreateAndShareHelper.copyUriToTempFile(this, Uri.parse(us), ".jpg");
                            localUris.add(Uri.fromFile(new File(lp)).toString());
                        } catch (Exception ignored) {}
                    }
                    runOnUiThread(() -> {
                        if (localUris.isEmpty()) {
                            announce("Could not read selected images");
                            setStatus("Ready", false);
                        } else {
                            startImagesToPdfService(finalImgName, localUris);
                        }
                    });
                });
            }
        });
    }

    private String queryDisplayName(Uri uri, String fallback) {
        try (Cursor c = getContentResolver().query(uri, new String[]{"_display_name"}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex("_display_name");
                if (idx >= 0 && c.getString(idx) != null) return c.getString(idx);
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    private void requestEssentialPermissions() {
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (Build.VERSION.SDK_INT <= 32) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (Build.VERSION.SDK_INT <= 29) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }
        if (!perms.isEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toArray(new String[0]), 101);
        }
    }

    private void announce(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        if (rootLayout != null) {
            rootLayout.announceForAccessibility(msg);
        }
    }

    private void setStatus(String msg, boolean focusNow) {
        statusView.setText("Status: " + msg);
        if (focusNow) {
            statusView.requestFocus();
            statusView.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
        }
    }

    private void setJobButtonsDisabled(boolean busy) {
        btnSelect.setEnabled(!busy);
        btnScan.setEnabled(!busy);
        btnCreate.setEnabled(!busy);
        // Settings remains active at all times
    }

    private Button makeBtn(String text, String desc, float weight) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13f);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setPadding(8, 22, 8, 22);
        b.setContentDescription(desc);
        if (weight > 0) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
            lp.setMargins(4, 4, 4, 4);
            b.setLayoutParams(lp);
        } else {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 8, 0, 8);
            b.setLayoutParams(lp);
        }
        return b;
    }

    // ---------------- BUILD CLEAN BOTTOM-LOCKED UI ----------------
    private void buildUi() {
        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setPadding(20, 24, 20, 14);
        rootLayout.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 1. TOP HEADER
        titleView = new TextView(this);
        titleView.setText("US PDF Reader");
        titleView.setTextSize(20);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setGravity(Gravity.CENTER);
        rootLayout.addView(titleView);

        statusView = new TextView(this);
        statusView.setText("Status: Ready");
        statusView.setTextSize(15);
        statusView.setPadding(8, 10, 8, 14);
        statusView.setGravity(Gravity.CENTER);
        statusView.setFocusable(true);
        statusView.setFocusableInTouchMode(true);
        statusView.setOnClickListener(v -> {
            if (ScanForegroundService.isJobRunning) {
                new AlertDialog.Builder(this)
                        .setTitle("Task Running")
                        .setMessage(ScanForegroundService.currentPercent + "% • " + ScanForegroundService.currentStatusText)
                        .setPositiveButton("Cancel Task", (d, w) -> {
                            Intent ci = new Intent(this, ScanForegroundService.class);
                            ci.setAction(ScanForegroundService.ACTION_CANCEL);
                            startService(ci);
                        })
                        .setNegativeButton("Keep Running", null)
                        .show();
            }
        });
        rootLayout.addView(statusView);

        // 2. MIDDLE FLEXIBLE AREA
        FrameLayout middle = new FrameLayout(this);
        middle.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));
        rootLayout.addView(middle);

        // 2A. MAIN SCREEN (Clean - No Welcome Text)
        mainScroll = new ScrollView(this);
        mainInfoText = new TextView(this);
        mainInfoText.setText("");
        mainInfoText.setTextSize(16);
        mainInfoText.setPadding(14, 14, 14, 14);
        mainScroll.addView(mainInfoText);

        // 2B. RESULT SCREEN
        resultScroll = new ScrollView(this);
        resultScroll.setVisibility(View.GONE);
        resultText = new TextView(this);
        resultText.setTextSize(16);
        resultText.setTextIsSelectable(true);
        resultText.setPadding(14, 14, 14, 14);
        resultScroll.addView(resultText);

        // 2C. CREATE SCREEN (Text -> PDF / Audio + Images -> PDF)
        createScroll = new ScrollView(this);
        createScroll.setVisibility(View.GONE);
        LinearLayout createLayout = new LinearLayout(this);
        createLayout.setOrientation(LinearLayout.VERTICAL);
        createLayout.setPadding(10, 8, 10, 8);

        createNameEt = new EditText(this);
        createNameEt.setHint("File Name (e.g. My Notes)");
        createNameEt.setSingleLine(true);
        createLayout.addView(createNameEt);

        createTitleEt = new EditText(this);
        createTitleEt.setHint("Heading (Optional)");
        createTitleEt.setSingleLine(true);
        createLayout.addView(createTitleEt);

        LinearLayout createToolsRow = new LinearLayout(this);
        createToolsRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnPaste = makeBtn("Paste", "Paste text from clipboard", 1f);
        Button btnImportTxt = makeBtn("Import", "Import .txt file", 1f);
        Button btnImagesPdf = makeBtn("Images", "Create PDF from Images", 1f);
        Button btnClearCreate = makeBtn("Clear", "Clear text", 1f);
        createToolsRow.addView(btnPaste);
        createToolsRow.addView(btnImportTxt);
        createToolsRow.addView(btnImagesPdf);
        createToolsRow.addView(btnClearCreate);
        createLayout.addView(createToolsRow);

        createCharCountText = new TextView(this);
        createCharCountText.setText("Characters: 0");
        createCharCountText.setTextSize(13);
        createCharCountText.setPadding(6, 4, 6, 6);
        createLayout.addView(createCharCountText);

        createBodyEt = new EditText(this);
        createBodyEt.setHint("Paste or type text here...");
        createBodyEt.setGravity(Gravity.TOP | Gravity.START);
        createBodyEt.setMinLines(10);
        createBodyEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        createBodyEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                createCharCountText.setText("Characters: " + s.length());
            }
        });
        createLayout.addView(createBodyEt);
        createScroll.addView(createLayout);

        btnPaste.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                createBodyEt.setText(cs);
                announce("Pasted " + cs.length() + " characters");
            } else {
                announce("Clipboard is empty");
            }
        });
        btnImportTxt.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("text/plain");
            txtPickerLauncher.launch(i);
        });
        btnImagesPdf.setOnClickListener(v -> {
            if (ScanForegroundService.isJobRunning) {
                announce("Another task is running");
                return;
            }
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            imgPickerLauncher.launch(i);
        });
        btnClearCreate.setOnClickListener(v -> {
            createBodyEt.setText("");
            announce("Text cleared");
        });

        // 2D. SETTINGS SCREEN (Clean, Simple, Gemini-only!)
        settingsScroll = new ScrollView(this);
        settingsScroll.setVisibility(View.GONE);
        LinearLayout settingsLayout = new LinearLayout(this);
        settingsLayout.setOrientation(LinearLayout.VERTICAL);
        settingsLayout.setPadding(8, 8, 8, 8);

        btnModeToggle = makeBtn(getModeButtonLabel(), "Switch Offline or Online Gemini Mode", 0);
        btnModeToggle.setOnClickListener(v -> {
            String next = "offline".equals(prefs.getScanMode()) ? "online" : "offline";
            prefs.setScanMode(next);
            btnModeToggle.setText(getModeButtonLabel());
            announce("offline".equals(next) ? "Offline mode" : "Online Gemini mode");
        });
        settingsLayout.addView(btnModeToggle);

        Button btnGeminiKeys = makeBtn("Gemini Keys", "Manage 3 Gemini API Keys", 0);
        btnGeminiKeys.setOnClickListener(v -> openGeminiKeysDialog());
        settingsLayout.addView(btnGeminiKeys);

        btnModels = makeBtn("Models", "Fetch live Gemini models", 0);
        btnModels.setOnClickListener(v -> fetchAndChooseModel());
        settingsLayout.addView(btnModels);

        activeModelText = new TextView(this);
        activeModelText.setText("Model: " + displayGeminiModel());
        activeModelText.setTextSize(13.5f);
        activeModelText.setPadding(12, 0, 12, 8);
        settingsLayout.addView(activeModelText);

        btnLanguage = makeBtn("Language: " + prefs.getLanguage(), "Translation language for Online Gemini mode", 0);
        btnLanguage.setOnClickListener(v -> openLanguageDialog());
        settingsLayout.addView(btnLanguage);

        btnPdfSettings = makeBtn("PDF Options: " + prefs.getPdfPageSize() + " / " + prefs.getPdfFontSize() + "pt", "PDF page size and font size", 0);
        btnPdfSettings.setOnClickListener(v -> openPdfOptionsDialog());
        settingsLayout.addView(btnPdfSettings);

        btnTtsSettings = makeBtn("Audio TTS: " + prefs.getAudioFormat().toUpperCase(Locale.US) + " / " + prefs.getTtsSpeed() + "x", "Configure TTS engine, voice, speed and format", 0);
        btnTtsSettings.setOnClickListener(v -> openTtsSettingsDialog());
        settingsLayout.addView(btnTtsSettings);

        Button btnSavedFiles = makeBtn("Saved Files", "Open, share, or delete saved Docs, Audio, and Cache", 0);
        btnSavedFiles.setOnClickListener(v -> {
            activeFilesTab = "docs";
            showScreen("files");
            loadFilesTab();
        });
        settingsLayout.addView(btnSavedFiles);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Button btnAllFilesPerm = makeBtn("Storage Access", "Grant folder access for WhatsApp and Telegram PDFs", 0);
            btnAllFilesPerm.setOnClickListener(v -> openAllFilesAccessSettings());
            settingsLayout.addView(btnAllFilesPerm);
        }
        settingsScroll.addView(settingsLayout);

        // 2E. FILES SCREEN (Open / Play / Share / Delete - direct ListView)
        filesListView = new ListView(this);
        filesListView.setVisibility(View.GONE);
        filesListView.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos >= 0 && pos < currentFileItems.size()) {
                openFileActionDialog(currentFileItems.get(pos));
            }
        });

        // 2F. REPORT SCREEN
        reportScroll = new ScrollView(this);
        reportScroll.setVisibility(View.GONE);
        reportTextView = new TextView(this);
        reportTextView.setTextSize(13);
        reportTextView.setTextIsSelectable(true);
        reportTextView.setPadding(12, 12, 12, 12);
        reportScroll.addView(reportTextView);

        middle.addView(mainScroll);
        middle.addView(resultScroll);
        middle.addView(createScroll);
        middle.addView(settingsScroll);
        middle.addView(filesListView);
        middle.addView(reportScroll);

        // 3. FIXED BOTTOM ACTION BARS
        FrameLayout bottom = new FrameLayout(this);
        bottom.setPadding(0, 10, 0, 0);
        rootLayout.addView(bottom);

        // 3A. MAIN BAR (4 simple buttons; Back/Home exits/minimizes)
        mainBar = new LinearLayout(this);
        mainBar.setOrientation(LinearLayout.HORIZONTAL);
        btnSelect = makeBtn("Select", "Select PDF File", 1f);
        btnScan = makeBtn("Scan", "Scan PDF", 1f);
        btnCreate = makeBtn("Create", "Create PDF or Audio", 1f);
        btnSettings = makeBtn("Settings", "Open Settings", 1f);
        mainBar.addView(btnSelect);
        mainBar.addView(btnScan);
        mainBar.addView(btnCreate);
        mainBar.addView(btnSettings);

        // 3B. RESULT BAR: Prev | Next | Copy | Audio | Back
        resultBar = new LinearLayout(this);
        resultBar.setOrientation(LinearLayout.HORIZONTAL);
        resultBar.setVisibility(View.GONE);
        btnPrev = makeBtn("Prev", "Previous Page", 1f);
        btnNext = makeBtn("Next", "Next Page", 1f);
        btnCopy = makeBtn("Copy", "Copy or Save Text", 1f);
        btnAudio = makeBtn("Audio", "Generate Audio", 1f);
        btnResultBack = makeBtn("Back", "Back to Main", 1f);
        resultBar.addView(btnPrev);
        resultBar.addView(btnNext);
        resultBar.addView(btnCopy);
        resultBar.addView(btnAudio);
        resultBar.addView(btnResultBack);

        // 3C. CREATE BAR: Make PDF | Make Audio | Back
        createBar = new LinearLayout(this);
        createBar.setOrientation(LinearLayout.HORIZONTAL);
        createBar.setVisibility(View.GONE);
        Button btnMakePdf = makeBtn("Make PDF", "Create PDF from Text", 1f);
        Button btnMakeAudio = makeBtn("Make Audio", "Generate Audio from Text", 1f);
        Button btnCreateBack = makeBtn("Back", "Back to Main", 1f);
        createBar.addView(btnMakePdf);
        createBar.addView(btnMakeAudio);
        createBar.addView(btnCreateBack);

        // 3D. SETTINGS BAR: Report | Back
        settingsBar = new LinearLayout(this);
        settingsBar.setOrientation(LinearLayout.HORIZONTAL);
        settingsBar.setVisibility(View.GONE);
        Button btnReport = makeBtn("Report", "Open Error Report", 1f);
        Button btnSettingsBack = makeBtn("Back", "Back to Main", 1f);
        settingsBar.addView(btnReport);
        settingsBar.addView(btnSettingsBack);

        // 3E. FILES BAR: Docs | Audio | Cache | Back
        filesBar = new LinearLayout(this);
        filesBar.setOrientation(LinearLayout.HORIZONTAL);
        filesBar.setVisibility(View.GONE);
        Button btnTabDocs = makeBtn("Docs", "Show saved PDF and TXT files", 1f);
        Button btnTabAudio = makeBtn("Audio", "Show saved audio files", 1f);
        Button btnTabCache = makeBtn("Cache", "Show saved scan progress", 1f);
        Button btnFilesBack = makeBtn("Back", "Back to Settings", 1f);
        filesBar.addView(btnTabDocs);
        filesBar.addView(btnTabAudio);
        filesBar.addView(btnTabCache);
        filesBar.addView(btnFilesBack);

        // 3F. REPORT BAR: Copy | Clear | Back
        reportBar = new LinearLayout(this);
        reportBar.setOrientation(LinearLayout.HORIZONTAL);
        reportBar.setVisibility(View.GONE);
        Button btnCopyReport = makeBtn("Copy", "Copy Report", 1f);
        Button btnClearLogs = makeBtn("Clear", "Clear Logs", 1f);
        Button btnReportBack = makeBtn("Back", "Back to Settings", 1f);
        reportBar.addView(btnCopyReport);
        reportBar.addView(btnClearLogs);
        reportBar.addView(btnReportBack);

        bottom.addView(mainBar);
        bottom.addView(resultBar);
        bottom.addView(createBar);
        bottom.addView(settingsBar);
        bottom.addView(filesBar);
        bottom.addView(reportBar);

        setContentView(rootLayout);

        // Click Listeners
        btnSelect.setOnClickListener(v -> openSelectSourceDialog());
        btnScan.setOnClickListener(v -> openScanOptionsDialog());
        btnCreate.setOnClickListener(v -> showScreen("create"));
        btnSettings.setOnClickListener(v -> showScreen("settings"));

        btnPrev.setOnClickListener(v -> {
            if (currentViewIdx > 0) {
                currentViewIdx--;
                refreshResultPage();
                announce("Page " + scannedPageOrder.get(currentViewIdx));
            }
        });
        btnNext.setOnClickListener(v -> {
            if (currentViewIdx < scannedPageOrder.size() - 1) {
                currentViewIdx++;
                refreshResultPage();
                announce("Page " + scannedPageOrder.get(currentViewIdx));
            }
        });
        btnCopy.setOnClickListener(v -> openCopyMenuDialog());
        btnAudio.setOnClickListener(v -> openResultAudioDialog());
        btnResultBack.setOnClickListener(v -> showScreen("main"));

        btnMakePdf.setOnClickListener(v -> startTextToPdfFromCreate());
        btnMakeAudio.setOnClickListener(v -> startTextToAudioFromCreate());
        btnCreateBack.setOnClickListener(v -> showScreen("main"));

        btnReport.setOnClickListener(v -> showScreen("report"));
        btnSettingsBack.setOnClickListener(v -> showScreen("main"));

        btnTabDocs.setOnClickListener(v -> { activeFilesTab = "docs"; loadFilesTab(); });
        btnTabAudio.setOnClickListener(v -> { activeFilesTab = "audio"; loadFilesTab(); });
        btnTabCache.setOnClickListener(v -> { activeFilesTab = "cache"; loadFilesTab(); });
        btnFilesBack.setOnClickListener(v -> showScreen("settings"));

        btnCopyReport.setOnClickListener(v -> {
            String rep = prefs.buildReport(selectedPdfName, selectedPdfSize, totalPdfPages, scannedPageOrder.size());
            if (copyToClipboardSafe("US PDF Report", rep)) {
                announce("Report copied");
            } else {
                announce("Could not copy report");
            }
        });
        btnClearLogs.setOnClickListener(v -> {
            prefs.clearLogs();
            reportTextView.setText(prefs.buildReport(selectedPdfName, selectedPdfSize, totalPdfPages, scannedPageOrder.size()));
            announce("Logs cleared");
        });
        btnReportBack.setOnClickListener(v -> showScreen("settings"));
    }

    private String getModeButtonLabel() {
        return "offline".equals(prefs.getScanMode()) ? "Mode: Offline" : "Mode: Online (Gemini)";
    }

    private String displayGeminiModel() {
        String m = prefs.getGeminiModel();
        return m.isEmpty() ? "Auto" : m;
    }

    private void showScreen(String name) {
        currentScreen = name;
        mainScroll.setVisibility("main".equals(name) ? View.VISIBLE : View.GONE);
        mainBar.setVisibility("main".equals(name) ? View.VISIBLE : View.GONE);

        resultScroll.setVisibility("result".equals(name) ? View.VISIBLE : View.GONE);
        resultBar.setVisibility("result".equals(name) ? View.VISIBLE : View.GONE);

        createScroll.setVisibility("create".equals(name) ? View.VISIBLE : View.GONE);
        createBar.setVisibility("create".equals(name) ? View.VISIBLE : View.GONE);

        settingsScroll.setVisibility("settings".equals(name) ? View.VISIBLE : View.GONE);
        settingsBar.setVisibility("settings".equals(name) ? View.VISIBLE : View.GONE);

        filesListView.setVisibility("files".equals(name) ? View.VISIBLE : View.GONE);
        filesBar.setVisibility("files".equals(name) ? View.VISIBLE : View.GONE);

        reportScroll.setVisibility("report".equals(name) ? View.VISIBLE : View.GONE);
        reportBar.setVisibility("report".equals(name) ? View.VISIBLE : View.GONE);

        if ("result".equals(name)) {
            titleView.setText("Result");
            announce("Result opened");
        } else if ("create".equals(name)) {
            titleView.setText("Create PDF / Audio");
            announce("Create opened");
        } else if ("settings".equals(name)) {
            titleView.setText("Settings");
            if (!ScanForegroundService.isJobRunning) {
                setStatus("offline".equals(prefs.getScanMode()) ? "Mode: Offline" : "Mode: Online (Gemini)", false);
            }
            announce("Settings opened");
        } else if ("files".equals(name)) {
            titleView.setText("Saved Files");
            announce("Saved files opened");
        } else if ("report".equals(name)) {
            titleView.setText("Report");
            reportTextView.setText(prefs.buildReport(selectedPdfName, selectedPdfSize, totalPdfPages, scannedPageOrder.size()));
            announce("Report opened");
        } else {
            titleView.setText("US PDF Reader");
            if (!ScanForegroundService.isJobRunning) {
                setStatus(selectedPdfName.isEmpty() ? "Ready" : (selectedPdfName + " | Pages: " + totalPdfPages), false);
            }
            announce("Main screen");
        }
    }

    // ---------------- PDF SELECTION ----------------
    private void openSelectSourceDialog() {
        String[] options = {"Phone Storage", "WhatsApp / Telegram", "Browse File"};
        new AlertDialog.Builder(this)
                .setTitle("Select PDF")
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        setStatus("Scanning phone PDFs...", false);
                        uiBgExecutor.execute(() -> {
                            List<PdfScanEngine.PdfFileEntry> list = scanEngine.scanPhoneStoragePdfs();
                            runOnUiThread(() -> showPdfPickerList("Phone Storage", list));
                        });
                    } else if (which == 1) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                            announce("Grant Storage Access or use Browse File");
                        }
                        setStatus("Scanning WhatsApp/Telegram...", false);
                        uiBgExecutor.execute(() -> {
                            List<PdfScanEngine.PdfFileEntry> list = scanEngine.scanSocialAppsPdfs();
                            runOnUiThread(() -> showPdfPickerList("WhatsApp / Telegram", list));
                        });
                    } else {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("application/pdf");
                        pdfPickerLauncher.launch(i);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showPdfPickerList(String title, List<PdfScanEngine.PdfFileEntry> list) {
        if (list.isEmpty()) {
            setStatus("Ready", false);
            announce("No PDFs found in " + title);
            return;
        }
        String[] names = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            PdfScanEngine.PdfFileEntry e = list.get(i);
            names[i] = e.name + " (" + String.format(Locale.US, "%.1f MB", e.size / (1024.0 * 1024.0)) + ")";
        }
        final int[] chosen = {-1};
        new AlertDialog.Builder(this)
                .setTitle(title + " (" + list.size() + " PDFs)")
                .setSingleChoiceItems(names, -1, (d, which) -> {
                    chosen[0] = which;
                    announce("Selected " + list.get(which).name);
                })
                .setPositiveButton("Done", (d, w) -> {
                    if (chosen[0] < 0) {
                        announce("Tap a PDF first");
                        return;
                    }
                    PdfScanEngine.PdfFileEntry sel = list.get(chosen[0]);
                    int pages = scanEngine.getPdfPageCount(sel.path);
                    setSelectedPdf(sel.path, sel.name, sel.size, pages);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void setSelectedPdf(String path, String name, long size, int pages) {
        selectedPdfPath = path;
        selectedPdfName = name;
        selectedPdfSize = size;
        totalPdfPages = pages;
        prefs.setLastPdf(path, name, size, pages);
        loadSavedPagesIntoMemory(name);
        refreshMainInfo();
        setStatus(name + " | Pages: " + pages, false);
        announce("Selected " + name + ", " + pages + " pages");
    }

    private void loadSavedPagesIntoMemory(String pdfName) {
        scannedPages = prefs.loadPdfProgress(pdfName);
        scannedPageOrder = new ArrayList<>(scannedPages.keySet());
        if (currentViewIdx >= scannedPageOrder.size()) currentViewIdx = 0;
    }

    private void refreshMainInfo() {
        if (selectedPdfName.isEmpty()) {
            mainInfoText.setText("");
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("PDF: ").append(selectedPdfName)
                .append("\nPages: ").append(totalPdfPages)
                .append("\nSize: ").append(String.format(Locale.US, "%.2f MB", selectedPdfSize / (1024.0 * 1024.0)));
        if (!scannedPageOrder.isEmpty() && totalPdfPages > 0) {
            int pct = Math.min(100, (int) ((scannedPageOrder.size() * 100.0) / totalPdfPages));
            sb.append("\n\nSaved Progress: ").append(scannedPageOrder.size())
                    .append("/").append(totalPdfPages).append(" pages (").append(pct).append("%)");
        }
        mainInfoText.setText(sb.toString());
    }

    private int getNextUnscannedPage() {
        for (int p = 1; p <= totalPdfPages; p++) {
            if (!scannedPages.containsKey(p)) return p;
        }
        return -1;
    }

    // ---------------- SCAN OPTIONS ----------------
    private void openScanOptionsDialog() {
        if (selectedPdfPath.isEmpty()) {
            announce("Select a PDF first");
            return;
        }
        if (totalPdfPages <= 0) {
            announce("Could not read PDF pages (locked or corrupted file)");
            return;
        }
        if (ScanForegroundService.isJobRunning) {
            announce("Task already running");
            return;
        }
        List<String> opts = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();

        if (!scannedPageOrder.isEmpty()) {
            opts.add("View Saved (" + scannedPageOrder.size() + " Pages)");
            actions.add(() -> {
                currentViewIdx = 0;
                showScreen("result");
                refreshResultPage();
            });
            int nextP = getNextUnscannedPage();
            if (nextP > 0) {
                opts.add("Resume (Page " + nextP + ")");
                actions.add(() -> startScanService(nextP, totalPdfPages, false));
            }
        }
        opts.add("Scan All (1-" + totalPdfPages + ")");
        actions.add(() -> startScanService(1, totalPdfPages, true));

        opts.add("Select Pages");
        actions.add(this::openScanRangeDialog);

        String modeLabel = "offline".equals(prefs.getScanMode()) ? "Offline" : "Online Gemini";
        new AlertDialog.Builder(this)
                .setTitle("Scan (" + modeLabel + ")")
                .setItems(opts.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void openScanRangeDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(40, 20, 40, 10);

        EditText etFrom = new EditText(this);
        etFrom.setInputType(InputType.TYPE_CLASS_NUMBER);
        etFrom.setHint("From Page");
        etFrom.setText("1");
        box.addView(etFrom);

        EditText etTo = new EditText(this);
        etTo.setInputType(InputType.TYPE_CLASS_NUMBER);
        etTo.setHint("To Page");
        etTo.setText(String.valueOf(Math.min(totalPdfPages, 18)));
        box.addView(etTo);

        new AlertDialog.Builder(this)
                .setTitle("Select Pages (1-" + totalPdfPages + ")")
                .setView(box)
                .setPositiveButton("Scan", (d, w) -> {
                    int sp = parseSafeInt(etFrom.getText().toString(), 1);
                    int ep = parseSafeInt(etTo.getText().toString(), sp);
                    if (ep < sp) { int t = sp; sp = ep; ep = t; }
                    sp = Math.max(1, Math.min(totalPdfPages, sp));
                    ep = Math.max(sp, Math.min(totalPdfPages, ep));
                    startScanService(sp, ep, false);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void startScanService(int startP, int endP, boolean selectAll) {
        if ("online".equals(prefs.getScanMode()) && prefs.countGeminiKeys() == 0) {
            announce("Save at least one Gemini Key in Settings");
            return;
        }
        setJobButtonsDisabled(true);
        setStatus("0% | Starting scan...", true);
        announce("Scan started in background");

        Intent i = new Intent(this, ScanForegroundService.class);
        i.setAction(ScanForegroundService.ACTION_SCAN_PDF);
        i.putExtra("pdf_path", selectedPdfPath);
        i.putExtra("pdf_name", selectedPdfName);
        i.putExtra("pdf_size", selectedPdfSize);
        i.putExtra("total_pages", totalPdfPages);
        i.putExtra("start_page", startP);
        i.putExtra("end_page", endP);
        i.putExtra("select_all", selectAll);
        ContextCompat.startForegroundService(this, i);
    }

    // ---------------- RESULT SCREEN: SAFE COPY & SAVE AS .TXT ----------------
    private void refreshResultPage() {
        if (scannedPageOrder.isEmpty()) return;
        int pNum = scannedPageOrder.get(currentViewIdx);
        String body = scannedPages.get(pNum);
        resultText.setText("--- Page " + pNum + " ---\n\n" + (body == null ? "" : body));
        resultScroll.scrollTo(0, 0);
        btnPrev.setEnabled(currentViewIdx > 0);
        btnNext.setEnabled(currentViewIdx < scannedPageOrder.size() - 1);
        setStatus("Page " + pNum + " of " + totalPdfPages, false);
    }

    private String buildCombinedPagesText(int fromPage, int toPage) {
        StringBuilder sb = new StringBuilder();
        for (int p : scannedPageOrder) {
            if (p >= fromPage && p <= toPage) {
                sb.append("--- Page ").append(p).append(" ---\n")
                        .append(scannedPages.get(p)).append("\n\n");
            }
        }
        return sb.toString();
    }

    private void openCopyMenuDialog() {
        if (scannedPageOrder.isEmpty()) {
            announce("Nothing to copy");
            return;
        }
        String[] opts = {"Copy All", "Copy Pages", "Save as .txt"};
        new AlertDialog.Builder(this)
                .setTitle("Copy / Export")
                .setItems(opts, (d, which) -> {
                    if (which == 0) {
                        String full = buildCombinedPagesText(
                                scannedPageOrder.get(0),
                                scannedPageOrder.get(scannedPageOrder.size() - 1)
                        );
                        if (copyToClipboardSafe("US PDF All", full)) {
                            prefs.addLog("Copy_And_Export", "PASS", "Copied all " + scannedPageOrder.size() + " pages");
                            announce("Copied all " + scannedPageOrder.size() + " pages");
                        } else {
                            prefs.addLog("Copy_And_Export", "FAIL", "Copy All too large for clipboard (" + full.length() + " chars)");
                            showTooLargeCopyAlert();
                        }
                    } else if (which == 1) {
                        openCopyRangeDialog();
                    } else {
                        exportScannedTextAsTxt();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showTooLargeCopyAlert() {
        new AlertDialog.Builder(this)
                .setTitle("Text Too Large")
                .setMessage("This text exceeds Android clipboard limit. Use Copy Pages for smaller ranges, or Save as .txt for the full document.")
                .setPositiveButton("Save as .txt", (d, w) -> exportScannedTextAsTxt())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void openCopyRangeDialog() {
        int cur = scannedPageOrder.get(currentViewIdx);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(40, 20, 40, 10);

        EditText etF = new EditText(this);
        etF.setInputType(InputType.TYPE_CLASS_NUMBER);
        etF.setHint("From Page");
        etF.setText(String.valueOf(cur));
        box.addView(etF);

        EditText etT = new EditText(this);
        etT.setInputType(InputType.TYPE_CLASS_NUMBER);
        etT.setHint("To Page");
        etT.setText(String.valueOf(cur));
        box.addView(etT);

        new AlertDialog.Builder(this)
                .setTitle("Copy Pages")
                .setView(box)
                .setPositiveButton("Copy", (d, w) -> {
                    int fP = parseSafeInt(etF.getText().toString(), cur);
                    int tP = parseSafeInt(etT.getText().toString(), fP);
                    if (tP < fP) { int tmp = fP; fP = tP; tP = tmp; }
                    String out = buildCombinedPagesText(fP, tP);
                    if (out.trim().isEmpty()) {
                        announce("Selected pages not scanned");
                        return;
                    }
                    if (copyToClipboardSafe("US PDF Copy", out)) {
                        prefs.addLog("Copy_And_Export", "PASS", "Copied pages " + fP + "-" + tP);
                        announce("Copied pages " + fP + " to " + tP);
                    } else {
                        prefs.addLog("Copy_And_Export", "FAIL", "Range copy too large (" + out.length() + " chars)");
                        showTooLargeCopyAlert();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void exportScannedTextAsTxt() {
        if (scannedPageOrder.isEmpty()) {
            announce("Nothing to save");
            return;
        }
        String baseName = selectedPdfName.replaceAll("(?i)\\.pdf$", "") + "_Text";
        String full = buildCombinedPagesText(
                scannedPageOrder.get(0),
                scannedPageOrder.get(scannedPageOrder.size() - 1)
        );
        announce("Saving .txt file...");
        uiBgExecutor.execute(() -> {
            try {
                PdfCreateAndShareHelper.SavedFileItem saved = PdfCreateAndShareHelper.saveTextAsFile(this, baseName, full);
                prefs.addLog("Copy_And_Export", "PASS", "Exported " + saved.name);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(this)
                            .setTitle("TXT Saved")
                            .setMessage("Saved in Documents/" + PdfCreateAndShareHelper.FOLDER_NAME + "/\n" + saved.name)
                            .setPositiveButton("Share", (d, w) -> {
                                try {
                                    PdfCreateAndShareHelper.shareItem(this, saved);
                                } catch (Exception e) {
                                    announce("Share failed: " + e.getMessage());
                                }
                            })
                            .setNeutralButton("Open", (d, w) -> {
                                try {
                                    PdfCreateAndShareHelper.openItem(this, saved);
                                } catch (Exception e) {
                                    announce("No app found to open .txt");
                                }
                            })
                            .setNegativeButton("OK", null)
                            .show();
                });
            } catch (Exception e) {
                prefs.addLog("Copy_And_Export", "FAIL", "TXT export err: " + e.getMessage());
                runOnUiThread(() -> announce("Save failed: " + e.getMessage()));
            }
        });
    }

    private void openResultAudioDialog() {
        if (scannedPageOrder.isEmpty()) {
            announce("No scanned text for audio");
            return;
        }
        String[] opts = {"All Scanned Pages", "Current Page", "Select Pages"};
        new AlertDialog.Builder(this)
                .setTitle("Audio (" + prefs.getAudioFormat().toUpperCase(Locale.US) + ")")
                .setItems(opts, (d, which) -> {
                    String baseName = selectedPdfName.replaceAll("(?i)\\.pdf$", "");
                    if (which == 0) {
                        StringBuilder sb = new StringBuilder();
                        for (int p : scannedPageOrder) sb.append(scannedPages.get(p)).append("\n\n");
                        startAudioService(baseName + "_Full", sb.toString());
                    } else if (which == 1) {
                        int p = scannedPageOrder.get(currentViewIdx);
                        startAudioService(baseName + "_Page" + p, scannedPages.get(p));
                    } else {
                        openAudioRangeDialog(baseName);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void openAudioRangeDialog(String baseName) {
        int cur = scannedPageOrder.get(currentViewIdx);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(40, 20, 40, 10);

        EditText etF = new EditText(this);
        etF.setInputType(InputType.TYPE_CLASS_NUMBER);
        etF.setHint("From Page");
        etF.setText(String.valueOf(scannedPageOrder.get(0)));
        box.addView(etF);

        EditText etT = new EditText(this);
        etT.setInputType(InputType.TYPE_CLASS_NUMBER);
        etT.setHint("To Page");
        etT.setText(String.valueOf(scannedPageOrder.get(scannedPageOrder.size() - 1)));
        box.addView(etT);

        new AlertDialog.Builder(this)
                .setTitle("Audio Page Range")
                .setView(box)
                .setPositiveButton("Generate", (d, w) -> {
                    int fP = parseSafeInt(etF.getText().toString(), cur);
                    int tP = parseSafeInt(etT.getText().toString(), fP);
                    if (tP < fP) { int tmp = fP; fP = tP; tP = tmp; }
                    StringBuilder sb = new StringBuilder();
                    for (int p : scannedPageOrder) {
                        if (p >= fP && p <= tP) sb.append(scannedPages.get(p)).append("\n\n");
                    }
                    if (sb.toString().trim().isEmpty()) {
                        announce("No scanned text in range");
                        return;
                    }
                    startAudioService(baseName + "_" + fP + "-" + tP, sb.toString());
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------------- CREATE SCREEN ACTIONS ----------------
    private void startTextToPdfFromCreate() {
        if (ScanForegroundService.isJobRunning) {
            announce("Another task is running");
            return;
        }
        String body = createBodyEt.getText().toString();
        String title = createTitleEt.getText().toString();
        if (body.trim().isEmpty() && title.trim().isEmpty()) {
            announce("Enter or paste some text first");
            return;
        }
        String name = createNameEt.getText().toString().trim();
        try {
            String tempPath = writeTempText(body);
            setJobButtonsDisabled(true);
            setStatus("0% | Creating PDF...", true);
            announce("Creating PDF in background");

            Intent i = new Intent(this, ScanForegroundService.class);
            i.setAction(ScanForegroundService.ACTION_CREATE_PDF_TEXT);
            i.putExtra("temp_text_path", tempPath);
            i.putExtra("file_name", name);
            i.putExtra("doc_title", title);
            ContextCompat.startForegroundService(this, i);
        } catch (Exception e) {
            announce("Error: " + e.getMessage());
        }
    }

    private void startImagesToPdfService(String fileName, ArrayList<String> uriStrings) {
        setJobButtonsDisabled(true);
        setStatus("0% | Creating PDF from images...", true);
        announce("Creating PDF from " + uriStrings.size() + " images");

        Intent i = new Intent(this, ScanForegroundService.class);
        i.setAction(ScanForegroundService.ACTION_CREATE_PDF_IMAGES);
        i.putExtra("file_name", fileName);
        i.putStringArrayListExtra("image_uris", uriStrings);
        ContextCompat.startForegroundService(this, i);
    }

    private void startTextToAudioFromCreate() {
        String body = createBodyEt.getText().toString();
        if (body.trim().isEmpty()) {
            announce("Enter or paste some text first");
            return;
        }
        String name = createNameEt.getText().toString().trim();
        startAudioService(name.isEmpty() ? "US_Audio_" + System.currentTimeMillis() : name, body);
    }

    private void startAudioService(String name, String text) {
        if (ScanForegroundService.isJobRunning) {
            announce("Another task is running");
            return;
        }
        if (text == null || text.trim().isEmpty()) {
            announce("Text is empty");
            return;
        }
        try {
            String tempPath = writeTempText(text);
            setJobButtonsDisabled(true);
            setStatus("0% | Starting audio...", true);
            announce("Generating audio in background");

            Intent i = new Intent(this, ScanForegroundService.class);
            i.setAction(ScanForegroundService.ACTION_CREATE_AUDIO);
            i.putExtra("temp_text_path", tempPath);
            i.putExtra("file_name", name);
            ContextCompat.startForegroundService(this, i);
        } catch (Exception e) {
            announce("Error: " + e.getMessage());
        }
    }

    private String writeTempText(String text) throws Exception {
        File f = new File(getCacheDir(), "job_text_" + System.currentTimeMillis() + ".txt");
        try (FileOutputStream fos = new FileOutputStream(f);
             OutputStreamWriter osw = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
            osw.write(text == null ? "" : text);
            osw.flush();
        }
        return f.getAbsolutePath();
    }

    // ---------------- SETTINGS DIALOGS (GEMINI ONLY) ----------------
    private void openGeminiKeysDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(36, 20, 36, 20);

        for (int slot = 1; slot <= 3; slot++) {
            final int s = slot;
            TextView lbl = new TextView(this);
            lbl.setText("Gemini Key " + s + ":");
            lbl.setPadding(0, 12, 0, 4);
            box.addView(lbl);

            EditText et = new EditText(this);
            et.setHint("Paste Key " + s + "...");
            et.setSingleLine(true);
            et.setText(prefs.getGeminiKey(s));
            box.addView(et);

            TextView resTxt = new TextView(this);
            resTxt.setTextSize(12.5f);
            box.addView(resTxt);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button tBtn = makeBtn("Test", "Test Gemini Key " + s, 1f);
            Button sBtn = makeBtn("Save", "Save Gemini Key " + s, 1f);

            tBtn.setOnClickListener(v -> {
                String cleaned = PrefsManager.cleanApiKey(et.getText().toString());
                et.setText(cleaned);
                if (cleaned.isEmpty()) {
                    resTxt.setText("Empty");
                    announce("Key is empty");
                    return;
                }
                tBtn.setEnabled(false);
                resTxt.setText("Testing...");
                uiBgExecutor.execute(() -> {
                    PdfScanEngine.ApiResult r = scanEngine.verifyGeminiKey(cleaned);
                    runOnUiThread(() -> {
                        tBtn.setEnabled(true);
                        resTxt.setText((r.ok ? "OK: " : "FAIL: ") + r.text);
                        prefs.addLog("Key_Tester", r.ok ? "PASS" : "FAIL", "Gemini K" + s + ": " + r.text);
                        announce(r.ok ? ("Key " + s + " valid") : ("Key " + s + " failed"));
                    });
                });
            });

            sBtn.setOnClickListener(v -> {
                String cleaned = PrefsManager.cleanApiKey(et.getText().toString());
                et.setText(cleaned);
                prefs.setGeminiKey(s, cleaned);
                resTxt.setText("Saved");
                announce("Gemini Key " + s + " saved");
            });

            row.addView(tBtn);
            row.addView(sBtn);
            box.addView(row);
        }

        sv.addView(box);
        new AlertDialog.Builder(this)
                .setTitle("Gemini Keys")
                .setView(sv)
                .setPositiveButton("Done", null)
                .show();
    }

    private void fetchAndChooseModel() {
        String key = "";
        for (int i = 1; i <= 3; i++) {
            String k = prefs.getGeminiKey(i);
            if (!k.isEmpty()) { key = k; break; }
        }
        if (key.isEmpty()) {
            announce("Save a Gemini key first");
            return;
        }
        btnModels.setEnabled(false);
        setStatus("Fetching Gemini models...", false);
        final String useKey = key;
        uiBgExecutor.execute(() -> {
            try {
                List<String> models = scanEngine.fetchGeminiModels(useKey);
                runOnUiThread(() -> {
                    btnModels.setEnabled(true);
                    if (isFinishing() || isDestroyed()) return;
                    activeModelText.setText("Model: " + displayGeminiModel());
                    setStatus("Loaded " + models.size() + " models", false);
                    new AlertDialog.Builder(this)
                            .setTitle("Gemini Models")
                            .setItems(models.toArray(new String[0]), (d, w) -> {
                                prefs.setGeminiModel(models.get(w));
                                activeModelText.setText("Model: " + models.get(w));
                                announce("Selected " + models.get(w));
                            })
                            .setNegativeButton("Close", null)
                            .show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    btnModels.setEnabled(true);
                    setStatus("Model fetch failed", false);
                    announce("Failed: " + e.getMessage());
                });
            }
        });
    }

    private void openLanguageDialog() {
        new AlertDialog.Builder(this)
                .setTitle("Language (Online Gemini)")
                .setItems(languagesList, (d, w) -> {
                    prefs.setLanguage(languagesList[w]);
                    btnLanguage.setText("Language: " + languagesList[w]);
                    announce("Language: " + languagesList[w]);
                })
                .show();
    }

    private void openPdfOptionsDialog() {
        String[] opts = {
                "Page: A4",
                "Page: Letter",
                "Font: Small (10pt)",
                "Font: Normal (12pt)",
                "Font: Large (14pt)"
        };
        new AlertDialog.Builder(this)
                .setTitle("PDF Options")
                .setItems(opts, (d, w) -> {
                    if (w == 0) prefs.setPdfPageSize("A4");
                    else if (w == 1) prefs.setPdfPageSize("Letter");
                    else if (w == 2) prefs.setPdfFontSize(10);
                    else if (w == 3) prefs.setPdfFontSize(12);
                    else if (w == 4) prefs.setPdfFontSize(14);
                    btnPdfSettings.setText("PDF Options: " + prefs.getPdfPageSize() + " / " + prefs.getPdfFontSize() + "pt");
                    announce("PDF options updated");
                })
                .show();
    }

    private void openTtsSettingsDialog() {
        String[] opts = {"Engine", "Voice Language", "Speed", "Format (M4A / WAV)"};
        new AlertDialog.Builder(this)
                .setTitle("Audio TTS")
                .setItems(opts, (d, w) -> {
                    if (w == 0) openTtsEnginePicker();
                    else if (w == 1) openTtsLanguagePicker();
                    else if (w == 2) openTtsSpeedPicker();
                    else openAudioFormatPicker();
                })
                .show();
    }

    private void openTtsEnginePicker() {
        final TextToSpeech[] holder = new TextToSpeech[1];
        holder[0] = new TextToSpeech(this, status -> runOnUiThread(() -> {
            List<String> labels = new ArrayList<>();
            List<String> pkgs = new ArrayList<>();
            String savedPkg = prefs.getTtsEngine();
            labels.add("System Default" + (savedPkg.isEmpty() ? " (Active)" : ""));
            pkgs.add("");
            try {
                if (holder[0] != null) {
                    List<TextToSpeech.EngineInfo> engines = holder[0].getEngines();
                    if (engines != null) {
                        for (TextToSpeech.EngineInfo ei : engines) {
                            String pkg = ei.name == null ? "" : ei.name;
                            String label = ei.label == null ? pkg : String.valueOf(ei.label);
                            if (pkg.equals(savedPkg)) label = label + " (Active)";
                            labels.add(label + " [" + pkg + "]");
                            pkgs.add(pkg);
                        }
                    }
                    holder[0].shutdown();
                }
            } catch (Exception ignored) {}
            if (isFinishing() || isDestroyed()) return;
            new AlertDialog.Builder(this)
                    .setTitle("TTS Engine")
                    .setItems(labels.toArray(new String[0]), (d, w) -> {
                        prefs.setTtsEngine(pkgs.get(w));
                        announce("Engine saved");
                    })
                    .show();
        }));
    }

    private void openTtsLanguagePicker() {
        String[] labels = {"System Default", "Urdu (Pakistan) [ur-PK]", "English (US) [en-US]", "English (UK) [en-GB]", "Arabic [ar]", "Hindi (India) [hi-IN]"};
        String[] tags = {"", "ur-PK", "en-US", "en-GB", "ar", "hi-IN"};
        new AlertDialog.Builder(this)
                .setTitle("Voice Language")
                .setItems(labels, (d, w) -> {
                    prefs.setTtsLangTag(tags[w]);
                    announce("Voice: " + labels[w]);
                })
                .show();
    }

    private void openTtsSpeedPicker() {
        String[] labels = {"0.75x (Slow)", "1.0x (Normal)", "1.25x", "1.5x (Fast)", "1.75x", "2.0x"};
        float[] speeds = {0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f};
        new AlertDialog.Builder(this)
                .setTitle("Speed")
                .setItems(labels, (d, w) -> {
                    prefs.setTtsSpeed(speeds[w]);
                    btnTtsSettings.setText("Audio TTS: " + prefs.getAudioFormat().toUpperCase(Locale.US) + " / " + prefs.getTtsSpeed() + "x");
                    announce("Speed: " + labels[w]);
                })
                .show();
    }

    private void openAudioFormatPicker() {
        String[] labels = {"M4A (Small Size)", "WAV (Large Size)"};
        String[] fmts = {"m4a", "wav"};
        new AlertDialog.Builder(this)
                .setTitle("Format")
                .setItems(labels, (d, w) -> {
                    prefs.setAudioFormat(fmts[w]);
                    btnTtsSettings.setText("Audio TTS: " + prefs.getAudioFormat().toUpperCase(Locale.US) + " / " + prefs.getTtsSpeed() + "x");
                    announce("Format: " + fmts[w].toUpperCase(Locale.US));
                })
                .show();
    }

    private void openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        }
    }

    // ---------------- SAVED FILES MANAGER (Docs / Audio / Cache) ----------------
    private void loadFilesTab() {
        currentFileItems.clear();
        uiBgExecutor.execute(() -> {
            List<PdfCreateAndShareHelper.SavedFileItem> loaded = new ArrayList<>();
            if ("docs".equals(activeFilesTab)) {
                loaded = PdfCreateAndShareHelper.listSavedFiles(this, false);
            } else if ("audio".equals(activeFilesTab)) {
                loaded = PdfCreateAndShareHelper.listSavedFiles(this, true);
            } else {
                for (File f : prefs.listProgressFiles()) {
                    loaded.add(new PdfCreateAndShareHelper.SavedFileItem(
                            f.getName().replace("us_pdf_progress_", "").replace(".json", ""),
                            f.length(), null, f.getAbsolutePath(), "application/json", true, f.lastModified()
                    ));
                }
            }
            final List<PdfCreateAndShareHelper.SavedFileItem> finalList = loaded;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                currentFileItems.addAll(finalList);
                List<String> labels = new ArrayList<>();
                if (finalList.isEmpty()) {
                    labels.add("No saved items found.");
                } else {
                    for (PdfCreateAndShareHelper.SavedFileItem item : finalList) {
                        labels.add(item.name + " (" + String.format(Locale.US, "%.2f MB", item.size / (1024.0 * 1024.0)) + ")");
                    }
                }
                filesListView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, labels));
                titleView.setText("Saved " + activeFilesTab.toUpperCase(Locale.US) + " (" + finalList.size() + ")");
            });
        });
    }

    private void openFileActionDialog(PdfCreateAndShareHelper.SavedFileItem item) {
        if (item.isCache) {
            new AlertDialog.Builder(this)
                    .setTitle("Delete Cache?")
                    .setMessage("Delete saved progress for: " + item.name + "? (Original PDF stays safe)")
                    .setPositiveButton("Delete", (d, w) -> {
                        boolean ok = PdfCreateAndShareHelper.deleteItem(this, item);
                        announce(ok ? "Cache deleted" : "Delete failed");
                        loadFilesTab();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }

        String mime = item.mimeType == null ? "" : item.mimeType;
        String[] actions = {mime.startsWith("audio/") ? "Play" : "Open", "Share", "Delete"};
        new AlertDialog.Builder(this)
                .setTitle(item.name)
                .setItems(actions, (d, w) -> {
                    if (w == 0) {
                        try {
                            PdfCreateAndShareHelper.openItem(this, item);
                        } catch (Exception e) {
                            announce("No app found to open this file");
                        }
                    } else if (w == 1) {
                        try {
                            PdfCreateAndShareHelper.shareItem(this, item);
                        } catch (Exception e) {
                            announce("Share failed: " + e.getMessage());
                        }
                    } else {
                        new AlertDialog.Builder(this)
                                .setTitle("Delete File?")
                                .setMessage("Permanently delete " + item.name + "?")
                                .setPositiveButton("Delete", (d2, w2) -> {
                                    boolean ok = PdfCreateAndShareHelper.deleteItem(this, item);
                                    announce(ok ? "Deleted" : "Delete failed");
                                    loadFilesTab();
                                })
                                .setNegativeButton("Cancel", null)
                                .show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private boolean copyToClipboardSafe(String label, String text) {
        if (text == null) return false;
        int byteLen = text.getBytes(StandardCharsets.UTF_8).length;
        if (byteLen > MAX_CLIPBOARD_BYTES) return false;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null) return false;
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private int parseSafeInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }
}
