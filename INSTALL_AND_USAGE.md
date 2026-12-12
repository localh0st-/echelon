# Installing & Using Echelon v0.4.0 (Pre-Release) on Google Pixel 11 Pro

> **Versioning**: Active pre-release builds use `0.x.x` (`v0.1.0` initial build -> `v0.2.0` transcriptions feed -> `v0.3.0` post-hoc song inverse wave, ANC fallback & translation -> **`v0.4.0`** dual conversation/word confidence, non-spatial labels, Gemini 4 Hydrogen/Neon/Carbon & external speaker test). `1.0.0` is reserved for the final release.

## 1. Installing / Updating the APK
1. Download **`Echelon-v0.4.0-pixel11pro.apk`** from this Google Drive folder onto your Pixel 11 Pro.
2. Tap the APK in **Files** or **Downloads** and tap **Install** / **Update** (`versionCode = 5`, installs cleanly over any previous build).
3. Open **Echelon** and grant **Microphone** permission when tapping **Start Live Mic**.

## 2. What's New in `v0.4.0-pixel11pro`
- **Dual Confidence Ratings (Conversation Confidence + Word Confidence)**:
  - **Conversation Confidence (`XX% conv`)** is now the primary confidence score on every lane card, transcript row, and the **Minimum Conversation Confidence** filter in Settings — measuring how certain Echelon is that an isolated lane is a real, coherent conversation thread (rather than bleed, noise, or fragmented overlap).
  - **Word Confidence (`XX% words`)** is kept alongside it on every utterance and inside the **Confidence Breakdown** bottom sheet, together with per-span `✦AI` contextual reconstruction markers and Stem SNR.
- **Honest Non-Spatial Single-Mic Labels**:
  - Removed speculative room positions (`Booth Left`, `Counter Table`, `Patio Door`, distances in meters). Lanes now use honest acoustic descriptors based on vocal register, topic, and relative signal strength (`Dominant`, `Mid-level`, `Faint`).
- **Gemini 4 (`Hydrogen`, `Neon`, `Carbon`) & Custom Model Support**:
  - Open **Settings -> Gemini API Key & Model** to pick **`gemini-4-hydrogen`**, **`gemini-4-neon`**, **`gemini-4-carbon`**, **`gemini-3.8-flash`**, **`gemini-3.6-flash`**, or enter any custom model ID.
  - All three Gemini 4 models support audio input with a **1,048,576-token unified context window** and **65,536-token synchronous max output**.
  - **Tier note**: `gemini-4-hydrogen` offers a rate-limited Free tier (and Paid tier), while **`gemini-4-neon`** and **`gemini-4-carbon`** require a **Paid-tier** Google AI Studio API key. If a request hits HTTP `429` (rate limit) or `403` (tier restriction), Echelon automatically falls back to lighter available models and then on-device Gemini Nano / Speech Pipe ASR.
- **External Speaker Real-World Test & Standalone Test Audio Samples**:
  - Pair a Bluetooth or USB speaker, place it a few feet from your Pixel 11 Pro, tap **Start Live Mic**, and tap the **Speaker icon** in the top bar to stream a realistic multi-conversation + café music WAV test track out to the external speaker while Echelon captures and isolates it acoustically.
  - You can also download the 3 standalone 16 kHz WAV files from the **`Test Audio Samples/`** subfolder in this Google Drive folder (`echelon_test_crowded_cafe_mix.wav`, `echelon_test_crowded_cafe_no_music.wav`, and `echelon_test_venue_music_reference.wav`) to play from a laptop/external speaker or import directly via the **WAV** button in the top bar.

## 3. Core Capabilities (from `v0.1.0`–`v0.3.0`)
- **Post-Hoc Song Lookup & Inverse Wave Subtraction**: 24-second circular raw PCM buffer + Gemini Audio ID + free Apple iTunes preview lookup + two-pass NLMS room-impulse inverse wave cancellation (`Identify Song & Re-Clean`).
- **ANC-Style Blind Anti-Phase Fallback**: Automatic delayed-reference NLMS Adaptive Line Enhancer (`AncFallbackCanceller`) whenever a song match fails or is unavailable.
- **Time-Domain Voice Peeling**: Subtracts phase-matched foreground speech from the background buffer (`VoicePeelCanceller`).
- **Multilingual Auto-Translation**: Automatic language detection and `LANG → TARGET` translation via Gemini Multimodal + Pixel native `TranslationManager` (zero `.so` bloat).

