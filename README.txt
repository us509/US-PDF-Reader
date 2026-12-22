US PDF Reader (Java Android Project v1.1)
=========================================
App Name: US PDF Reader
Package Name: com.usman.uspdfreader
Version: 1.1 (versionCode 2)
Compile/Target SDK: 34 | Min SDK: 24 | Java: 17 | ABI: arm64-v8a (64-bit phones)

What's New in v1.1:
- Gemini-only Online Mode (Groq and OpenRouter removed for a cleaner, simpler UI)
- 64-bit phone-only APK (abiFilters 'arm64-v8a' removes x86/x86_64/32-bit libs while keeping offline ML Kit OCR bundled)
- Removed Close button from Main bar (use phone Back / Home buttons; background jobs keep running)
- Fixed Audio TTS 0% timeout: 550-char chunks, live %, single UtteranceProgressListener, setLanguage check, onStop support, 400ms cancel polling, text sanitizer, and detailed engine logs
- Persisted FEATURE STATUS in SharedPreferences so Report stays accurate across screens and restarts
- Safe Copy All / Copy Pages (guards Android clipboard limit) + Save as .txt export
- Docs tab in Saved Files lists both PDF and TXT files (Open, Share, Delete)
- PDFBox mixed memory mode (10 MB RAM cap spilling excess to cacheDir) for safer large-PDF reading
- Gemini thinkingConfig retry fallback + respects user-selected Gemini model first + skips dead models on HTTP 401/403
- Tighter MediaStore folder query (Documents/US PDF Reader/ and Music/US PDF Reader/)

Output Folders:
- PDFs & TXT exports: Documents/US PDF Reader/
- Audios: Music/US PDF Reader/
