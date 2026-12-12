# Installing & Using Echelon v1.1.0 on Google Pixel 11 Pro

## 1. Installing / Updating the APK
1. Download **`Echelon-v1.1.0-pixel11pro.apk`** from this Google Drive folder onto your Pixel 11 Pro.
2. Tap the APK in **Files** or **Downloads** and tap **Install** / **Update** (`versionCode = 2` installs cleanly right over `v1.0.0`).
3. Open **Echelon** and grant **Microphone** permission when tapping **Start Live Mic**.

## 2. Viewing All Audio Transcriptions
Echelon now opens directly to the **`All Transcriptions`** tab:
- **Top Live Foreground Card**: Streams word-by-word real-time transcriptions of the primary speaker (showing up to 5 recent lines + live partial words + confidence %).
- **All Transcriptions Feed**: Chronological log of every transcribed foreground and isolated background utterance, with speaker badge, timestamp, confidence %, word-level confidence coloring, `✦AI` contextual reconstruction tags, and an inline **Play** button to hear each separated speaker clip.
- **Speaker Lanes Tab**: Groups transcriptions into separate color-coded conversation cards (with **Focus/Promote to Foreground** and **Mute** controls). Transcriptions stay visible even during heavy overlap.
- **Copy Full Transcript**: Tap the **Copy** icon in the top bar at any time to copy the timestamped multi-speaker transcript to your clipboard.
- **Import & Transcribe `.WAV` Audio**: Tap the **Audio File** icon in the bottom right dock to pick any 16-bit PCM `.wav` recording on your phone and separate + transcribe its speakers.

## 3. Zero-Conflict On-Device ASR + Optional Cloud Gemini AI
- **Works Out of the Box (No API Key Required)**: Uses zero-mic-conflict `ParcelFileDescriptor` audio pipes (`EXTRA_AUDIO_SOURCE`) into **AICore Gemini Nano v4** (dual foreground + stem clients) and **Pixel On-Device / Google Speech Services ASR** with automatic stem gain normalization so both foreground and separated background voices are transcribed to text automatically.
- **Optional Cloud Gemini Multimodal Overlap Decoding**: Open **Settings** (top-right gear) and paste a [Google AI Studio](https://aistudio.google.com/) API key (encrypted in Pixel 11 Pro's **Titan M3 StrongBox**) for deep contextual overlap decoding (`✦AI` reconstructed words).
