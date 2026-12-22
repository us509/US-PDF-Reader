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

    public interface AudioCallback {
        void onProgress(int percent, String status);
        boolean isCancelled();
    }

    private static class WavInfo {
        int sampleRate = 22050;
        int channels = 1;
        int bitsPerSample = 16;
        long dataOffset = 44;
        long dataLength = 0;
    }

    // Split text safely along sentence/punctuation boundaries (under Android TTS 4000-char limit)
    public static List<String> splitIntoChunks(String text, int maxChunkSize) {
        List<String> chunks = new ArrayList<>();
        if (text == null) return chunks;
        String clean = text.replace("\r\n", "\n").replace("\r", "\n").trim();
        if (clean.isEmpty()) return chunks;

        int pos = 0;
        int len = clean.length();
        while (pos < len) {
            if (len - pos <= maxChunkSize) {
                String tail = clean.substring(pos).trim();
                if (!tail.isEmpty()) chunks.add(tail);
                break;
            }
            int end = pos + maxChunkSize;
            int splitAt = -1;

            // Prefer paragraph/newline, then sentence endings (English + Urdu)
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
            if (!part.isEmpty()) chunks.add(part);
            pos = splitAt;
        }
        return chunks;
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
        List<String> chunks = splitIntoChunks(fullText, 2400);
        if (chunks.isEmpty()) throw new IllegalArgumentException("Text is empty");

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
                if (enginePackage != null && !enginePackage.trim().isEmpty()) {
                    instance = new TextToSpeech(ctx.getApplicationContext(), listener, enginePackage.trim());
                } else {
                    instance = new TextToSpeech(ctx.getApplicationContext(), listener);
                }
                ttsRef.set(instance);
            } catch (Throwable t) {
                initStatus.set(TextToSpeech.ERROR);
                initLatch.countDown();
            }
        });

        boolean inited = initLatch.await(15, TimeUnit.SECONDS);
        TextToSpeech tts = ttsRef.get();
        if (!inited || tts == null || initStatus.get() != TextToSpeech.SUCCESS) {
            shutdownSafe(mainHandler, tts);
            throw new Exception("TTS engine failed to initialize");
        }

        List<File> tempChunkFiles = new ArrayList<>();
        File mergedWav = new File(ctx.getCacheDir(), "us_tts_merged_" + System.currentTimeMillis() + ".wav");
        File m4aFile = null;

        try {
            if (langTag != null && !langTag.trim().isEmpty()) {
                Locale loc = Locale.forLanguageTag(langTag.trim());
                tts.setLanguage(loc);
            }
            float safeSpeed = Math.max(0.5f, Math.min(2.5f, speed));
            tts.setSpeechRate(safeSpeed);

            int totalChunks = chunks.size();
            for (int i = 0; i < totalChunks; i++) {
                if (callback != null && callback.isCancelled()) {
                    throw new InterruptedException("Cancelled");
                }
                File chunkWav = new File(ctx.getCacheDir(), "us_tts_chunk_" + System.currentTimeMillis() + "_" + i + ".wav");
                String utteranceId = "us_pdf_utt_" + i + "_" + System.currentTimeMillis();
                CountDownLatch chunkLatch = new CountDownLatch(1);
                AtomicBoolean ok = new AtomicBoolean(false);
                AtomicReference<String> errMsg = new AtomicReference<>("TTS error");

                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String id) {}

                    @Override
                    public void onDone(String id) {
                        if (utteranceId.equals(id)) {
                            ok.set(true);
                            chunkLatch.countDown();
                        }
                    }

                    @Override
                    public void onError(String id) {
                        if (utteranceId.equals(id)) {
                            ok.set(false);
                            errMsg.set("TTS synthesis error");
                            chunkLatch.countDown();
                        }
                    }

                    @Override
                    public void onError(String id, int errorCode) {
                        if (utteranceId.equals(id)) {
                            ok.set(false);
                            errMsg.set("TTS error code: " + errorCode);
                            chunkLatch.countDown();
                        }
                    }
                });

                Bundle params = new Bundle();
                params.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId);
                int req = tts.synthesizeToFile(chunks.get(i), params, chunkWav, utteranceId);
                if (req != TextToSpeech.SUCCESS) {
                    throw new Exception("synthesizeToFile rejected chunk " + (i + 1));
                }

                // Generous timeout for longer offline TTS chunks
                boolean done = chunkLatch.await(180, TimeUnit.SECONDS);
                if (!done) throw new Exception("TTS timed out on part " + (i + 1));
                if (!ok.get() || !chunkWav.exists() || chunkWav.length() <= 44) {
                    throw new Exception(errMsg.get() + " on part " + (i + 1));
                }

                tempChunkFiles.add(chunkWav);
                if (callback != null) {
                    int pct = (int) (((i + 1) * 75.0) / totalChunks);
                    callback.onProgress(pct, "Audio part " + (i + 1) + " of " + totalChunks);
                }
            }

            if (callback != null) callback.onProgress(80, "Merging audio...");
            WavInfo baseInfo = mergeWavFiles(tempChunkFiles, mergedWav, callback);

            // Clean up chunk files immediately to free phone storage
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
                    if (baseInfo.bitsPerSample == 16) {
                        encodeWavToM4a(mergedWav, baseInfo, m4aFile, callback);
                        encoded = m4aFile.exists() && m4aFile.length() > 100;
                    }
                } catch (Exception ignored) {
                    encoded = false;
                }
                if (encoded) {
                    finalSource = m4aFile;
                    ext = ".m4a";
                    mime = "audio/mp4";
                }
            }

            if (callback != null) callback.onProgress(95, "Saving audio to Music folder...");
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
                throw new Exception("Invalid WAV file");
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
                    info.channels = readLE16(fmt, 2);
                    info.sampleRate = (int) readLE32(fmt, 4);
                    info.bitsPerSample = readLE16(fmt, 14);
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
        long totalDataBytes = 0;

        try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(outFile))) {
            out.write(new byte[44]); // placeholder header
            byte[] buf = new byte[16384];
            for (File f : inputs) {
                if (callback != null && callback.isCancelled()) throw new InterruptedException("Cancelled");
                WavInfo wi = parseWavHeader(f);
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

        // Write final 44-byte RIFF header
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
