US PDF Reader (Java Android Project v1.0)
=========================================
App Name: US PDF Reader
Package Name: com.usman.uspdfreader
Compile/Target SDK: 34 | Min SDK: 24 | Java: 17

Included Features:
- Offline Scan Mode (PDFBox-Android for digital PDFs + Google ML Kit OCR for scanned English/Latin pages)
- Online AI Scan Mode (Gemini 18-page Parts with thinkingBudget=0, Groq 3-page Parts, OpenRouter 5-page Parts, 3-3-3 key rotation = 9 keys, 20 languages)
- True Background ForegroundService (continues scanning/creating PDF/generating audio even if you tap Close)
- Auto-Save & Resume progress per PDF
- Google Docs-style PDF Creator (Text -> PDF with English/Urdu/Arabic RTL support, A4/Letter, Font sizes, Page X of Y, plus Images -> PDF)
- Offline TTS Audio Generator (Google TTS / US TTS / any installed engine, long text chunking, WAV merge + native MediaCodec M4A compression)
- Saved Files Manager (Open/Play, Share via FileProvider/MediaStore, Delete with confirmation)
- Clean accessible bottom-anchored UI (Select, Scan, Create, Settings, Close; Prev, Next, Copy, Audio, Back)
- Persistent Diagnostic Error Report

Output Folders:
- Created PDFs: Documents/US PDF Reader/
- Created Audios: Music/US PDF Reader/

Build Notes:
1. Extract this ZIP into a folder and open USPDFReader/ in AndroidIDE or Android Studio.
2. Let Gradle sync (requires internet once to download PDFBox, ML Kit, OkHttp, AndroidX).
3. Run Build / Assemble Debug APK.
