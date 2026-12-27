# GIF Stickers

Android app that optimises GIFs into WhatsApp-ready animated stickers: 512 × 512 animated WebP, under 500 KB, at most 10 seconds.

## What WhatsApp actually requires

From WhatsApp's official sticker sample app (github.com/WhatsApp/stickers, `StickerPackValidator.java`):

| Rule | Limit |
|---|---|
| Format | animated WebP |
| Size | exactly 512 × 512 |
| File size | ≤ 500 KB per animated sticker |
| Duration | ≤ 10 s total |
| Frame duration | ≥ 8 ms each |
| Frames | at least 2; no maximum |

There's no frame-count rule. Frame count only matters because every frame eats into the 500 KB.
WhatsApp also stops the animation on the first frame after looping, so the first frame should read well on its own.

## How the optimiser works

1. **Decode** the GIF with a built-in decoder (disposal modes, transparency, interlacing; tiny 0/10 ms delays count as 100 ms like in browsers).
2. **Plan frames**: GIFs over 10 s get sped up (or cut, in Settings); frames above the fps cap (default 25) are dropped by sampling the timeline, so GIFs that are already slower stay untouched.
3. **Render** each frame to 512 × 512 (fit with transparent edges or crop to fill; optional rounded corners), scaling big GIFs down in halving steps.
4. **Diff**: only the rectangle that changed since the previous frame gets encoded; identical frames merge into one longer frame. This is the same trick gif2webp uses, and most of the size savings come from it.
5. **Size search**: binary search over WebP quality (30–90) for the best quality under the limit. If even quality 30 is too big, frames get dropped in proportion to the overshoot and the search runs again.
6. **Mux**: Android can only encode still WebPs, so each frame is encoded with `Bitmap.compress` and the chunks are assembled into an animated WebP (`core/WebpMuxer.kt`).

## Using it

- **Add GIFs**, or share GIFs to the app from any gallery, browser or keyboard.
- Each result is saved to **Pictures/GIF Stickers** and listed in the app with its size, frame count and duration.
- Tap a result to share it or delete it (deleting also removes the copy in Pictures).
- **Settings**: size limit, fps cap, optional fixed frame limit (30/50/70/100), fit or crop, rounded corners, what to do with GIFs over 10 s.

## Building

Needs JDK 17+ and the Android SDK (compileSdk 35). No third-party dependencies.

- **Android Studio**: open this folder, let it sync, run on your phone.
- **Command line**: `./gradlew assembleRelease` → `app/build/outputs/apk/release/app-release.apk`
  (signed with the debug key so it installs directly).
- **GitHub, no local setup**: push this folder to a GitHub repo. The workflow in `.github/workflows/build.yml`
  builds the APK; download it from the run's *Artifacts* section and install it on the phone.

Versions: AGP 8.10.1, Kotlin 2.2.0, Gradle 8.14.3, minSdk 29 (Android 10), targetSdk 34.

## Layout

```
app/src/main/java/dev/gifstickers/app/
  core/                      pure Kotlin, no Android types
    GifDecoder.kt            GIF parsing, LZW, compositing
    Timeline.kt              10 s limit, fps cap, frame cap, 8 ms minimum
    StickerPipeline.kt       diffing, quality search, frame dropping
    WebpMuxer.kt             still WebPs → animated WebP
  AndroidImageOps.kt         scaling/masking with Canvas, encoding with Bitmap.compress
  ResultStore.kt             results in app storage + copies in Pictures/GIF Stickers
  Jobs.kt                    background conversion queue
  *Activity.kt               UI (framework widgets, built in code)
app/src/androidTest/         smoke test that CI runs on an Android 14 emulator
```

## What was tested

- `GifDecoder` against ImageMagick's `-coalesce` on 10 GIFs (transparency, disposal 2 and 3, interlaced, sub-rectangle frames, zero delays, single frame): every frame identical, pixel for pixel.
- The full pipeline on the JVM with libwebp (via Pillow) standing in for `Bitmap.compress`: all outputs 512 × 512, under the limit, ≤ 10 s, frames ≥ 8 ms, at least 2 frames; decoded frames match the expected ones (PSNR 33–61 dB). Chrome's decoder (Skia, the same codec Android uses) reads them as animated with the right frame counts and timings.
- `SmokeTest` runs in CI on an Android 14 emulator: real `Bitmap.compress` output decoded by Android's own `ImageDecoder` as a 512 × 512 animated image, import through the queue, the results screen opened and rotated, and the share flow.
