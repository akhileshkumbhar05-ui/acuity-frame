# Acuity Frame

Acuity Frame is an Android camera project inspired by how the eyes and brain work together to perceive a scene. The prototype shows a live preview, highlights which face it chooses to inspect, and saves still photos to the gallery.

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

The `camera` package handles the live preview, face tracking, and detail measurements. The `attention` package owns the selection policy and scene memory.

## Attention and scene memory

`AttentionLoop` is the first camera-independent component. The current tracker supplies region IDs and revisions from overlapping face detections. The analyzer derives relevance and an initial confidence estimate from how large a face appears in the preview. The loop requests a closer inspection of one region at a time and remembers the returned confidence until the region changes or leaves the frame. An inspection can complete during a later frame if the same revision is still visible.

The default policy prioritizes relevance multiplied by uncertainty. It is a deterministic baseline for experiments with alternative policies. The loop tracks a detail score while the analyzer reads the selected region from the same camera frame. The score uses local luma contrasts and can be affected by noise or texture. The preview remains steady while the selected overlay changes.

Run the attention tests with `./gradlew :app:testDebugUnitTest`.


## Try the live preview

On an Android phone, install the debug app and allow camera access. Aim the rear camera at two faces in good light. White boxes mark visible faces and the green box marks the region selected for inspection. A large movement or change in apparent face size revises the track. Faces that cross or disappear may get new IDs because tracking uses position and overlap.

Use `adb logcat -s AcuityAttention:D` to watch selections, accepted results, and discarded results. Move a face quickly enough between analyzed frames to test whether its in-flight result gets discarded. The analyzer processes at most eight frames per second and checks each result against the next analyzed frame. The log reports pixel-inspection time and decision-to-feedback delay. The latter includes the deliberate wait and does not measure camera-to-display latency. Analysis runs locally without saving preview frames.

Tap **Take photo** to save a JPEG with the preview's framing. On Android 10 and newer, photos appear in the **Acuity Frame** album under **Pictures**. Android 8 and 9 require storage permission and use the system gallery's default photo location. Open the JPEG in the gallery and check that its framing and orientation match the preview and that the focus boxes are absent. The attention loop currently informs the on-screen highlight only. Auto-exposure and autofocus use CameraX defaults.
