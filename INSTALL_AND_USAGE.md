# Installing & Using Echelon on Google Pixel 11 Pro

## 1. Installing the APK
1. Download **`Echelon-v1.0.0-pixel11pro.apk`** from this Google Drive folder onto your Pixel 11 Pro.
2. Tap the APK in the **Files** app (or browser downloads).
3. If prompted, tap **Settings -> Allow from this source** for Files/Chrome, then tap **Install**.
4. Open **Echelon** and grant **Microphone** permission when tapping **Start Live Mic**.

## 2. Quick Test Indoors (No Crowd Needed)
- Tap **Simulate Crowd** in the bottom dock right away.
- Echelon synthesizes a realistic 3-speaker café scene in real time:
  - **Top Live Card**: Streams the foreground speaker with SNR & confidence percentage.
  - **Background Lanes** (updates every 6s): Separates overlapping speakers into distinct color-coded threads, caches playable isolated WAV stems (tap the **Play** button on any card), and highlights contextually reconstructed words with **`✦AI`**.
  - Tap any utterance row to open the **Confidence & Separation Breakdown** sheet.

## 3. Enabling High-Accuracy Cloud AI Decoding (Optional)
Echelon works offline using Pixel 11 Pro's on-device **AICore Gemini Nano v4** and DSP separation, and becomes dramatically stronger on severe multi-speaker overlap with a Gemini API key:
1. Tap the **Settings** gear icon (top right).
2. Paste a Gemini API key from [Google AI Studio](https://aistudio.google.com/) (stored encrypted inside Pixel 11 Pro's **Titan M3 StrongBox** chip).
3. Tap **Verify Key & Detect Models** (defaults to `Auto`, preferring `gemini-3.8-flash` with fallback).
4. Adjust **Batch Interval** (`4s / 6s / 8s / 10s`), **Minimum Confidence Filter**, **Microphone Beam Direction** (`Facing Crowd`, `Near Speaker`, `360° Room`), and **Super Actua True Black OLED** mode as preferred.

## 4. Headphone Soloing (Bluetooth 6.0 LE Audio / USB-C)
- Pair Pixel Buds / LE Audio earbuds or plug in USB-C headphones, then tap **Solo in Earbuds** on the Live Foreground card to hear the isolated primary speaker directly in your ears while competing voices are attenuated.
- For acoustic feedback safety, live audio soloing automatically stays disabled unless headphones/earbuds are connected.
