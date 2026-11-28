# Server Home

Minimal Android TV launcher + status dashboard for a Termux home server.
Kotlin, framework Views only (no AppCompat / Compose), minSdk 28, targetSdk 33.

## Build

Push to GitHub. The **Build APK** workflow produces `app-debug.apk` under
*Actions → latest run → Artifacts → server-home-debug*.

Locally: `./gradlew assembleDebug` (JDK 17 + Android SDK 34).

## Install on the TV box

```sh
adb connect <TV-IP>:5555
adb install -r app-debug.apk
```

Press **Home** on the remote and pick *Server Home*, choose **Always**.
If no chooser appears, set it in *Settings → Apps → Default apps → Home app*,
or remove the stock launcher's default via `adb shell cmd package set-home-activity com.shubh.serverhome/.MainActivity`.

## Wi-Fi SSID shows "Hidden"

Android 9 only reveals the SSID if the app has Location permission **and** Location is on.
The app asks once on first launch. To grant it later:

```sh
adb shell pm grant com.shubh.serverhome android.permission.ACCESS_FINE_LOCATION
adb shell settings put secure location_mode 3
```

## Ports checked on 127.0.0.1

| Service     | Port |
|-------------|------|
| SSH (Termux)| 8022 |
| Python Hub  | 5000 |
| FileBrowser | 8080 |
| Caddy       | 8443 |

Edit the `services` list and `SSH_USER` in `MainActivity.kt` to change them.
