# Echelon (`0.x.x` Pre-Release)

**Single-Microphone Overlapping Conversation Isolator, Post-Hoc Song Inverse-Wave Canceller & Hybrid AI Decoder/Translator for Android — Optimized for Google Pixel 11 Pro**

> **Release Track**: Pre-release builds follow `0.x.x` (`v0.1.0` -> `v0.2.0` -> `v0.3.0` -> **`v0.4.0`**); `1.x.x` is reserved for the final production release.

Echelon reduces sensory overload in crowded venues (cafés, bars, restaurants, conferences, transit) by splitting a **single microphone stream** into real-time foreground and interval-batched background pipelines:

1. **Real-Time Foreground Stream (<16 ms DSP hop)**
   - Isolates the primary speaker (or a user-pinned voiceprint) using STFT adaptive noise-floor tracking, harmonic comb filtering, and Wiener soft masking (`RealtimeForegroundIsolator`).
   - Streams DSP-isolated foreground PCM over a zero-mic-conflict `ParcelFileDescriptor` pipe to **Pixel 11 Pro AICore Gemini Nano v4** (`com.google.mlkit:genai-speech-recognition`) or **Android `EXTRA_AUDIO_SOURCE` SpeechRecognizer** (`PlatformPcmSpeechTranscriber`).
   - Time-domain **Voice Peeling** (`VoicePeelCanceller`) subtracts phase-matched foreground speech from the background buffer.
   - Optional **low-latency live audio monitoring** strictly gated to connected Bluetooth 6.0 LE Audio earbuds, Bluetooth A2DP, or USB-C/wired headphones.

2. **Post-Hoc Song Lookup, Inverse Wave Subtraction & ANC Blind Fallback**
   - Retains a 24-second raw PCM buffer so background venue music can be identified via **Gemini Audio ID** + free **Apple iTunes Search catalog previews** (`AudioPreviewDecoder`), phase-aligned after the fact (`InverseWaveCanceller`), and cancelled via **two-pass NLMS room-impulse anti-phase subtraction** prior to speaker separation.
   - Automatically engages **ANC-Style Blind Anti-Phase Cancellation** (`AncFallbackCanceller`, delayed-reference NLMS Adaptive Line Enhancer) whenever song lookup fails or alignment does not lock.

3. **Interval-Batched Background Conversations, Dual Confidence Ratings & Live Translation**
   - Separates overlapping speakers (`MonoMultiSpeakerSeparator`) with cross-batch `SpeakerRegistry` tracking and playable isolated WAV stems.
   - Uses **honest single-mic acoustic labels** (vocal register, topic, and relative signal level such as `Dominant` / `Mid-level` / `Faint`) instead of speculative physical room coordinates.
   - Tracks **Conversation Confidence** (primary metric: likelihood that a lane is a genuine, coherent, isolated conversation thread) alongside **Word / Transcript Confidence** (`0%–100%` + `✦AI` contextual reconstruction markers) and `LANG → TARGET` translations.
   - Supports **Gemini 4 (`gemini-4-hydrogen`, `gemini-4-neon`, `gemini-4-carbon`)**, Flash models, custom model IDs, and automatic `429`/tier fallback to lighter models and on-device Gemini Nano.

4. **External Speaker Real-World Testing**
   - Built-in **External Speaker Test** (`ExternalSpeakerTestPlayer`) streams a bundled spoken multi-conversation + café music test WAV to a connected Bluetooth/USB speaker so you can test the live microphone acoustically in a real room.
   - Standalone 16 kHz WAV test tracks (crowded café mix, clean overlapping speech without music, and venue music reference) are provided separately in the project's Google Drive `Test Audio Samples/` folder.

## Pixel 11 Pro Optimizations
- **UNPROCESSED Audio HAL & Dynamic `MicrophoneDirection` Beamforming** (`Pixel11ProOptimizer`)
- **Tensor G6 AICore Gemini Nano v4** (dual foreground/stem clients) & **Thermal Headroom Governor**
- **Titan M3 StrongBox KeyStore** (`AES-256-GCM`) for Gemini API keys
- **16 KB Memory Page Size Alignment** (`zipalign -c -P 16` verified)
- **Super Actua 6.3" LTPO OLED** true-black `#040608` UI & Pixel haptics

## Build & Test
```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```
