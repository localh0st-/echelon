# Installing & Using Echelon v0.6.0 (Pre-Release) on Google Pixel 11 Pro

> **Versioning**: Active pre-release builds use `0.x.x` (`v0.1.0` -> `v0.2.0` -> `v0.3.0` -> `v0.4.0` -> `v0.5.0` -> `v0.5.1` -> `v0.5.2` -> `v0.5.3` -> **`v0.6.0`** pure overlap detection & high-recall multi-voice transcription). `1.0.0` is reserved for the final release.

## 1. Installing / Updating the APK
1. Download **`Echelon-v0.6.0-pixel11pro.apk`** from this Google Drive folder onto your Pixel 11 Pro.
2. Tap the APK in **Files** or **Downloads** and tap **Install** / **Update** (`versionCode = 10`, installs cleanly over any previous build).
3. Open **Echelon** and grant **Microphone** permission when tapping **Start Live Mic**.

## What's New in `v0.6.0-pixel11pro`
- **Pure Overlap Detection & Clean Speech-to-Text Default**: Audio-altering enhancements (Song Lookup/Inverse Wave, ANC Blind Fallback, Voice Peel, Venue Music Simulation, and Auto-Translation) now default **OFF** using fresh `v0.6` preference keys so upgrading resets them cleanly while preserving your encrypted API key and quota settings.
- **Clean, Unmodified Audio Path to ASR (`IsolationCoordinator` & `MicInputConditioner`)**: Removes comb-notching, Wiener masking, bleed-cluster dropping, and foreground attenuation gates from the speech-to-text path. Keeps a warm `6x` baseline gain with brisk `~80 ms` speech-onset ramp on Pixel `UNPROCESSED` mic audio so opening syllables aren't missed.
- **Non-Destructive Multi-Cue `OverlapAndSpeakerAnalyzer`**: Tracks simultaneous dual harmonic combs (with super-/sub-harmonic guards), a `640 ms` rolling cross-talk tracker, and a `32.7 s` timestamped ring buffer to display live `1 VOICE • NO OVERLAP`, `OVERLAP • 2 VOICES (~128 + ~224 Hz)`, or `3 VOICES` readouts with zero audio distortion.
- **Lossless Pipe Buffering & Unified Speaker Lanes (`PlatformPcmSpeechTranscriber`, `BackgroundBatchProcessor`, `SpeakerRegistry`)**: Expands pause/recycle buffering to `12.8 s`, gates pipe writes on `onReadyForSpeech`, flushes in-flight partials before pauses, skips stem interruption on clean solo speech, and routes live + batch + Gemini utterances into one unified `SpeakerRegistry` with replayable clean `.wav` clips.
- **Intelligibility-Preserving Competing-Harmonic Notching (`MonoMultiSpeakerSeparator`)**: Replaces narrow harmonic comb synthesis with smoothed `±4`-frame raised-cosine envelopes and competing-only `<2800 Hz` notches so consonants stay crisp for ASR.
- **Simplified Dashboard & Sharpened Gemini Overlap Prompt**: Hides the Song/Inverse-Wave card unless an optional enhancement is toggled ON, upgrades the top card into the **Live Overlap & Speech Monitor**, displays multi-voice overlap badges across cards, and focuses `GeminiOverlapDecoder` on verbatim recall across every overlapping speaker.

## What's New in `v0.5.3-pixel11pro`
- **Sub-Harmonic-Safe Pitch & Cepstral Voiceprints (`PitchAndVoiceprintExtractor`)**: Rejects `f/2` and `f/3` sub-harmonic phantom lanes via odd-vs-even harmonic & `f/3` spectral checks, normalizes secondary pitch salience against original spectrum energy, upgrades 16-D voiceprints to liftered DCT-II MFCCs + log-F0, and uses smooth semitone compatibility scoring.
- **Anti-Clone Multi-Speaker Clustering (`MonoMultiSpeakerSeparator` & `OfflineBatchDecoder`)**: Adds a 3-frame pitch glitch smoother, quality-weighted voiced-anchor clustering, simultaneous overlapping secondary-speaker recovery, iterative post-cluster merging to stop single-speaker clone splits, and decoding for up to 3 distinct speaker stems per batch.
- **1-to-1 Bipartite Speaker Assignment & Drift-Proof Anchors (`SpeakerRegistry` & `BackgroundBatchProcessor`)**: Prevents same-batch speaker collisions via bipartite best-pair matching (`assignBatchSpeakers`), preserves anchor profiles, keeps stable `Lane N • <descriptor>` numbering and screen ordering (`laneNumber`), pairs Cloud Gemini utterances 1-to-1 with clusters, and shows an `ACTIVE` pill + turn count on active lane cards.
- **Foreground Pause Hysteresis, True Voice Lock & Pinned-Lane Sync (`RealtimeForegroundIsolator` & `IsolationCoordinator`)**: Holds foreground speaker lock across pauses (`288–768 ms` challenger hysteresis), enforces voice-locked target pitch even without a pinned cluster, and mirrors finalized utterances from focused/pinned speakers back into their lane card.

## What's New in `v0.5.2-pixel11pro`
- **UNPROCESSED Mic Gain Conditioning (`MicInputConditioner`)**: Removes sub-55 Hz DC/handling rumble and applies adaptive makeup gain (up to 22x on Pixel `AudioSource.UNPROCESSED`) toward `-17 dBFS` with soft-limiting above `26500` and unity decay below `-68 dBFS`.
- **Speech-Safe 40 ms ANC & Continuous-Bed Gate**: Removed the destructive 3 ms blind ANC from live foreground speech; post-hoc `AncFallbackCanceller` now uses a `640`-sample (`40 ms`) delay with double-talk freeze and only engages when `hasContinuousBackgroundBed` confirms a real music/ambient floor (`25th-percentile frame RMS > -40 dBFS`).
- **Exact 256-Sample Voice-Peel STFT Alignment**: Delays the mix hop by 1 hop (`256` samples / `16 ms`) to match `RealtimeForegroundIsolator` STFT latency, freezes weight adaptation during foreground pauses, and preserves peeled background audio even when post-hoc ANC is `OFF`.
- **Consonant Preservation & Voiceprint Stability**: Lowered `MonoMultiSpeakerSeparator` floor (`-58 dBFS`), added `±3`-frame consonant temporal hangover, softened comb notches on solo/unvoiced speech, capped offline decoding to top 2 stems, and lowered Mel floor to `1e-9f` in `PitchAndVoiceprintExtractor`.
- **Serialized Single-`SpeechRecognizer` Coordination**: Serializes Android `SpeechRecognizer` access via `recognizerMutex` with pause-buffering for foreground audio during 2-second batch stem transcription, `onReadyForSpeech` gating, `16 ms` chunk pacing, and recent foreground echo deduplication.

## 2. What's Fixed in `v0.5.1-pixel11pro`
- **Startup Crash Hotfix**: Fixed a deterministic `NullPointerException` during `ExternalSpeakerTestPlayer` initialization (`_state` accessed before property initialization inside `EchelonApp.onCreate()`).
- **Android 14/15/16 Foreground Service & Live Mic Hardening**: Ensures `RECORD_AUDIO` permission and `AudioRecord` initialization succeed before launching `AudioIsolationService`, wraps `startForeground` / notification stop in exception-safe guards, and attaches a `CoroutineExceptionHandler` to the background pipeline scope.
- **UI, Recognizer, Translator & WAV Hardening**: Guarded `SpeechRecognizer` creation, `TranslationManager` callbacks, `SecurePreferences` reads/writes, finite float bounds on Compose progress bars and sliders, duplicate `LazyColumn` keys, and odd-byte RIFF padding in `WavEncoder`.

## 3. Highlights from `v0.5.0-pixel11pro`
- **Cloud API Disabled by Default + 1-Tap Dashboard Toggle**:
  - Echelon starts with **Cloud Gemini API OFF** so zero cloud API calls happen unexpectedly.
  - Flip the **Cloud API** switch directly on the main dashboard bar (or in Settings) to enable/pause Cloud AI at any time while keeping your Titan M3 StrongBox-encrypted key safely stored.
- **Live API Call Usage Metering**:
  - Right on the main dashboard bar (and expanded in **Settings -> API Call Usage & Quota Status**), see live **Session Calls**, rolling **RPM (Requests/Min)**, **Input/Output Tokens** parsed from Gemini's `usageMetadata`, **Today's Calls (RPD)**, **Estimated Paid USD Spend**, and last active model/status.
- **API Key Quota & Billing Exhaustion Handling**:
  - Pick a 1-tap preset (**Free Safe: 8 RPM / 200d**, **Budget: $1/day**, **Heavy: $5/day**, or **Unlimited**) or dial custom **Max RPM**, **Daily Call Cap (RPD)**, and **Daily Spend Cap (USD)** sliders.
  - **Temporary `429` rate limits** trigger an automatic cooldown timer (respecting `Retry-After` or 15s→180s backoff) and auto-resume.
  - **Paid-only model restrictions** (`gemini-4-neon` / `gemini-4-carbon` on a Free key) automatically fall back to Free-tier `gemini-4-hydrogen` / Flash models first.
  - **Account billing quota exhaustion** (HTTP `402`, spending limit, billing disabled, or `"exceeded your current quota"`) immediately latches a **Billing Quota Lock**, stops all doomed retries, switches cleanly to **100% On-Device Mode** (Gemini Nano v4 + Speech Pipe ASR), and clears automatically when you update your key, switch models, or tap **Clear Lock**.
- **In-App Field Guide (`?` Icon)**:
  - Tap the **`?` icon** in the top bar (or **Open Field Guide** in Settings) for a calm, filterable reference explaining every icon, confidence badge (`XX% conv`, `XX% words`, `✦AI`), acoustic level, quota guardrail, and setting.

## 4. Highlights from `v0.4.0`
- **Dual Confidence Ratings**: Primary **Conversation Confidence (`XX% conv`)** + **Word Confidence (`XX% words`)** + `✦AI` reconstructed words.
- **Honest Non-Spatial Single-Mic Labels**: Vocal register, topic, and signal level (`Dominant`, `Mid-level`, `Faint`) instead of speculative room coordinates.
- **Gemini 4 (`Hydrogen`, `Neon`, `Carbon`) & Custom Models**: Quick chips + custom model ID input in Settings.
- **External Speaker Real-World Test & Standalone WAV Samples**: Top-bar **Speaker** button streams a bundled overlapping-speech + café music WAV to a paired Bluetooth/USB speaker, plus 3 standalone WAV tracks in the Drive **`Test Audio Samples/`** subfolder.

## 5. Core Capabilities (from `v0.1.0`–`v0.3.0`)
- **Post-Hoc Song Lookup & Inverse Wave Subtraction**: 24-second circular raw PCM buffer + Gemini Audio ID + free Apple iTunes preview lookup + two-pass NLMS room-impulse inverse wave cancellation (`Identify Song & Re-Clean`).
- **ANC-Style Blind Anti-Phase Fallback**: Automatic delayed-reference NLMS Adaptive Line Enhancer (`AncFallbackCanceller`) whenever a song match fails or is unavailable.
- **Time-Domain Voice Peeling**: Subtracts phase-matched foreground speech from the background buffer (`VoicePeelCanceller`).
- **Multilingual Auto-Translation**: Automatic language detection and `LANG → TARGET` translation via Gemini Multimodal + Pixel native `TranslationManager` (zero `.so` bloat).

