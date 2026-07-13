# OriginChats Android — minimal base

Single-Activity Kotlin/Compose client. Connects over WebSocket (OkHttp), does the
Rotur auth handoff via Custom Tabs + a deep link, lists channels, shows/sends
messages. JSON only — no msgpack (easy to bolt on later, see notes at bottom).

`minSdk = 33` (Android 13), `targetSdk = 34`.

## Files

```
oc-android/
├── build.gradle.kts                 root plugin versions
├── settings.gradle.kts
├── gradle.properties
├── gradle/wrapper/gradle-wrapper.properties   pins Gradle 8.7 (see "Gradle wrapper" below)
└── app/
    ├── build.gradle.kts             deps: okhttp, compose-bom, androidx.browser
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml      INTERNET perm + originchats://auth deep link
        ├── java/us/sdisk/originchats/
        │   ├── OcClient.kt          websocket + protocol handling
        │   ├── AuthHelper.kt        Rotur login launch + token extraction
        │   └── MainActivity.kt      Compose UI, wires it all together
        └── res/
            ├── values/strings.xml, themes.xml
            ├── xml/network_security_config.xml   allows ws:// (cleartext) for LAN testing
            ├── drawable/ic_launcher_background.xml, ic_launcher_foreground.xml
            └── mipmap-anydpi-v26/ic_launcher.xml
```

## Gradle wrapper — one thing you need to generate yourself

I didn't ship `gradlew` / `gradlew.bat` / `gradle-wrapper.jar` — the jar is a
binary and I'm not going to fake one. Two ways to get a working wrapper, pick one:

**A. Android Studio (easiest)** — File → Open → point it at the `oc-android`
folder. Studio detects there's no wrapper and regenerates it on sync automatically.

**B. Command line**, if you've got Gradle installed on a node already (you
run a homelab, you probably do):
```bash
cd oc-android
gradle wrapper --gradle-version 8.7
./gradlew assembleDebug
```

## Build instructions

1. Prereqs: JDK 17, Android SDK with **API 34** platform + build-tools installed
   (`compileSdk`/`targetSdk` = 34, `minSdk` = 33). Android Studio Koala or newer
   bundles all of this.
2. Get the wrapper working (see above).
3. Debug APK:
   ```bash
   ./gradlew assembleDebug
   # output: app/build/outputs/apk/debug/app-debug.apk
   ```
4. Install to a device/emulator running API 33+:
   ```bash
   adb install app/build/outputs/apk/debug/app-debug.apk
   ```
5. Release build (unsigned unless you configure signing in `app/build.gradle.kts`):
   ```bash
   ./gradlew assembleRelease
   ```

## Before you run it

- **Server URL**: the in-app field defaults to `wss://sdisk.us:5613` — change it
  to whatever your node2 OriginChats instance actually listens on. If you're
  testing against a plain `ws://` LAN address, that's already allowed by the
  network security config.
- **Rotur base URL**: `AuthHelper` and `OcClient` both default to
  `https://rotur.dev`. Change the constructor defaults if your setup uses a
  different auth host.
- **Deep link**: `originchats://auth` is registered in the manifest and is what
  gets passed as Rotur's `return_to`. Don't need to touch this unless you want
  a different scheme.

## What's intentionally left out (base means base)

Per the client doc's own "Best Practices" section, none of these are wired up —
add as needed:
- reconnect-on-disconnect / exponential backoff
- offline message queueing
- local message caching (currently in-memory only, cleared on channel switch)
- typing indicator send/debounce, reactions, threads, voice (WebRTC) — protocol
  methods for message CRUD are in `OcClient` but not all are hooked into UI
- msgpack binary frames (docs mention this as an optional opt-in — swap the
  `WebSocket` connect URL to `?format=msgpack`, set `binaryType`, and branch in
  `onMessage` on `ArrayBuffer` vs text; ~10 lines total)
- proper navigation between screens (it's one Activity/one Composable right now)
- release signing config
