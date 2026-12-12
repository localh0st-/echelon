# Installing & Using Echelon v0.3.0 (Pre-Release) on Google Pixel 11 Pro

> **Versioning**: Active pre-release builds use `0.x.x` (`v0.1.0` initial build -> `v0.2.0` transcriptions feed -> **`v0.3.0`** post-hoc song inverse wave, ANC fallback & translation). `1.0.0` is reserved for the final release.

## 1. Installing / Updating the APK
1. Download **`Echelon-v0.3.0-pixel11pro.apk`** from this Google Drive folder onto your Pixel 11 Pro.
2. Tap the APK in **Files** or **Downloads** and tap **Install** / **Update** (`versionCode = 4`, installs cleanly over any previous build).
3. Open **Echelon** and grant **Microphone** permission when tapping **Start Live Mic**.

## 2. Highlights in `v0.3.0-pixel11pro`
- **After-the-Fact (Post-Hoc) Song Lookup & Inverse Wave Subtraction**:
  - Retains a 24-second circular raw buffer of single-microphone audio.
  - When venue music is detected via **Gemini Audio ID** (or the built-in **Venue Simulator**), Echelon fetches the clean 30-second public catalog preview (Apple iTunes Search API, no extra API key), decodes it on-device to 16 kHz PCM, phase-aligns the track after the fact, and runs **two-pass NLMS room-impulse inverse wave subtraction** before multi-speaker separation and transcription.
  - Tap **Identify Song & Re-Clean** on the **Song Lookup & Post-Hoc Inverse Wave** card at any time to retroactively strip background music from buffered audio.
- **ANC-Style Blind Anti-Phase Cancellation on Failed Matches**:
  - Whenever song lookup returns no match (live band, remix, unlisted track, or offline), Echelon automatically engages **`AncFallbackCanceller`** — a delayed-reference NLMS Adaptive Line Enhancer (`48`-sample delay, `64` taps) that synthesizes an anti-phase waveform for steady music beds, basslines, and ambient drones while preserving speech transients.
  - In **Sim Crowd** mode, toggle **Sim: Failed Match (ANC)** vs **Sim: Matched Song** to compare matched-reference inverse wave against blind ANC fallback live.
- **Time-Domain Voice Peeling**:
  - Subtracts phase-matched foreground speech from the raw mixture via `VoicePeelCanceller` so quieter background conversations stand out cleanly in batch decoding.
- **Multilingual Auto-Translation**:
  - Automatically detects spoken languages (e.g., Spanish, French, German, Japanese, Korean, Chinese) via **Gemini Multimodal** and **Pixel Native `TranslationManager` (Live Translate)** — zero extra APK bloat — displaying a `LANG → TARGET` badge, translated text, and optional original words underneath. Configure your target language in **Settings**.
