# Echelon (`0.x.x` Pre-Release)

**Single-Microphone Overlapping Voice Detector & Multi-Voice Speech-to-Text Transcriber for Android — Optimized for Google Pixel 11 Pro**

> **Release Track**: Pre-release builds follow `0.x.x` (`v0.1.0` -> `v0.2.0` -> `v0.3.0` -> `v0.4.0` -> `v0.5.0` -> `v0.5.1` -> `v0.5.2` -> `v0.5.3` -> **`v0.6.0`** pure overlap detection & high-recall multi-voice transcription); `1.x.x` is reserved for the final production release.

Echelon reduces sensory overload in crowded venues by focusing first on **clean, unmodified speech-to-text recall** and **accurate simultaneous multi-voice overlap detection** from a **single microphone stream**:

1. **Pure Overlap Detection & Clean Live Speech-to-Text (`OverlapAndSpeakerAnalyzer` + `MicInputConditioner`)**
   - Feeds **clean, conditioned PCM** (DC block + warm `6x` baseline gain & fast `~80 ms` speech-onset ramp on Pixel `UNPROCESSED` audio, **zero comb-notching or attenuation**) straight into **Pixel 11 Pro AICore Gemini Nano v4** or **Android `EXTRA_AUDIO_SOURCE` SpeechRecognizer**.
   - Runs a non-destructive STFT multi-cue analyzer in parallel (`2048`-hop / `~32.7 s` timestamped ring buffer) combining dual harmonic-comb detection, super-/sub-harmonic pitch guards, and a `640 ms` rolling cross-talk tracker to accurately report `1 Voice`, `Overlap • 2 Voices`, or `3 Voices` with pitch readouts.
   - Eliminates dropped live hops across session recycles and stem recovery via ready-gated `12.8 s` PCM buffering and pending-partial flushing (`PlatformPcmSpeechTranscriber`).

2. **Unified Speaker Lanes & Intelligibility-Preserving Multi-Voice Recovery**
   - Attributes finalized live utterances and batch/Gemini utterances into the **exact same `SpeakerRegistry` lanes**, complete with replayable clean `.wav` clips.
   - Uses competing-harmonic notching (`<2800 Hz`, consonants preserved above `2800 Hz`) and `±4`-frame raised-cosine envelopes in `MonoMultiSpeakerSeparator` so overlapping stems stay intelligible for ASR.
   - Optional audio enhancements (**Post-Hoc Song Lookup & Inverse Wave**, **ANC Blind Fallback**, **Time-Domain Voice Peel**, and **Auto-Translation**) remain available in Settings but default **OFF** for maximum transcription recall.

3. **Interval-Batched Background Conversations, Dual Confidence Ratings & Live Translation**
   - Separates overlapping speakers (`MonoMultiSpeakerSeparator`) with cross-batch `SpeakerRegistry` tracking and playable isolated WAV stems.
   - Uses **honest single-mic acoustic labels** (vocal register, topic, and relative signal level such as `Dominant` / `Mid-level` / `Faint`) instead of speculative physical room coordinates.
   - Tracks **Conversation Confidence** (primary metric: likelihood that a lane is a genuine, coherent, isolated conversation thread) alongside **Word / Transcript Confidence** (`0%–100%` + `✦AI` contextual reconstruction markers) and `LANG → TARGET` translations.
   - Supports **Gemini 4 (`gemini-4-hydrogen`, `gemini-4-neon`, `gemini-4-carbon`)**, Flash models, custom model IDs, and automatic `429`/tier fallback to lighter models and on-device Gemini Nano.

4. **Cloud API Toggle (Disabled by Default), Live Usage Metering, Billing/Quota Guardrails & In-App Field Guide**
   - **Disabled by Default & 1-Tap Dashboard Toggle**: Cloud Gemini API calls start **OFF** so zero requests happen unexpectedly. Flip the switch on the main dashboard (`ApiControlAndUsageBar`) or in Settings to pause/resume Cloud AI while keeping your Titan M3-encrypted key saved.
   - **Live Usage & Quota Protection (`ApiUsageTracker`)**: Displays session calls, rolling RPM, input/output tokens from `usageMetadata`, daily RPD, and estimated USD spend. Supports 1-tap presets (`Free Safe`, `$1/day`, `$5/day`, `Unlimited`), RPM/RPD/budget caps, exponential `429` cooldown backoff (respecting `Retry-After`), and automatic **Billing Quota Lock** on HTTP `402`/billing exhaustion with seamless fallback to 100% on-device mode.
   - **In-App Field Guide (`?` Button)**: Tap the `?` icon in the top bar (or from Settings) for a calm, categorized reference explaining every icon, badge, confidence rating, quota rule, and setting.

5. **External Speaker Real-World Testing**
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
