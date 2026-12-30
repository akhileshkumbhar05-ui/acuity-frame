# Acuity Frame

Acuity Frame is an Android camera project inspired by how the eyes and brain work together to perceive a scene. The aim is for photos and videos to look the way the scene looked to you: things appear at the size your eyes saw them, with as much fine detail as the phone can capture. The app zooms the viewfinder to life size, merges bursts of RAW frames into more detailed photos that keep the whole scene, steadies video with a policy trained by [reinforcement learning](#reinforcement-learning), and uses scene depth to focus on what you tap. All of this runs on the phone, without sending pictures anywhere.

## Download the app

**[Download Acuity Frame for Android](https://github.com/akhileshkumbhar05-ui/acuity-frame/raw/android-updates/acuity-frame.apk)** (APK, about 91 MB). The link always gives the newest build. It needs Android 8.0 or newer.

1. Open the link on the phone and wait for the download to finish.
2. Open the downloaded file. If Android asks, allow your browser to install apps, then go back and tap **Install**.
3. Open the app and allow camera access.

Later versions install from inside the app with **⋮ → Check for updates**. Merged photos need Android 10 or newer and a camera that offers RAW bursts, which **Camera check** shows.

## Develop locally

Use Android Studio or a terminal with JDK 17 or 21 and the Android SDK. Install Android SDK Platform 35, Build Tools 35.0.0, and Platform-Tools using Android Studio's SDK Manager. Android Studio writes the SDK location to `local.properties` when you open the project. For terminal builds, set `ANDROID_HOME` to your SDK directory or put `sdk.dir=/path/to/android-sdk` in `local.properties`.

Run these commands from the repository root:

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

The first build downloads and verifies the pinned 66 MB MiDaS model. The APK includes the model so depth analysis can run offline. The APK is generated at `app/build/outputs/apk/debug/app-debug.apk`. To install it on a connected device or a running emulator with Android 8.0 (API 26) or newer, run `./gradlew :app:installDebug`. On Windows, use `gradlew.bat`.

## Project layout

```text
app/
  build.gradle.kts                        Android and Kotlin configuration
  src/main/
    AndroidManifest.xml                   Application and launcher activity
    assets/                               Detail networks and model licenses
    java/com/acuityframe/app/              Kotlin source
    res/drawable/                         Launcher icon
    res/layout/                           Screen layouts
    res/values/                           User-facing strings
gradle/wrapper/                           Pinned Gradle distribution
```

Under `java/com/acuityframe/app/`:

- `camera`: live preview, life-size zoom, steadying, live detail, region analysis and Camera check
- `burst`: capturing and merging RAW bursts, and placing the result in the whole scene
- `detail`: the photo screen with zoom and original detail
- `attention`: the selection policy and scene memory
- `depth`: Depth Lab
- `update`: in-app updates

## Attention and scene memory

`AttentionLoop` is the first camera-independent component. The current tracker divides the entire visible preview into a 4 × 4 grid. It gives each region a stable ID and scores it using both luminance and chroma contrast. For change detection, it subtracts the estimated whole-frame brightness shift so a uniform exposure adjustment does not invalidate scene memory. Every region stays eligible for inspection, including quiet areas and background surfaces. Significant changes advance the region’s revision so earlier measurements expire. The loop requests a closer inspection of one region at a time. An inspection can complete during a later frame if the same revision is still visible.

The default policy prioritizes relevance multiplied by uncertainty. It is a deterministic baseline for experiments with alternative policies. The loop tracks a detail score while the analyzer reads the selected region from the same camera frame. The score uses local brightness and color contrasts and can be affected by noise or texture. Inspection decisions are available in the debug log.

Run the app's unit tests, including those for attention, with `./gradlew :app:testDebugUnitTest`.

## Reinforcement learning

Two parts of the project are trained by trial and reward. Neither keeps learning on the phone, and nothing from the phone is sent anywhere.

| | Steady viewfinder and video | Which part of the scene to examine |
| --- | --- | --- |
| Status | In use in the app | Experiment, off by default, changes nothing you see |
| Decides | Hold still, or follow the hand, and how quickly | Inspect the region with the highest priority, the one with the strongest texture, or wait |
| Sees | How fast the phone moves (3 levels) and how much hidden border is left (3 levels) | Three yes-or-no signals: relevance and detail of the first region, detail of the second |
| Reward | Less visible shake and sudden change | New detail seen, minus small costs for looking and waiting |
| Method | Q-learning (Watkins and Dayan, 1992) with a 9 × 3 table | Monte Carlo control with an 8 × 3 table |
| Practice | 400 simulated minutes of hand shake in each of four trainings, keeping the best | Your own video clips |
| Code | `SteadierTest` trains, `Steadier` uses the result | `tools/train_attention.py` trains, `LearnedAttentionPolicy` uses the result |

**Steadying** needs learning because each choice has a later cost: holding still uses up the hidden border, and letting go shows the shake. On 24 simulated minutes it had not practiced on, the learned policy scored 14% less shake cost than the best single setting used all the time. The hand shake is simulated, with only its strength taken from real clips, so this is not a measurement on phones. The tests repeat the training and fail if the app's table differs from the result.

**Which part of the scene to examine** imitates eyes, which look sharply at one spot at a time. The app divides the view into a 4 × 4 grid and examines one square at a time in the background. This policy learns which square is worth examining next, by playing through recorded clips and adding up what each choice found. The result is only written to the debug log, so it does not change photos, videos or focus. The app uses fixed rules until you [train and import a policy](#train-a-policy-and-try-it-on-android).

The networks that sharpen photos and video, described under [life size](#see-things-at-life-size), are not reinforcement learning. They learned by copying a larger network.

## Try the live preview

On an Android phone, open the app and allow camera access. Tap a spot in the preview to focus and meter exposure there. A green ring means autofocus reported success. The focus stays on the tapped plane until you tap again or leave the viewfinder. To test it, hold the phone still and place a nearby object just beside some text farther away. Tap the text near the object's edge, then tap the object and compare their sharpness in the preview.

The main viewfinder runs [MiDaS v2.1 small](https://github.com/isl-org/MiDaS/releases/tag/v2_1) on recent preview frames to estimate which parts of the image are closer or farther away. When the tap is near a change in depth, the lens gets a smaller autofocus region so it is less likely to pick up an adjacent plane. Exposure uses the regular metering area. Focusing changes the magnification only while **Life size** is on. If the depth estimate is stale or unavailable, the viewfinder uses standard tap-to-focus. A copy of the MiDaS MIT license is bundled with the app.

Use `adb logcat -s AcuityAttention:D` to watch selections, accepted results, and discarded results. Change a selected region between analyzed frames to test whether its in-flight result gets discarded. Camera motion and uneven lighting changes can also trigger revisions. For a color test, try two differently colored objects of similar brightness and inspect the logged relevance and detail. The analyzer processes at most eight frames per second and checks each result against the next analyzed frame. The log reports pixel-inspection time and decision-to-feedback delay. The latter includes the deliberate wait and does not measure camera-to-display latency. Analysis runs locally without saving preview frames.

Tap the round shutter to save a JPEG with the preview's framing. With **Life size** on, or after tapping a subject with it off, an upright phone that supports [merged bursts](#take-a-merged-burst-photo) takes and merges a burst instead, and the photo keeps the whole scene. Hold the phone still until the photo opens, because the camera restarts to take it. Switch to **Video**, focus in the viewfinder, then tap the shutter to start and stop an MP4. The app asks for the microphone the first time. Without it, videos are silent, and the crossed-out microphone at the top asks again. A thumbnail beside the shutter opens the last photo or video. The shutter waits for any tap-to-focus already underway before capturing. You can tap to refocus while recording. On Android 10 and newer, photos and videos appear in the **Acuity Frame** albums under **Pictures** and **Movies**. Android 8 and 9 require storage permission to save to the gallery.

The app first requests a higher-detail preview and high-resolution JPEG. In video mode it tries the highest supported recording quality with live depth, down to HD where available. Some devices can only run capture with standard tap-to-focus. Compare original gallery files from the same position and at the same display size. Focus can preserve the detail the camera captures. Legibility also depends on how many display pixels each letter occupies, motion, and interference when photographing a screen.

### See things at life size

**Life size** is on by default. The camera zooms so that things on the screen look as large as they do past its edge, like looking through a window. The preview and videos use this framing. So do photos on phones that cannot merge bursts. Merged photos also keep the scene around it. Turn the switch off to see the whole scene in the viewfinder. The app remembers the choice.

The zoom comes from the lens, the physical size of the phone's screen, how far away the camera is focused, and a phone held 35 cm from the eyes. The switch shows the focus distance in use. Phones differ in how accurately they report it, and phones that do not report it are treated as focused at 1.15 m. The zoom does not change during a recording. A phone screen covers only a small part of your view, so less of the scene fits. **Camera check** lists the screen size the phone reports. If that is wrong, life size is wrong by the same ratio.

While the viewfinder is zoomed in, it also cancels hand shake, and recordings are steadied the same way. It measures how far the picture around the spot you tapped slipped since the last frame and moves it back, using up to 12% of the picture on each side that it keeps hidden. Deliberate moves are followed with a gentle start and stop. When to hold still and when to follow was learned by [reinforcement learning](#reinforcement-learning). On phones where this fails, the app returns to the plain viewfinder and recording.

While **Life size** is on, small neural networks on the phone also bring out detail. One sharpens every frame of the viewfinder and of videos on the graphics chip. It turns itself off if it takes more than 12 ms a frame, and **Camera check** shows the time. A larger one sharpens merged photos after they are taken, except for plain areas such as walls. It calculates at half precision on processors that support it, which is faster. Both learned to imitate [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) with some added contrast, using generated text, [Open Images](https://storage.googleapis.com/openimages/web/index.html) photos (CC BY 2.0) and pictures taken with this app. They make edges cleaner and print stronger, but cannot restore letters the camera did not resolve. A copy of the Real-ESRGAN license is bundled with the app.

To check the size, line up an edge that runs behind the phone and continues past it. View saved photos and videos at the full size of the screen, held the way they were taken, from the same distance to see them at life size.

### Inspect original photo detail

The photo view renders the whole photo near the display’s pixel size and averages source coverage when reducing it. **Clarity on** applies a mild luminance-edge adjustment to the display only. Toggle **Clarity off** to compare the same photo at the same framing and scale. The saved JPEG is unchanged. Text that occupies only a few displayed pixels can remain too small to resolve.

Merged photos open by themselves after the shot. For others, tap the thumbnail beside the shutter. Pinch or double-tap to zoom, and drag to move around. The enlarged part is read again from the file so it stays sharp. On a merged photo that keeps the whole scene, **Life size** goes to the detailed part and **Whole scene** goes back.

Tap an area in the photo to inspect it. The view keeps the current framing and shows the selected patch in an **Original detail** panel, decoded directly from the JPEG. Close the panel to reveal the full photo again. If nothing was taken in the current session, the picture button beside the shutter opens the Android picker for an existing JPEG.

While camera preview is active, press and hold on an area. Acuity Frame focuses there and takes a temporary still for the same detail view. The temporary frame is kept out of the gallery and removed when you leave the review.

## Replay the attention policies in Python

Install Python 3.10 or newer and FFmpeg with `ffprobe` on your path. Run from the repository root:

```sh
python3 tools/replay_benchmark.py scene.mp4 another-scene.mp4 --budget 16 --fps 8 --trace
python3 -m unittest discover -s tests
```

The replay passes the same frames to both policies. **Contrast and change** mirrors the Android baseline's region scores and revision checks. **Scan order** visits eligible regions in row-major order and wraps. Both see only coarse luminance and chroma samples from the same 4 × 4 grid when choosing an area. Each can spend at most the given number of closer looks per clip. A look uses source-resolution pixels from the selected region and resolves after the next analyzed frame. A changed revision consumes the look but makes the result stale. A look on the final frame remains unresolved and gets no detail credit.

The JSON report gives per-policy attempts, accepted, stale, and unresolved counts. `total_detail` sums each accepted region’s mean adjacent-pixel luminance contrast plus half the stronger chroma-plane contrast, capped at 1 per look. `detail_per_attempt` divides that sum by all attempts. `first_detail_ms` is the replay time of the first accepted nonzero detail, and `detail_weighted_arrival_ms` is the average arrival time weighted by measured detail. With `--trace`, each inspection includes its zero-based region and frame indices. Times use the requested FFmpeg replay rate, which can drop or duplicate input frames, and video is analyzed in its encoded orientation.

This score is a proxy for recorded spatial detail. Texture, noise, and lighting can affect it. The benchmark compares sampling policies on the same clip. It does not measure phone latency, human perception, or the effect of changing camera focus or exposure.

## Train a policy and try it on Android

Record separate clips for training and evaluation. Use different scenes or recording sessions for the evaluation clips. The trainer rejects identical files, but only you can keep different takes of the same scene out of both sets.

```sh
python3 -m tools.train_attention \
  --train desk.mp4 outdoors.mp4 \
  --eval shop.mp4 hallway.mp4 \
  --budget 16 --model acuity-policy.json
```

The trainer learns a small table by running repeated episodes on the training clips. At each decision it can inspect the current priority region, inspect the region with the strongest coarse texture, or wait. Accepted detail earns a reward, and attempts and waits carry small costs. A stale or unresolved look spends budget and earns no detail. The exported table uses the baseline action in unfamiliar states. JSON output compares the learned policy with both baselines on the evaluation clips at the same look budget. Replay samples at 8 FPS and uses up to the first 96 analyzed frames per clip by default. Change the clip window with `--max-frames`.

To try the exported policy on a phone:

1. Build and install the debug APK. Enable USB debugging and use `./gradlew :app:installDebug`, or install the debug APK directly on the phone.
2. Copy `acuity-policy.json` to **Downloads**, for example with `adb push acuity-policy.json /sdcard/Download/`.
3. Open Acuity Frame, grant camera access, and choose **⋮ → Tools → Attention policy: Baseline → Import learned policy**. Select the JSON file. The menu then shows **Attention policy: Learned**.
4. Point the phone at a scene with both quiet and detailed areas, then move something into view. Switch with **Attention policy: Learned → Use baseline** and compare the logs. Use `adb logcat -s AcuityAttention:D` to see policy switches, selections, and stale results.

A fresh launch uses the baseline. The live logs are a qualitative check of policy decisions. The fixed look budget applies to the offline comparison. The imported policy changes background inspection. Tap-to-focus and photo capture work the same way with either policy. Existing policy files still load. Retrain a policy to fit the updated brightness and color signals.

## In-app Android updates

Install a build that includes the updater once. The app checks the repository’s Android update feed when it opens. **⋮ → Check for updates** shows the installed build and runs a check immediately. When a newer build is available, tap **Download update**. The first time, Android may ask you to allow installs from Acuity Frame. Return to the app and confirm the installation in Android's package installer.

The updater reads `acuity-frame-update.json` from the public `android-updates` branch and downloads `acuity-frame.apk` from the corresponding `android-VERSION_CODE` tag. The branch and tag are published together. The app validates the downloaded APK's size, SHA-256, package, version, and signing certificate before handing it to Android.

### Publish updates from main

The GitHub Actions release workflow publishes builds after Android changes land on `main`. A repository administrator must first configure `ACUITY_UPDATE_KEYSTORE` and `ACUITY_UPDATE_KEYSTORE_PASSWORD` as repository Actions secrets. Create the password-protected PKCS#12 keystore with alias `acuity-frame`, reusing the signing key and certificate of the APKs being updated. Importing that existing key into a new keystore preserves compatibility. Keep a secure backup of the key.

From a trusted terminal with GitHub Actions secrets access, set the secrets without printing their values:

```sh
base64 < acuity-signing.p12 | gh secret set ACUITY_UPDATE_KEYSTORE --repo akhileshkumbhar05-ui/acuity-frame
gh secret set ACUITY_UPDATE_KEYSTORE_PASSWORD --repo akhileshkumbhar05-ui/acuity-frame
```

After setting the secrets, run **Publish Android update** once from the repository's **Actions** tab on `main`. Releases require a strictly increasing version code. For manual releases, build with `-PacuityVersionCode=VERSION_CODE`, sign the APK with the existing app key, and run `tools/publish_android_update.sh VERSION_CODE path/to/signed.apk` with `ANDROID_HOME` set. Android requires the same signing certificate for an in-place update.

## Check what the phone's cameras offer

Choose **⋮ → Tools → Camera check** to list what each lens gives third-party apps: RAW, burst and manual exposure support, the largest output sizes with their maximum frame rates, vendor extensions, and pixels per degree at the image center. Pixels per degree describes sampling only, so lens blur and noise can leave less real detail. The first lines show how long live detail takes, how many frames the viewfinder or last recording skipped, how long each step of the last merged photo took, if you took one since opening the app, and how warm the phone is: the battery temperature, and how close Android says the phone is to slowing down. Android does not share the processor temperature with ordinary apps. Tap **Copy** to share the report. Phone makers can keep some modes for their own camera app, and those do not appear here.

The report also tries camera IDs the phone leaves out of its official list, and shows maker-specific settings whose names suggest a full-resolution sensor mode.

### Test for hidden full-sensor photos

**50 MP test**, in the Camera check dialog, tries to take full-sensor photos that the phone does not advertise. It needs Android 10 or newer and a back camera with RAW and burst capture. Rest the phone on something steady, facing small print in bright light, then tap the shutter. It takes a normal photo, then tries full-size JPEG and YUV, each with and without Nothing's own remosaic setting. On other makers' phones the attempts with that setting simply fail.

A large file is not proof of detail, so the test compares each result with an enlarged normal photo. It checks how long the sensor took to read out and how much detail is finer than the normal photo can hold. Tap **Copy** to share the report. The photos are in **Pictures/Acuity Frame** (`_normal.jpg` and `_full_*.jpg`). The detail limits are estimates until they have been checked on real phones.

## Take a merged burst photo

**⋮ → Burst photo** appears on Android 10 or newer when the back camera offers RAW and burst capture. Tap to focus, then tap the shutter and hold the phone normally for a moment. The app captures eight RAW frames with one exposure, three times darker than the phone would choose so that white things keep their detail, aligns them, and merges them into a full-color photo on the phone. The small shifts from hand shake put real color samples between the reference frame's own, which recovers detail and lowers noise. Areas that moved are taken from the sharpest frame only. The method is a simplified form of [Handheld Multi-Frame Super-Resolution](https://arxiv.org/abs/1905.03277). All processor cores share the work. How long it takes depends on the phone, and **Camera check** lists the seconds spent aligning, merging, sharpening detail, placing the result in the whole scene, and saving.

Each burst saves two files in **Pictures/Acuity Frame**: `_burst.jpg` is the merged result, and `_phone.jpg` is the phone's own photo, taken just before. Compare them at the same zoom. With **Life size** on, only what the screen shows is merged, so the app takes up to 16 frames and merges them onto a grid twice as fine. Around it, `_burst.jpg` keeps the rest of the scene from `_phone.jpg`, lined up with the merged part, so the whole photo has about four times the camera's pixels. A thin strip is cut off where the hand moved in between. It opens showing everything. **Life size**, a double tap or a pinch zooms in on the detailed part. With **Life size** off, tap the subject in the main viewfinder before the shutter to merge the detail around it. From the menu, the whole photo is merged at the camera's 12.6 MP-class size. Both take their brightness, color and minimum contrast from `_phone.jpg` area by area. Thin, pale print on near-white areas is then strengthened to make up for lens blur, even where `_phone.jpg` lost it. Both are saved the way the phone was held, even with auto-rotate off. The merged part has the long, narrow shape of the screen. On a phone without enough memory for the whole scene, `_burst.jpg` holds only that part.

## Measure live depth and text visibility

**⋮ → Tools → Depth Lab** opens a separate live view with a fixed center reticle. On a phone that supports the ARCore Depth API, it estimates the distance at the reticle in meters. Google Play Services for AR may need installation or an update. Phones without depth support can continue using the main camera.

1. Tape a page with several text sizes to a flat, well-lit wall. Measure distances of 0.5 m, 1 m, and 2 m from that page and mark the positions.
2. Hold the phone at each mark, aim the reticle at the center of the page, and move it slightly sideways until a distance appears. Compare a few estimates with the measured distance. The estimate can be unavailable on low-texture or poorly lit surfaces.
3. From the same positions, record the smallest line you can read directly, in the viewfinder, and in the saved photo. For photo comparisons, use the same device, viewing distance, and full-photo display. Record the depth error and the smallest readable line separately.

Depth Lab shows a live distance estimate. It does not change framing or reconstruct lettering. Go back to take a photo.
