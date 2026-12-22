package com.usman.uspdfreader;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class TtsAudioHelper {

    private static final int CHUNK_MAX_CHARS = 550;
    private static final long CHUNK_TIMEOUT_MS = 60_000L;
    private static final long POLL_STEP_MS = 400L;

    public interface AudioCallback {
        void onProgress(int percent, String status);
        boolean isCancelled();
        void onLog(String detail);
    }

    private static class WavInfo {
        int sampleRate = 22050;
        int channels = 1;
        int bitsPerSample = 16;
        long dataOffset = 44;
        long dataLength = 0;
    }

    private static class ChunkState {
        final String utteranceId;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean started = new AtomicBoolean(false);
        final AtomicBoolean ok = new AtomicBoolean(false);
        final AtomicReference<String> error = new AtomicReference<>("TTS error");

        ChunkState(String utteranceId) {
            this.utteranceId = utteranceId;
        }
    }

    // Remove PDF control garbage while preserving Urdu/Arabic/English text & ZWNJ (U+200C)
    public static String sanitizeForTts(String text) {
        if (text == null) return "";
        String clean = text.replace("\r\n", "\n").replace("\r", "\n");
        clean = clean.replaceAll("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F\\u00AD\\u200B\\uFEFF\\uFFFD]", " ");
        clean = clean.replaceAll("[ \\t]{2,}", " ");
        clean = clean.replaceAll("\\n{3,}", "\n\n");
        return clean.trim();
    }

    private static boolean hasSpeakableContent(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetterOrDigit(s.charAt(i))) return true;
        }
        return false;
    }

    // Split text into small chunks (<= 550 chars) for responsive live progress & reliable TTS callbacks
    public static List<String> splitIntoChunks(String text, int maxChunkSize) {
        List<String> chunks = new ArrayList<>();
        String clean = sanitizeForTts(text);
        if (clean.isEmpty()) return chunks;

        int pos = 0;
        int len = clean.length();
        while (pos < len) {
            if (len - pos <= maxChunkSize) {
                String tail = clean.substring(pos).trim();
                if (hasSpeakableContent(tail)) chunks.add(tail);
                break;
            }
            int end = pos + maxChunkSize;
            int splitAt = -1;

            // Prefer newline or sentence endings (English + Urdu)
            for (int i = end; i > pos + (maxChunkSize / 2); i--) {
                char c = clean.charAt(i - 1);
                if (c == '\n' || c == '.' || c == '!' || c == '?' || c == '۔' || c == '؟') {
                    splitAt = i;
                    break;
                }
            }
            if (splitAt == -1) {
                for (int i = end; i > pos + (maxChunkSize / 2); i--) {
                    char c = clean.charAt(i - 1);
                    if (c == ' ' || c == ',' || c == '،' || c == ';') {
                        splitAt = i;
                        break;
                    }
                }
            }
            if (splitAt == -1) splitAt = end;

            String part = clean.substring(pos, splitAt).trim();
            if (hasSpeakableContent(part)) chunks.add(part);
            pos = splitAt;
        }
        return chunks;
    }

    private static void safeLog(AudioCallback cb, String msg) {
        if (cb != null) {
            try { cb.onLog(msg); } catch (Exception ignored) {}
        }
    }

    public static PdfCreateAndShareHelper.SavedFileItem generateAudioFromText(
            Context ctx,
            String rawFileName,
            String fullText,
            String enginePackage,
            String langTag,
            float speed,
            String format,
            AudioCallback callback
    ) throws Exception {
        List<String> chunks = splitIntoChunks(fullText, CHUNK_MAX_CHARS);
        if (chunks.isEmpty()) throw new IllegalArgumentException("No speakable text found");

        String reqEngine = (enginePackage == null || enginePackage.trim().isEmpty()) ? "default" : enginePackage.trim();
        safeLog(callback, "Start engine=" + reqEngine + ", chunks=" + chunks.size()
                + ", chars=" + (fullText == null ? 0 : fullText.length())
                + ", lang=" + (langTag == null || langTag.isEmpty() ? "default" : langTag)
                + ", fmt=" + format + ", spd=" + speed);

        if (callback != null) callback.onProgress(1, "Starting TTS engine...");

        Handler mainHandler = new Handler(Looper.getMainLooper());
        AtomicReference<TextToSpeech> ttsRef = new AtomicReference<>();
        AtomicInteger initStatus = new AtomicInteger(TextToSpeech.ERROR);
        CountDownLatch initLatch = new CountDownLatch(1);

        mainHandler.post(() -> {
            try {
                TextToSpeech.OnInitListener listener = status -> {
                    initStatus.set(status);
                    initLatch.countDown();
                };
                TextToSpeech instance;
                if (!"default".equals(reqEngine)) {
                    instance = new TextToSpeech(ctx.getApplicationContext(), listener, reqEngine);
                } else {
                    instance = new TextToSpeech(ctx.getApplicationContext(), listener);
                }
                ttsRef.set(instance);
            } catch (Throwable t) {
                initStatus.set(TextToSpeech.ERROR);
                initLatch.countDown();
            }
        });

        long waitedInit = 0;
        while (!initLatch.await(POLL_STEP_MS, TimeUnit.MILLISECONDS)) {
            if (callback != null && callback.isCancelled()) {
                shutdownSafe(mainHandler, ttsRef.get());
                throw new InterruptedException("Cancelled");
            }
            waitedInit += POLL_STEP_MS;
            if (waitedInit >= 20_000L) break;
        }

        TextToSpeech tts = ttsRef.get();
        if (initLatch.getCount() > 0 || tts == null || initStatus.get() != TextToSpeech.SUCCESS) {
            shutdownSafe(mainHandler, tts);
            throw new Exception("TTS init failed (engine=" + reqEngine + ", status=" + initStatus.get() + ")");
        }

        String activeEngine = reqEngine;
        if ("default".equals(activeEngine)) {
            try {
                String def = tts.getDefaultEngine();
                if (def != null && !def.isEmpty()) activeEngine = def;
            } catch (Exception ignored) {}
        }

        List<File> tempChunkFiles = new ArrayList<>();
        File mergedWav = new File(ctx.getCacheDir(), "us_tts_merged_" + System.currentTimeMillis() + ".wav");
        File m4aFile = null;

        try {
            // Check and configure language clearly instead of hanging blindly
            if (langTag != null && !langTag.trim().isEmpty()) {
                Locale loc = Locale.forLanguageTag(langTag.trim());
                int langRes = tts.setLanguage(loc);
                safeLog(callback, "Engine=" + activeEngine + ", setLanguage(" + langTag + ")=" + langRes);
                if (langRes == TextToSpeech.LANG_MISSING_DATA) {
                    throw new Exception("Voice data missing for " + langTag + " on " + activeEngine
                            + ". Download voice or pick another Voice Language.");
                } else if (langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                    throw new Exception("Language " + langTag + " not supported by " + activeEngine + ".");
                }
            } else {
                String voiceInfo = "unknown";
                try {
                    Voice v = tts.getVoice();
                    if (v != null && v.getLocale() != null) {
                        voiceInfo = v.getName() + " (" + v.getLocale().toLanguageTag() + ")";
                    }
                } catch (Exception ignored) {}
                safeLog(callback, "Engine=" + activeEngine + ", voice=" + voiceInfo);
            }

            float safeSpeed = Math.max(0.5f, Math.min(2.5f, speed));
            tts.setSpeechRate(safeSpeed);

            // Register UtteranceProgressListener ONCE before loop
            AtomicReference<ChunkState> activeState = new AtomicReference<>(null);
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String id) {
                    ChunkState st = activeState.get();
                    if (st != null && st.utteranceId.equals(id)) {
                        st.started.set(true);
                    }
                }

                @Override
                public void onDone(String id) {
                    ChunkState st = activeState.get();
                    if (st != null && st.utteranceId.equals(id)) {
                        st.ok.set(true);
                        st.latch.countDown();
                    }
                }

                @Override
                public void onError(String id) {
                    ChunkState st = activeState.get();
                    if (st != null && st.utteranceId.equals(id)) {
                        st.ok.set(false);
                        st.error.set("TTS synthesis error");
                        st.latch.countDown();
                    }
                }

                @Override
                public void onError(String id, int errorCode) {
                    ChunkState st = activeState.get();
                    if (st != null && st.utteranceId.equals(id)) {
                        st.ok.set(false);
                        st.error.set("TTS error code " + errorCode);
                        st.latch.countDown();
                    }
                }

                @Override
                public void onStop(String id, boolean interrupted) {
                    ChunkState st = activeState.get();
                    if (st != null && st.utteranceId.equals(id)) {
                        st.ok.set(false);
                        st.error.set(interrupted ? "TTS interrupted" : "TTS stopped");
                        st.latch.countDown();
                    }
                }
            });

            int totalChunks = chunks.size();
            for (int i = 0; i < totalChunks; i++) {
                if (callback != null && callback.isCancelled()) {
                    throw new InterruptedException("Cancelled");
                }

                String chunkText = chunks.get(i);
                int startPct = Math.max(2, (int) ((i * 75.0) / totalChunks));
                if (callback != null) {
                    callback.onProgress(startPct, "Audio " + (i + 1) + "/" + totalChunks + " (" + activeEngine + ")");
                }

                File chunkWav = new File(ctx.getCacheDir(), "us_tts_chunk_" + System.currentTimeMillis() + "_" + i + ".wav");
                File parent = chunkWav.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();

                String utteranceId = "us_pdf_utt_" + i + "_" + System.currentTimeMillis();
                ChunkState state = new ChunkState(utteranceId);
                activeState.set(state);

                Bundle params = new Bundle();
                params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId);
                long t0 = System.currentTimeMillis();
                int req = tts.synthesizeToFile(chunkText, params, chunkWav, utteranceId);
                if (req != TextToSpeech.SUCCESS) {
                    throw new Exception("synthesizeToFile rejected part " + (i + 1) + " (engine=" + activeEngine + ", ret=" + req + ")");
                }

                long elapsed = 0;
                long lastUiSec = 0;
                while (!state.latch.await(POLL_STEP_MS, TimeUnit.MILLISECONDS)) {
                    if (callback != null && callback.isCancelled()) {
                        try { tts.stop(); } catch (Exception ignored) {}
                        throw new InterruptedException("Cancelled");
                    }
                    elapsed = System.currentTimeMillis() - t0;
                    long sec = elapsed / 1000L;
                    if (sec >= 8 && sec != lastUiSec && (sec % 4 == 0)) {
                        lastUiSec = sec;
                        if (callback != null) {
                            callback.onProgress(startPct, "Audio " + (i + 1) + "/" + totalChunks + " (" + sec + "s)");
                        }
                    }
                    if (elapsed >= CHUNK_TIMEOUT_MS) {
                        safeLog(callback, "Timeout p" + (i + 1) + "/" + totalChunks
                                + " engine=" + activeEngine
                                + " len=" + chunkText.length()
                                + " onStart=" + state.started.get()
                                + " bytes=" + (chunkWav.exists() ? chunkWav.length() : -1));
                        try { tts.stop(); } catch (Exception ignored) {}
                        throw new Exception("TTS timed out on part " + (i + 1) + " (" + activeEngine
                                + ", started=" + state.started.get() + "). Try selecting Google TTS / Voice Language in Settings.");
                    }
                }

                if (!state.ok.get()) {
                    throw new Exception(state.error.get() + " on part " + (i + 1) + " (" + activeEngine + ")");
                }

                // Allow brief flush window for engines that fire onDone slightly before closing the WAV file
                int flushTries = 0;
                while ((!chunkWav.exists() || chunkWav.length() <= 44) && flushTries < 6) {
                    Thread.sleep(100);
                    flushTries++;
                }
                if (!chunkWav.exists() || chunkWav.length() <= 44) {
                    throw new Exception("Empty audio output on part " + (i + 1) + " (" + activeEngine + ")");
                }

                tempChunkFiles.add(chunkWav);
                if (i == 0 || totalChunks <= 5) {
                    safeLog(callback, "Part " + (i + 1) + "/" + totalChunks + " ok ("
                            + chunkWav.length() + "B, " + (System.currentTimeMillis() - t0) + "ms)");
                }

                if (callback != null) {
                    int donePct = (int) (((i + 1) * 75.0) / totalChunks);
                    callback.onProgress(donePct, "Audio " + (i + 1) + "/" + totalChunks + " done");
                }
            }

            if (callback != null) callback.onProgress(80, "Merging audio...");
            WavInfo baseInfo = mergeWavFiles(tempChunkFiles, mergedWav, callback);
            safeLog(callback, "Merged WAV " + baseInfo.sampleRate + "Hz " + baseInfo.channels + "ch "
                    + baseInfo.bitsPerSample + "bit " + mergedWav.length() + "B");

            for (File f : tempChunkFiles) f.delete();
            tempChunkFiles.clear();

            File finalSource = mergedWav;
            String ext = ".wav";
            String mime = "audio/wav";

            if ("m4a".equalsIgnoreCase(format)) {
                if (callback != null) callback.onProgress(86, "Compressing to M4A...");
                m4aFile = new File(ctx.getCacheDir(), "us_tts_out_" + System.currentTimeMillis() + ".m4a");
                boolean encoded = false;
                try {
                    if (baseInfo.bitsPerSample == 16 && baseInfo.sampleRate > 0 && baseInfo.channels > 0) {
                        encodeWavToM4a(mergedWav, baseInfo, m4aFile, callback);
                        encoded = m4aFile.exists() && m4aFile.length() > 100;
                    } else {
                        safeLog(callback, "M4A skipped: unsupported PCM format");
                    }
                } catch (InterruptedException ie) {
                    throw ie;
                } catch (Throwable t) {
                    safeLog(callback, "M4A fallback to WAV: " + t.getMessage());
                    encoded = false;
                }
                if (encoded) {
                    finalSource = m4aFile;
                    ext = ".m4a";
                    mime = "audio/mp4";
                }
            }

            if (callback != null) callback.onProgress(95, "Saving audio...");
            String finalName = PdfCreateAndShareHelper.sanitizeFileName(rawFileName, "US_Audio_" + System.currentTimeMillis(), ext);
            PdfCreateAndShareHelper.SavedFileItem saved = PdfCreateAndShareHelper.saveFileToPublicFolder(
                    ctx, finalSource, finalName, mime, true
            );

            if (callback != null) callback.onProgress(100, "Audio saved: " + saved.name);
            return saved;
        } finally {
            shutdownSafe(mainHandler, tts);
            for (File f : tempChunkFiles) {
                if (f != null && f.exists()) f.delete();
            }
            if (mergedWav.exists()) mergedWav.delete();
            if (m4aFile != null && m4aFile.exists()) m4aFile.delete();
        }
    }

    private static void shutdownSafe(Handler mainHandler, TextToSpeech tts) {
        if (tts == null) return;
        mainHandler.post(() -> {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Exception ignored) {}
        });
    }

    private static WavInfo parseWavHeader(File file) throws Exception {
        WavInfo info = new WavInfo();
        long fileLen = file.length();
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] header12 = new byte[12];
            raf.readFully(header12);
            String riff = new String(header12, 0, 4, StandardCharsets.US_ASCII);
            String wave = new String(header12, 8, 4, StandardCharsets.US_ASCII);
            if (!"RIFF".equals(riff) || !"WAVE".equals(wave)) {
                throw new Exception("Invalid WAV header from TTS engine");
            }
            long pos = 12;
            while (pos + 8 <= fileLen) {
                raf.seek(pos);
                byte[] ch = new byte[8];
                raf.readFully(ch);
                String chunkId = new String(ch, 0, 4, StandardCharsets.US_ASCII);
                long chunkSize = readLE32(ch, 4);
                pos += 8;
                if ("fmt ".equals(chunkId)) {
                    byte[] fmt = new byte[(int) Math.min(chunkSize, 32)];
                    raf.readFully(fmt);
                    if (fmt.length >= 16) {
                        info.channels = readLE16(fmt, 2);
                        info.sampleRate = (int) readLE32(fmt, 4);
                        info.bitsPerSample = readLE16(fmt, 14);
                    }
                } else if ("data".equals(chunkId)) {
                    info.dataOffset = pos;
                    if (chunkSize <= 0 || chunkSize > (fileLen - pos)) {
                        info.dataLength = fileLen - pos;
                    } else {
                        info.dataLength = chunkSize;
                    }
                    break;
                }
                pos += chunkSize + (chunkSize & 1L);
            }
        }
        return info;
    }

    private static WavInfo mergeWavFiles(List<File> inputs, File outFile, AudioCallback callback) throws Exception {
        WavInfo first = parseWavHeader(inputs.get(0));
        if (first.sampleRate <= 0 || first.channels <= 0 || first.bitsPerSample <= 0) {
            throw new Exception("Invalid WAV format: " + first.sampleRate + "Hz/" + first.channels + "ch");
        }
        long totalDataBytes = 0;

        try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(outFile))) {
            out.write(new byte[44]); // placeholder header
            byte[] buf = new byte[16384];
            for (File f : inputs) {
                if (callback != null && callback.isCancelled()) throw new InterruptedException("Cancelled");
                WavInfo wi = parseWavHeader(f);
                if (wi.sampleRate != first.sampleRate || wi.channels != first.channels || wi.bitsPerSample != first.bitsPerSample) {
                    safeLog(callback, "Warn: WAV mismatch " + wi.sampleRate + "Hz vs " + first.sampleRate + "Hz");
                }
                try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(f))) {
                    long skipLeft = wi.dataOffset;
                    while (skipLeft > 0) {
                        long s = in.skip(skipLeft);
                        if (s <= 0) break;
                        skipLeft -= s;
                    }
                    long remaining = wi.dataLength;
                    while (remaining > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                        if (n <= 0) break;
                        out.write(buf, 0, n);
                        totalDataBytes += n;
                        remaining -= n;
                    }
                }
            }
            out.flush();
        }

        try (RandomAccessFile raf = new RandomAccessFile(outFile, "rw")) {
            raf.seek(0);
            raf.write(buildWavHeader(totalDataBytes, first.sampleRate, first.channels, first.bitsPerSample));
        }
        first.dataOffset = 44;
        first.dataLength = totalDataBytes;
        return first;
    }

    private static byte[] buildWavHeader(long dataSize, int sampleRate, int channels, int bitsPerSample) {
        long byteRate = (long) sampleRate * channels * bitsPerSample / 8;
        int blockAlign = channels * bitsPerSample / 8;
        long totalSize = dataSize + 36;
        byte[] h = new byte[44];
        h[0] = 'R'; h[1] = 'I'; h[2] = 'F'; h[3] = 'F';
        writeLE32(h, 4, totalSize);
        h[8] = 'W'; h[9] = 'A'; h[10] = 'V'; h[11] = 'E';
        h[12] = 'f'; h[13] = 'm'; h[14] = 't'; h[15] = ' ';
        writeLE32(h, 16, 16);
        writeLE16(h, 20, 1); // PCM
        writeLE16(h, 22, channels);
        writeLE32(h, 24, sampleRate);
        writeLE32(h, 28, byteRate);
        writeLE16(h, 32, blockAlign);
        writeLE16(h, 34, bitsPerSample);
        h[36] = 'd'; h[37] = 'a'; h[38] = 't'; h[39] = 'a';
        writeLE32(h, 40, dataSize);
        return h;
    }

    private static int readLE16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long readLE32(byte[] b, int off) {
        return (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }

    private static void writeLE16(byte[] b, int off, int val) {
        b[off] = (byte) (val & 0xFF);
        b[off + 1] = (byte) ((val >> 8) & 0xFF);
    }

    private static void writeLE32(byte[] b, int off, long val) {
        b[off] = (byte) (val & 0xFF);
        b[off + 1] = (byte) ((val >> 8) & 0xFF);
        b[off + 2] = (byte) ((val >> 16) & 0xFF);
        b[off + 3] = (byte) ((val >> 24) & 0xFF);
    }

    // Native Android MediaCodec PCM -> AAC -> M4A (no FFmpeg needed)
    private static void encodeWavToM4a(File wavFile, WavInfo info, File outM4a, AudioCallback callback) throws Exception {
        String mime = MediaFormat.MIMETYPE_AUDIO_AAC;
        MediaFormat format = MediaFormat.createAudioFormat(mime, info.sampleRate, info.channels);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, info.channels > 1 ? 96000 : 64000);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);

        MediaCodec codec = MediaCodec.createEncoderByType(mime);
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        codec.start();

        MediaMuxer muxer = new MediaMuxer(outM4a.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int trackIndex = -1;
        boolean muxerStarted = false;
        boolean inputDone = false;
        boolean outputDone = false;
        int eosRetry = 0;
        long totalFramesRead = 0;
        int bytesPerFrame = Math.max(2, info.channels * (info.bitsPerSample / 8));
        byte[] pcmBuf = new byte[8192];
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(wavFile))) {
            long skip = info.dataOffset;
            while (skip > 0) {
                long s = in.skip(skip);
                if (s <= 0) break;
                skip -= s;
            }

            while (!outputDone) {
                if (callback != null && callback.isCancelled()) {
                    throw new InterruptedException("Cancelled");
                }
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int maxRead = Math.min(inBuf.remaining(), pcmBuf.length);
                            int n = in.read(pcmBuf, 0, maxRead);
                            if (n <= 0) {
                                long pts = (totalFramesRead * 1_000_000L) / info.sampleRate;
                                codec.queueInputBuffer(inIdx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                inBuf.put(pcmBuf, 0, n);
                                long pts = (totalFramesRead * 1_000_000L) / info.sampleRate;
                                totalFramesRead += (n / bytesPerFrame);
                                codec.queueInputBuffer(inIdx, 0, n, pts, 0);
                            }
                        }
                    }
                }

                int outIdx = codec.dequeueOutputBuffer(bufferInfo, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(codec.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    }
                } else if (outIdx >= 0) {
                    eosRetry = 0;
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0;
                    }
                    if (bufferInfo.size > 0 && muxerStarted && outBuf != null) {
                        outBuf.position(bufferInfo.offset);
                        outBuf.limit(bufferInfo.offset + bufferInfo.size);
                        muxer.writeSampleData(trackIndex, outBuf, bufferInfo);
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone) {
                    eosRetry++;
                    if (eosRetry > 300) {
                        break;
                    }
                }
            }
        } finally {
            try { codec.stop(); } catch (Exception ignored) {}
            try { codec.release(); } catch (Exception ignored) {}
            try {
                if (muxerStarted) muxer.stop();
            } catch (Exception ignored) {}
            try { muxer.release(); } catch (Exception ignored) {}
        }
    }
}
