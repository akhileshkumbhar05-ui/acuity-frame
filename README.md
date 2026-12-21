# Acuity Frame

Acuity Frame is an Android camera project inspired by how the eyes and brain work together to perceive a scene. This starter contains a launchable Kotlin app with one screen.

## Develop locally

Use Android Studio or a terminal with JDK 17 or 21 and the Android SDK. Install Android SDK Platform 35, Build Tools 35.0.0, and Platform-Tools using Android Studio's SDK Manager. Android Studio writes the SDK location to `local.properties` when you open the project. For terminal builds, set `ANDROID_HOME` to your SDK directory or put `sdk.dir=/path/to/android-sdk` in `local.properties`.

Run these commands from the repository root:

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

The APK is generated at `app/build/outputs/apk/debug/app-debug.apk`. To install it on a connected device or a running emulator with Android 8.0 (API 26) or newer, run `./gradlew :app:installDebug`. On Windows, use `gradlew.bat`.

## Project layout

```text
app/
  build.gradle.kts                        Android and Kotlin configuration
  src/main/
    AndroidManifest.xml                   Application and launcher activity
    java/com/acuityframe/app/              Kotlin source
    res/drawable/                         Launcher icon
    res/layout/                           Screen layouts
    res/values/                           User-facing strings
gradle/wrapper/                           Pinned Gradle distribution
```

Keep the app in one module while the project is small. As features take shape, the source tree can grow to include camera capture, visual analysis, and experiments for evaluating capture behavior. Camera access, computer vision, and learning are future work.

## Attention and scene memory

`AttentionLoop` is the first camera-independent component. A future vision tracker will provide stable region IDs, revisions, relevance, and confidence from the wide preview. The loop requests a closer inspection of one region at a time and remembers the returned confidence until the region changes or leaves the frame. An inspection can complete during a later frame if the same revision is still visible.

The default policy prioritizes relevance multiplied by uncertainty. It is a deterministic baseline for experiments with alternative policies. The loop currently tracks confidence in detail and has no access to image pixels. Camera integration, confidence calibration, and a learned policy remain future work.

Run the attention tests with `./gradlew :app:testDebugUnitTest`.
