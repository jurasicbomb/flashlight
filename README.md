# Shake Torch

A small Android app: move the phone left and right a set number of times and the flashlight turns on or off.

- Runs as a background service with a small notification, so it works while you use other apps.
- Choose how many left-right movements are needed (2–10, default 4).
- Sensitivity setting (low / medium / high).
- Optional: keep working with the screen off (keeps the CPU awake, so it uses more battery).
- Optional: start automatically after a reboot.
- Short vibration when the light is toggled, and a short buzz every 20 seconds while it stays on (can be turned off).
- If you turn listening off, it turns itself back on after 1 hour (can be turned off).
- Adjustable vibration strength (1–5) and length (50–1000 ms), with a Test button.
- Android 6.0 (API 23) or newer. No internet or camera permission needed.

## Build the APK

### Option A – GitHub (no software to install)
1. Create a new repository on github.com and upload the contents of this folder (keep the `.github` folder).
2. Open the **Actions** tab. The "Build APK" workflow runs on every push (or press **Run workflow**).
3. When it finishes (about 3–5 minutes), open the run and download **ShakeTorch-apk** under *Artifacts*. Unzip it to get `app-debug.apk`.

### Option B – Android Studio
1. File → Open → choose this folder. Let Gradle sync.
2. Build → Build App Bundle(s) / APK(s) → Build APK(s).
3. The APK is in `app/build/outputs/apk/debug/app-debug.apk`.

### Option C – Command line (Android SDK + Gradle 8.13+ installed)
```
gradle assembleDebug
```

## Install
Copy `app-debug.apk` to the phone, open it, and allow "Install unknown apps" for your file manager or browser when asked.
