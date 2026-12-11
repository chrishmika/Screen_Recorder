# SwiftRec — Lightweight Native Android Screen Recorder

Ultra-lightweight (~2 MB shrunk APK), hardware-accelerated Android screen recorder written in pure Kotlin with authentic Lucide vector icons.

## Features
- **Quick Settings Tile**: Start/stop recording straight from the swipe-down Quick Settings panel (+ one-tap "QS Tile" installer on Android 13+).
- **Notification Control Bar**: Live chronometer timer with **Pause / Resume** and **Stop** actions, plus instant **Play / Share** notification on finish.
- **4 Audio Modes**: Mute, Microphone, System Audio (Android 10+ `AudioPlaybackCaptureConfiguration`), and **System + Mic** real-time PCM mixer.
- **Quality & FPS Presets**: 480p SD, 720p HD, 1080p FHD, Native Max — at 30 or 60 FPS using hardware H.264 (`MediaCodec` Surface) + AAC encoding.
- **Custom Save Location**: Storage Access Framework (`OpenDocumentTree`) folder picker with direct descriptor writing (zero temp file copy) and `Movies/SwiftRec` default.

## Get the Finalized APK in ~2 Minutes (No Android Studio Needed)
1. Create a new GitHub repository and upload/push the contents of this folder.
2. Open the **Actions** tab in your GitHub repository -> select **Build SwiftRec APK**.
3. Once the workflow finishes (~2 min), download **SwiftRec-Release-APK** from the **Artifacts** section.
4. Transfer `app-release.apk` to your phone and install it (allow "Install unknown apps" if prompted).

## Or Build Locally
Requires JDK 17 + Android SDK (API 35):
```bash
# In Android Studio: File -> Open -> select SwiftRec folder -> Build -> Build APK(s)
# Or via Gradle CLI:
gradle assembleRelease
```
Output APK: `app/build/outputs/apk/release/app-release.apk`
"# Screen_Recorder" 
