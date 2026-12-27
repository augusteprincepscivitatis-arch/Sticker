# GIF Stickers

Android app that turns GIFs into square, optimised GIFs for making WhatsApp stickers.

For each GIF: choose how it becomes square (fit, fill, stretch, or drag and pinch it into place; transparent, white or black background; optional rounded corners), preview the result playing, optionally see it as the 512 × 512 animated WebP a sticker maker would turn it into, then save it to **Pictures/GIF Stickers** or discard it.

## Output

- Square GIF, 512 × 512 by default (384, 320, 256 in Settings)
- At most 70 frames by default (30/50/100/no limit), frame rate capped at 25 fps, at most 10 s (WhatsApp's sticker limit): longer GIFs get sped up or cut
- Optional file size limit: colours go down first (to 64), then frames
- One palette for the whole animation (median cut + k-means), so static areas don't flicker; optional ordered dithering
- Frame diffs: each frame stores only the rectangle that changed, unchanged pixels inside it transparent, with "restore to background" disposal where pixels have to disappear

WhatsApp's own rules for the final sticker (from github.com/WhatsApp/stickers): animated WebP, 512 × 512, ≤ 500 KB, ≤ 10 s, frames ≥ 8 ms. There's no frame-count rule.

## Using it

- **Add GIFs**, or share GIFs to the app from any gallery, browser or keyboard. Several at once go through the editor one by one.
- Editor → **Create GIF** → preview (tap to pause; **As WebP sticker** shows the sticker version) → **Save**, **Discard** or **Edit**.
- Saved GIFs are listed on the home screen; tap one to share or delete it.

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
    Timeline.kt              10 s limit, fps cap, frame cap
    Framing.kt               where the GIF sits in the square
    Quantizer.kt             shared palette, colour mapping, ordered dither
    GifEncoder.kt            LZW encoder, frame diffs, disposal
    GifPipeline.kt           plan → render → palette → encode, size limit
    StickerPipeline.kt       WebP version for the preview
    WebpMuxer.kt             still WebPs → animated WebP
  AndroidRenderer.kt         draws frames into the square with Canvas
  CropView.kt                the squaring editor's view (drag, pinch)
  EditorActivity.kt          step 1: square it
  PreviewActivity.kt         step 2: preview, save/discard/edit
  Session.kt                 the GIFs being worked on
  ResultStore.kt             saved GIFs (+ copies in Pictures/GIF Stickers)
app/src/androidTest/         smoke test that CI runs on an Android 14 emulator
```

## What was tested

- `GifDecoder` against ImageMagick on 10 GIFs (transparency, disposal 2 and 3, interlaced, sub-rectangle frames, zero delays): identical frames, pixel for pixel.
- GIF output on the JVM for fit/fill/stretch/zoomed framings, transparent and coloured backgrounds, size limits, dithering: Pillow and ImageMagick decode every output identically, with zero transparency errors against the expected frames; Chrome reads them with the right frame counts and timings.
- `SmokeTest` in CI on an Android 14 emulator: the encoder with Android's Canvas for every framing mode, the size limit, the WebP preview path, the full editor → preview → save/discard flow over two GIFs, the home screen grid with a recreate, and sharing a GIF into the app.
