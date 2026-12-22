package com.usman.uspdfreader;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.media.ExifInterface;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextDirectionHeuristics;
import android.text.TextPaint;

import androidx.core.content.FileProvider;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class PdfCreateAndShareHelper {

    public static final String FOLDER_NAME = "US PDF Reader";

    public interface ProgressCallback {
        void onProgress(int percent, String status);
        boolean isCancelled();
    }

    public static class SavedFileItem {
        public final String name;
        public final long size;
        public final Uri uri;
        public final String filePath;
        public final String mimeType;
        public final boolean isCache;
        public final long modifiedMs;

        public SavedFileItem(String name, long size, Uri uri, String filePath, String mimeType, boolean isCache, long modifiedMs) {
            this.name = name;
            this.size = size;
            this.uri = uri;
            this.filePath = filePath;
            this.mimeType = mimeType;
            this.isCache = isCache;
            this.modifiedMs = modifiedMs;
        }
    }

    public static String sanitizeFileName(String rawName, String defaultBase, String ext) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) name = defaultBase;
        name = name.replaceAll("[\\\\/:*?\"<>|\\r\\n\\t]", "_");
        if (name.length() > 80) name = name.substring(0, 80).trim();
        if (name.isEmpty()) name = defaultBase;
        String lower = name.toLowerCase(Locale.US);
        String targetExt = ext.startsWith(".") ? ext.toLowerCase(Locale.US) : "." + ext.toLowerCase(Locale.US);
        if (lower.endsWith(targetExt)) {
            name = name.substring(0, name.length() - targetExt.length());
        }
        return name + targetExt;
    }

    public static boolean isMostlyRtl(String text) {
        if (text == null || text.isEmpty()) return false;
        int rtl = 0;
        int ltr = 0;
        int len = Math.min(text.length(), 1500);
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if ((c >= 0x0600 && c <= 0x06FF) || (c >= 0x0750 && c <= 0x077F)
                    || (c >= 0xFB50 && c <= 0xFDFF) || (c >= 0xFE70 && c <= 0xFEFF)
                    || (c >= 0x0590 && c <= 0x05FF)) {
                rtl++;
            } else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                ltr++;
            }
        }
        return rtl > ltr;
    }

    private static int[] getPageDimensions(String pageSize) {
        if ("Letter".equalsIgnoreCase(pageSize)) {
            return new int[]{612, 792};
        }
        return new int[]{595, 842}; // A4 standard
    }

    // Export large scanned text as UTF-8 .txt file into Documents/US PDF Reader/
    public static SavedFileItem saveTextAsFile(Context ctx, String rawFileName, String fullText) throws Exception {
        if (fullText == null || fullText.trim().isEmpty()) {
            throw new IllegalArgumentException("Text is empty");
        }
        File tempTxt = new File(ctx.getCacheDir(), "temp_export_" + System.currentTimeMillis() + ".txt");
        try {
            try (FileOutputStream fos = new FileOutputStream(tempTxt);
                 OutputStreamWriter osw = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                osw.write(fullText);
                osw.flush();
            }
            String finalName = sanitizeFileName(rawFileName, "US_Text_" + System.currentTimeMillis(), ".txt");
            return saveFileToPublicFolder(ctx, tempTxt, finalName, "text/plain", false);
        } finally {
            if (tempTxt.exists()) tempTxt.delete();
        }
    }

    // Google Docs-style paginated PDF generator (English + Urdu/Arabic RTL)
    public static SavedFileItem createPdfFromText(
            Context ctx,
            String rawFileName,
            String optionalTitle,
            String bodyText,
            int fontSize,
            String pageSize,
            ProgressCallback callback
    ) throws Exception {
        String safeText = bodyText == null ? "" : bodyText.replace("\r\n", "\n").replace("\r", "\n");
        if (safeText.trim().isEmpty() && (optionalTitle == null || optionalTitle.trim().isEmpty())) {
            throw new IllegalArgumentException("Text is empty");
        }

        int[] dims = getPageDimensions(pageSize);
        int pageW = dims[0];
        int pageH = dims[1];
        int marginLeft = 46;
        int marginRight = 46;
        int marginTop = 50;
        int marginBottom = 46;
        int footerH = 26;
        int contentW = pageW - marginLeft - marginRight;

        boolean rtl = isMostlyRtl((optionalTitle == null ? "" : optionalTitle) + " " + safeText);

        TextPaint bodyPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        bodyPaint.setColor(Color.BLACK);
        bodyPaint.setTextSize(fontSize);

        StaticLayout titleLayout = null;
        int titleHeight = 0;
        String cleanTitle = optionalTitle == null ? "" : optionalTitle.trim();
        if (!cleanTitle.isEmpty()) {
            TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            titlePaint.setColor(Color.BLACK);
            titlePaint.setTextSize(fontSize + 6);
            titlePaint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            titleLayout = StaticLayout.Builder.obtain(cleanTitle, 0, cleanTitle.length(), titlePaint, contentW)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(2f, 1.15f)
                    .setIncludePad(true)
                    .setTextDirection(rtl ? TextDirectionHeuristics.RTL : TextDirectionHeuristics.FIRSTSTRONG_LTR)
                    .build();
            titleHeight = titleLayout.getHeight() + 20;
        }

        String displayBody = safeText.isEmpty() ? " " : safeText;
        StaticLayout bodyLayout = StaticLayout.Builder.obtain(displayBody, 0, displayBody.length(), bodyPaint, contentW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(4f, 1.28f)
                .setIncludePad(true)
                .setTextDirection(rtl ? TextDirectionHeuristics.RTL : TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .build();

        // Pass 1: Slice lines into pages without cutting any line in half
        List<int[]> pageRanges = new ArrayList<>();
        int totalLines = bodyLayout.getLineCount();
        int lineIdx = 0;
        int pageIndex = 0;
        while (lineIdx < totalLines) {
            int yOffset = (pageIndex == 0) ? (marginTop + titleHeight) : marginTop;
            int availableH = (pageH - marginBottom - footerH) - yOffset;
            if (availableH < 40) availableH = pageH - marginTop - marginBottom - footerH;

            int startY = bodyLayout.getLineTop(lineIdx);
            int endLine = lineIdx;
            while (endLine < totalLines && (bodyLayout.getLineBottom(endLine) - startY) <= availableH) {
                endLine++;
            }
            if (endLine == lineIdx) {
                endLine = lineIdx + 1;
            }
            int endY = bodyLayout.getLineBottom(endLine - 1);
            pageRanges.add(new int[]{startY, endY, yOffset});
            lineIdx = endLine;
            pageIndex++;
        }

        if (pageRanges.isEmpty()) {
            pageRanges.add(new int[]{0, 20, marginTop + titleHeight});
        }

        Paint footerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        footerPaint.setColor(Color.DKGRAY);
        footerPaint.setTextSize(9f);
        footerPaint.setTextAlign(Paint.Align.CENTER);

        Paint dividerPaint = new Paint();
        dividerPaint.setColor(Color.LTGRAY);
        dividerPaint.setStrokeWidth(1f);

        PdfDocument doc = new PdfDocument();
        File tempPdf = new File(ctx.getCacheDir(), "temp_created_" + System.currentTimeMillis() + ".pdf");
        int totalPages = pageRanges.size();
        try {
            for (int p = 0; p < totalPages; p++) {
                if (callback != null && callback.isCancelled()) {
                    throw new InterruptedException("Cancelled");
                }
                int[] range = pageRanges.get(p);
                int startY = range[0];
                int endY = range[1];
                int yOffset = range[2];

                PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(pageW, pageH, p + 1).create();
                PdfDocument.Page page = doc.startPage(info);
                Canvas canvas = page.getCanvas();
                canvas.drawColor(Color.WHITE);

                if (p == 0 && titleLayout != null) {
                    canvas.save();
                    canvas.translate(marginLeft, marginTop);
                    titleLayout.draw(canvas);
                    canvas.restore();
                    int divY = marginTop + titleLayout.getHeight() + 8;
                    canvas.drawLine(marginLeft, divY, pageW - marginRight, divY, dividerPaint);
                }

                canvas.save();
                canvas.clipRect(marginLeft, yOffset, marginLeft + contentW, yOffset + (endY - startY));
                canvas.translate(marginLeft, yOffset - startY);
                bodyLayout.draw(canvas);
                canvas.restore();

                String footer = "Page " + (p + 1) + " of " + totalPages;
                canvas.drawText(footer, pageW / 2f, pageH - marginBottom + 18, footerPaint);

                doc.finishPage(page);
                if (callback != null) {
                    int pct = (int) (((p + 1) * 90.0) / totalPages);
                    callback.onProgress(pct, "Creating page " + (p + 1) + " of " + totalPages);
                }
            }

            try (FileOutputStream fos = new FileOutputStream(tempPdf)) {
                doc.writeTo(fos);
                fos.flush();
            }

            String finalName = sanitizeFileName(rawFileName, "US_Document_" + System.currentTimeMillis(), ".pdf");
            SavedFileItem saved = saveFileToPublicFolder(ctx, tempPdf, finalName, "application/pdf", false);
            if (callback != null) callback.onProgress(100, "PDF saved: " + saved.name);
            return saved;
        } finally {
            doc.close();
            if (tempPdf.exists()) tempPdf.delete();
        }
    }

    // Images to PDF (scales safely for low RAM + handles EXIF rotation)
    public static SavedFileItem createPdfFromImages(
            Context ctx,
            String rawFileName,
            List<Uri> imageUris,
            String pageSize,
            ProgressCallback callback
    ) throws Exception {
        if (imageUris == null || imageUris.isEmpty()) {
            throw new IllegalArgumentException("No images selected");
        }
        int[] dims = getPageDimensions(pageSize);
        int pageW = dims[0];
        int pageH = dims[1];
        int margin = 20;

        PdfDocument doc = new PdfDocument();
        File tempPdf = new File(ctx.getCacheDir(), "temp_imgpdf_" + System.currentTimeMillis() + ".pdf");
        int addedCount = 0;
        try {
            int count = imageUris.size();
            for (int i = 0; i < count; i++) {
                if (callback != null && callback.isCancelled()) {
                    throw new InterruptedException("Cancelled");
                }
                Uri uri = imageUris.get(i);
                Bitmap bmp = decodeScaledBitmap(ctx, uri, 1600);
                if (bmp == null) continue;

                PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(pageW, pageH, addedCount + 1).create();
                PdfDocument.Page page = doc.startPage(info);
                Canvas canvas = page.getCanvas();
                canvas.drawColor(Color.WHITE);

                float availW = pageW - margin * 2f;
                float availH = pageH - margin * 2f;
                float scale = Math.min(availW / bmp.getWidth(), availH / bmp.getHeight());
                float drawW = bmp.getWidth() * scale;
                float drawH = bmp.getHeight() * scale;
                float left = (pageW - drawW) / 2f;
                float top = (pageH - drawH) / 2f;

                Bitmap scaled = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(drawW)), Math.max(1, Math.round(drawH)), true);
                canvas.drawBitmap(scaled, left, top, null);
                if (scaled != bmp) scaled.recycle();
                bmp.recycle();

                doc.finishPage(page);
                addedCount++;
                if (callback != null) {
                    int pct = (int) (((i + 1) * 90.0) / count);
                    callback.onProgress(pct, "Adding image " + (i + 1) + " of " + count);
                }
            }

            if (addedCount == 0) {
                throw new Exception("No valid images could be decoded");
            }

            try (FileOutputStream fos = new FileOutputStream(tempPdf)) {
                doc.writeTo(fos);
                fos.flush();
            }

            String finalName = sanitizeFileName(rawFileName, "US_Images_" + System.currentTimeMillis(), ".pdf");
            SavedFileItem saved = saveFileToPublicFolder(ctx, tempPdf, finalName, "application/pdf", false);
            if (callback != null) callback.onProgress(100, "PDF saved: " + saved.name);
            return saved;
        } finally {
            doc.close();
            if (tempPdf.exists()) tempPdf.delete();
        }
    }

    private static Bitmap decodeScaledBitmap(Context ctx, Uri uri, int maxSide) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream is = cr.openInputStream(uri)) {
            BitmapFactory.decodeStream(is, null, bounds);
        }
        int sample = 1;
        while ((bounds.outWidth / sample) > maxSide || (bounds.outHeight / sample) > maxSide) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        Bitmap bmp;
        try (InputStream is = cr.openInputStream(uri)) {
            bmp = BitmapFactory.decodeStream(is, null, opts);
        }
        if (bmp == null) return null;

        int rotation = 0;
        try (InputStream is = cr.openInputStream(uri)) {
            if (is != null) {
                ExifInterface exif = new ExifInterface(is);
                int ori = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
                if (ori == ExifInterface.ORIENTATION_ROTATE_90) rotation = 90;
                else if (ori == ExifInterface.ORIENTATION_ROTATE_180) rotation = 180;
                else if (ori == ExifInterface.ORIENTATION_ROTATE_270) rotation = 270;
            }
        } catch (Exception ignored) {}

        if (rotation != 0) {
            Matrix m = new Matrix();
            m.postRotate(rotation);
            Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rotated != bmp) bmp.recycle();
            bmp = rotated;
        }
        return bmp;
    }

    // Save PDF/TXT to Documents/US PDF Reader or Audio to Music/US PDF Reader
    public static SavedFileItem saveFileToPublicFolder(
            Context ctx,
            File sourceFile,
            String desiredName,
            String mimeType,
            boolean isAudio
    ) throws Exception {
        long fileSize = sourceFile.length();
        String relFolder = (isAudio ? Environment.DIRECTORY_MUSIC : Environment.DIRECTORY_DOCUMENTS) + "/" + FOLDER_NAME;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = ctx.getContentResolver();
            String finalName = ensureUniqueMediaStoreName(cr, isAudio, desiredName, relFolder);
            Uri collection = isAudio
                    ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    : MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);

            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, finalName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, relFolder);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);

            Uri itemUri = cr.insert(collection, values);
            if (itemUri == null) throw new Exception("Unable to create file in " + relFolder);
            try (InputStream in = new BufferedInputStream(new FileInputStream(sourceFile));
                 OutputStream out = cr.openOutputStream(itemUri)) {
                if (out == null) throw new Exception("Unable to open output stream");
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                out.flush();
            } catch (Exception e) {
                cr.delete(itemUri, null, null);
                throw e;
            }

            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(itemUri, done, null, null);
            return new SavedFileItem(finalName, fileSize, itemUri, null, mimeType, false, System.currentTimeMillis());
        } else {
            File baseDir = Environment.getExternalStoragePublicDirectory(
                    isAudio ? Environment.DIRECTORY_MUSIC : Environment.DIRECTORY_DOCUMENTS);
            File outDir = new File(baseDir, FOLDER_NAME);
            if (!outDir.exists() && !outDir.mkdirs()) {
                File fallback = ctx.getExternalFilesDir(isAudio ? Environment.DIRECTORY_MUSIC : Environment.DIRECTORY_DOCUMENTS);
                outDir = new File(fallback, FOLDER_NAME);
                outDir.mkdirs();
            }
            File outFile = ensureUniqueFile(outDir, desiredName);
            try (InputStream in = new BufferedInputStream(new FileInputStream(sourceFile));
                 OutputStream out = new BufferedOutputStream(new FileOutputStream(outFile))) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                out.flush();
            }
            MediaScannerConnection.scanFile(ctx, new String[]{outFile.getAbsolutePath()}, new String[]{mimeType}, null);
            Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", outFile);
            return new SavedFileItem(outFile.getName(), outFile.length(), uri, outFile.getAbsolutePath(), mimeType, false, outFile.lastModified());
        }
    }

    private static File ensureUniqueFile(File dir, String fileName) {
        File candidate = new File(dir, fileName);
        if (!candidate.exists()) return candidate;
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        String ext = dot > 0 ? fileName.substring(dot) : "";
        int idx = 1;
        while (candidate.exists()) {
            candidate = new File(dir, base + " (" + idx + ")" + ext);
            idx++;
        }
        return candidate;
    }

    private static String ensureUniqueMediaStoreName(ContentResolver cr, boolean isAudio, String fileName, String relFolder) {
        if (!mediaStoreExists(cr, isAudio, fileName, relFolder)) return fileName;
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        String ext = dot > 0 ? fileName.substring(dot) : "";
        int idx = 1;
        String candidate = base + " (" + idx + ")" + ext;
        while (mediaStoreExists(cr, isAudio, candidate, relFolder)) {
            idx++;
            candidate = base + " (" + idx + ")" + ext;
        }
        return candidate;
    }

    private static boolean mediaStoreExists(ContentResolver cr, boolean isAudio, String fileName, String relFolder) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        Uri collection = isAudio
                ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                : MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
        String[] args = new String[]{fileName, relFolder + "%"};
        try (Cursor c = cr.query(collection, new String[]{MediaStore.MediaColumns._ID}, selection, args, null)) {
            return c != null && c.getCount() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    // Tighter folder-scoped listing: Docs (PDF + TXT) or Audio (M4A + WAV + MP3)
    public static List<SavedFileItem> listSavedFiles(Context ctx, boolean isAudio) {
        List<SavedFileItem> result = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = ctx.getContentResolver();
            Uri collection = isAudio
                    ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    : MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            String relFolder = (isAudio ? Environment.DIRECTORY_MUSIC : Environment.DIRECTORY_DOCUMENTS) + "/" + FOLDER_NAME;
            String[] proj = {
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.DATE_MODIFIED
            };
            String sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
            String[] args;
            if (!isAudio) {
                sel = sel + " AND (" + MediaStore.MediaColumns.MIME_TYPE + "=? OR " + MediaStore.MediaColumns.MIME_TYPE + "=?)";
                args = new String[]{relFolder + "%", "application/pdf", "text/plain"};
            } else {
                args = new String[]{relFolder + "%"};
            }
            try (Cursor c = cr.query(collection, proj, sel, args, MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
                if (c != null) {
                    int idIdx = c.getColumnIndex(MediaStore.MediaColumns._ID);
                    int nIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                    int sIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE);
                    int mIdx = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE);
                    int dIdx = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
                    while (c.moveToNext()) {
                        long id = idIdx >= 0 ? c.getLong(idIdx) : 0;
                        String name = nIdx >= 0 ? c.getString(nIdx) : "file";
                        long size = sIdx >= 0 ? c.getLong(sIdx) : 0;
                        String mime = mIdx >= 0 ? c.getString(mIdx) : (isAudio ? "audio/*" : "application/pdf");
                        long mod = dIdx >= 0 ? c.getLong(dIdx) * 1000L : 0L;
                        Uri uri = ContentUris.withAppendedId(collection, id);
                        result.add(new SavedFileItem(name, size, uri, null, mime, false, mod));
                    }
                }
            } catch (Exception ignored) {}
        } else {
            File baseDir = Environment.getExternalStoragePublicDirectory(
                    isAudio ? Environment.DIRECTORY_MUSIC : Environment.DIRECTORY_DOCUMENTS);
            File dir = new File(baseDir, FOLDER_NAME);
            addDirFiles(ctx, dir, isAudio, result);
            File extDir = new File(ctx.getExternalFilesDir(isAudio ? Environment.DIRECTORY_MUSIC : Environment.DIRECTORY_DOCUMENTS), FOLDER_NAME);
            if (!extDir.equals(dir)) addDirFiles(ctx, extDir, isAudio, result);
            Collections.sort(result, (a, b) -> Long.compare(b.modifiedMs, a.modifiedMs));
        }
        return result;
    }

    private static void addDirFiles(Context ctx, File dir, boolean isAudio, List<SavedFileItem> result) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.isFile()) continue;
            String low = f.getName().toLowerCase(Locale.US);
            if (isAudio && (low.endsWith(".m4a") || low.endsWith(".wav") || low.endsWith(".mp3"))) {
                String mime = low.endsWith(".wav") ? "audio/wav" : (low.endsWith(".m4a") ? "audio/mp4" : "audio/mpeg");
                Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", f);
                result.add(new SavedFileItem(f.getName(), f.length(), uri, f.getAbsolutePath(), mime, false, f.lastModified()));
            } else if (!isAudio && (low.endsWith(".pdf") || low.endsWith(".txt"))) {
                String mime = low.endsWith(".txt") ? "text/plain" : "application/pdf";
                Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", f);
                result.add(new SavedFileItem(f.getName(), f.length(), uri, f.getAbsolutePath(), mime, false, f.lastModified()));
            }
        }
    }

    public static void shareItem(Context ctx, SavedFileItem item) {
        Uri shareUri = item.uri;
        if (shareUri == null && item.filePath != null) {
            shareUri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", new File(item.filePath));
        }
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType(item.mimeType == null ? "*/*" : item.mimeType);
        intent.putExtra(Intent.EXTRA_STREAM, shareUri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(intent, "Share " + item.name);
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(chooser);
    }

    public static void openItem(Context ctx, SavedFileItem item) {
        Uri openUri = item.uri;
        if (openUri == null && item.filePath != null) {
            openUri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", new File(item.filePath));
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(openUri, item.mimeType == null ? "*/*" : item.mimeType);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(intent);
    }

    public static boolean deleteItem(Context ctx, SavedFileItem item) {
        if (item.filePath != null) {
            File f = new File(item.filePath);
            if (f.exists()) return f.delete();
        }
        if (item.uri != null) {
            try {
                int rows = ctx.getContentResolver().delete(item.uri, null, null);
                return rows > 0;
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    public static String copyUriToTempFile(Context ctx, Uri uri, String fallbackExt) throws Exception {
        File temp = new File(ctx.getCacheDir(), "picked_" + System.currentTimeMillis() + fallbackExt);
        try (InputStream is = ctx.getContentResolver().openInputStream(uri);
             OutputStream os = new BufferedOutputStream(new FileOutputStream(temp))) {
            if (is == null) throw new Exception("Unable to read selected file");
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) != -1) os.write(buf, 0, n);
            os.flush();
        }
        return temp.getAbsolutePath();
    }

    public static String readTextFromUri(Context ctx, Uri uri) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (InputStream is = ctx.getContentResolver().openInputStream(uri);
             BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }
}
