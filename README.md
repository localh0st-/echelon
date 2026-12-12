# Echelon

**Single-Microphone Overlapping Conversation Isolator & Hybrid AI Decoder for Android — Optimized for Google Pixel 11 Pro**

Echelon reduces sensory overload in crowded environments (cafés, restaurants, conferences, transit) by splitting a **single microphone stream** into two simultaneous processing paths:

1. **Real-Time Foreground Stream (<16 ms DSP hop)**
   - Isolates the primary speaker (or a user-pinned voiceprint) using STFT adaptive noise-floor tracking, harmonic comb filtering, and Wiener soft masking (`RealtimeForegroundIsolator`).
   - Streams the **DSP-isolated foreground PCM** directly through a zero-mic-contention pipe to **Pixel 11 Pro AICore Gemini Nano v4** (`com.google.mlkit:genai-speech-recognition`) with automatic fallback to Android's on-device `SpeechRecognizer`.
   - Optional **low-latency live audio monitoring** strictly gated to connected Bluetooth 6.0 LE Audio earbuds, Bluetooth A2DP, or USB-C/wired headphones.

2. **Interval-Batched Background Conversations (4s / 6s / 8s / 10s + 1.2s Overlap)**
   - Runs **on-device single-channel multi-speaker separation** (`MonoMultiSpeakerSeparator`) via multi-pitch ($F_{0,1}, F_{0,2}$) harmonic salience, 16-D log-Mel voiceprints, cross-batch `SpeakerRegistry` tracking, and Ideal Ratio Mask (IRM) WAV stem synthesis.
   - Decodes overlapping speech via **Gemini Multimodal AI** (`gemini-3.8-flash` with auto-discovery fallback) or **on-device Gemini Nano v4 + DSP fallback**, returning calibrated confidence ratings (`0%–100%`), acoustic clarity, overlap severity, and **`✦AI` markers** distinguishing clear acoustic words from contextually reconstructed spans.

## Pixel 11 Pro Optimizations
- **UNPROCESSED Audio HAL (`Pixel11ProOptimizer`)**: Bypasses stock voice-call AGC and noise suppression so quieter background conversations are preserved prior to separation.
- **Dynamic Microphone Direction Beam**: Controls Android's `MicrophoneDirection` field dimension (`Facing Crowd`, `Near Speaker`, or `360° Room`), tightening focus when a speaker is locked.
- **Tensor G6 AICore & Thermal Governor**: Warms up Gemini Nano v4 and reads `PowerManager.getThermalHeadroom` to adaptively scale batch cadence under sustained load.
- **Titan M3 StrongBox KeyStore**: Hardware-backed AES-256-GCM encryption (`setIsStrongBoxBacked(true)`) for stored Gemini API keys.
- **16 KB Memory Page Size Alignment**: Built with `useLegacyPackaging = false` and verified with `zipalign -c -P 16`.
- **Super Actua 6.3" LTPO OLED UI**: Pure `#040608` true-black OLED palette, edge-to-edge cutout clearance, LTPO-friendly telemetry throttling, and Pixel haptics.

## Build & Test
```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```
