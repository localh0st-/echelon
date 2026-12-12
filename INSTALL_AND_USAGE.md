# Installing & Using Echelon v1.2.0 on Google Pixel 11 Pro

## 1. Installing / Updating the APK
1. Download **`Echelon-v1.2.0-pixel11pro.apk`** from this Google Drive folder onto your Pixel 11 Pro.
2. Tap the APK in **Files** or **Downloads** and tap **Install** / **Update** (`versionCode = 3`, installs seamlessly over `v1.0.0` / `v1.1.0`).
3. Open **Echelon** and grant **Microphone** permission when tapping **Start Live Mic**.

## 2. New in v1.2.0: Post-Hoc Song Lookup, Inverse Wave + ANC Fallback & Live Translation
- **After-the-Fact (Post-Hoc) Song Inverse Wave Subtraction**:
  - Echelon keeps a 24-second circular raw buffer of single-microphone audio.
  - When venue music is detected via **Gemini Audio ID** (or built-in **Venue Simulator**), Echelon fetches the clean 30-second public catalog preview (Apple iTunes Search API, no extra API key), decodes it on-device to 16 kHz PCM, phase-aligns the track after the fact, and runs **two-pass NLMS room-impulse inverse wave subtraction** before multi-speaker separation and transcription.
  - Tap **Identify Song & Re-Clean** on the **Song Lookup & Post-Hoc Inverse Wave** card at any time to retroactively strip background music from the buffered clip.
- **ANC-Style Blind Anti-Phase Cancellation on Failed Matches**:
  - Whenever song lookup returns no match (live band, remix, unlisted track, or offline), Echelon automatically engages **`AncFallbackCanceller`** — a delayed-reference NLMS Adaptive Line Enhancer that synthesizes an anti-phase waveform for steady music beds, basslines, and ambient drones while preserving speech transients.
  - In **Sim Crowd** mode, tap **Sim: Failed Match (ANC)** vs **Sim: Matched Song** to compare matched-reference inverse wave against blind ANC fallback live!
- **Time-Domain Voice Peeling**:
  - Subtracts phase-matched foreground speech from the raw mixture via `VoicePeelCanceller` so quieter background conversations stand out cleanly in batch decoding.
- **Multilingual Auto-Translation**:
  - Automatically detects spoken languages (e.g. Spanish, French, German, Japanese, Korean, Chinese) via **Gemini Multimodal** and **Pixel Native `TranslationManager` (Live Translate)** — zero APK bloat — displaying a `LANG → TARGET` badge, translated text, and optional original words underneath. Configure your target language in **Settings**.
