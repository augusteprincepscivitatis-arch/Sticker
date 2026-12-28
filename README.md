# GIF Stickers

Android sticker app: turns GIFs into smooth animated WhatsApp stickers and hands them to WhatsApp as packs.

## Why packs

WhatsApp's own "GIF → sticker" tool re-encodes the GIF and keeps only about 30 time steps of it,
whatever its length (measured: each frame shows for about length ÷ 30, so a 5 s GIF plays at about
6 fps and the loop runs faster than the original). Stickers that arrive in a pack from a sticker app
are used as they are. So this app makes the final 512 × 512 animated WebP itself and gives WhatsApp
that file, through the standard sticker-pack content provider.

## Making a sticker

- **Add GIFs** (in a pack or on the home screen), or share GIFs to the app from any gallery, browser or keyboard.
- Editor: fit, fill, stretch, or drag and pinch the GIF into place; transparent, white or black background; optional rounded corners.
- Preview plays the exact file WhatsApp will get, with its frame rate, frame count, length, size and quality → **Add to pack**, **Discard** or **Edit**. The menu has **Save as GIF instead**.
- In a pack: **Add to WhatsApp** (3 to 30 stickers), per sticker emoji, pack icon, share, delete.
- Preview sliders: **size** 150–512 px, **file size** 100–1024 KB, **frame rate** 10–30 fps, then **Make again**. **Send to WhatsApp** hands the file straight to WhatsApp, outside any pack. WhatsApp's pack rules are 512 px and 500 KB; stickers outside them may be rejected in packs. Smooth stickers seen in the wild break both rules (one measured: 150 × 150 px, 903 KB, 30 fps).

## The sticker encoder

WhatsApp's limits (github.com/WhatsApp/stickers, StickerPackValidator): animated WebP, 512 × 512,
≤ 500 KB, ≤ 10 s, frames ≥ 8 ms; pack 3–30 stickers, tray icon 96 × 96 PNG ≤ 50 KB.

Inside 500 KB:

1. **Even timing**: GIFs faster than the frame rate are resampled on a constant clock; GIFs no faster than it keep their own timing exactly (resampling a 28 fps GIF onto a 30 fps grid would show some frames twice as long).
2. **Shimmer freezing**: 16 × 16 blocks whose colour barely changes (dither noise, camera grain) are kept from the previous frame, so the bytes go to the parts that move.
3. **Quality** is searched as high as the size allows; without any freezing first, as long as quality stays at 60 or more.
4. **Partial frames**: each frame stores only the changed rectangle, unchanged pixels transparent and blended over the previous frame where that's exact.
5. **Picture first**: strong freezing leaves blocky patches in grainy GIFs, so the frame rate goes down (20, then 15 fps) before the freezing gets stronger than the gentle level. Below that: stronger freezing, then 12, 10, 8, 6 fps. *Frame rate first* in Settings keeps the frame rate instead.

GIFs longer than 10 s are sped up or cut (Settings).

## Building

Needs JDK 17+ and the Android SDK (compileSdk 35). No third-party dependencies.

- **Android Studio**: open this folder, let it sync, run on your phone.
- **Command line**: `./gradlew assembleRelease` → `app/build/outputs/apk/release/app-release.apk` (signed with the debug key so it installs directly).
- **GitHub**: the workflow in `.github/workflows/build.yml` builds the APK (download it from the run's *Artifacts*) and runs the smoke test on an Android 14 emulator. The signing key is kept between runs so updates install over the old version: in the Actions cache by default (dropped after 7 days without a build), or permanently from a `SIGNING_KEYSTORE` repo secret (base64 of a keystore with alias `androiddebugkey`, passwords `android`).

Versions: AGP 8.10.1, Kotlin 2.2.0, Gradle 8.14.3, minSdk 29 (Android 10), targetSdk 34.

## Layout

```
app/src/main/java/dev/gifstickers/app/
  core/                      pure Kotlin, no Android types
    GifDecoder.kt            GIF parsing, LZW, compositing
    Timeline.kt              10 s limit, steady clock
    Framing.kt               where the GIF sits in the square
    StickerPipeline.kt       frames → WebP sticker within 500 KB
    WebpMuxer.kt             still WebPs → animated WebP
    Quantizer.kt, GifEncoder.kt, GifPipeline.kt   "Save as GIF"
  AndroidRenderer.kt         draws frames into the square with Canvas, WebP stills
  CropView.kt                the squaring editor's view (drag, pinch)
  EditorActivity.kt          step 1: square it
  PreviewActivity.kt         step 2: the real sticker playing → add to pack
  MainActivity.kt            packs
  PackActivity.kt            one pack, Add to WhatsApp
  PackStore.kt               packs on disk (JSON + WebPs + tray.png)
  StickerContentProvider.kt  what WhatsApp reads
  WhatsApp.kt                add intent, "already added" check
  Session.kt                 the GIFs being worked on
app/src/androidTest/         smoke test that CI runs on an Android 14 emulator
```

## What was tested

- `GifDecoder` against ImageMagick on 10 GIFs (transparency, disposal 2 and 3, interlaced, sub-rectangle frames, zero delays): identical frames, pixel for pixel.
- Sticker encoder on the JVM: every output parsed and decoded by libwebp (Pillow) and Chrome, frame timings checked against the steady clock.
- `SmokeTest` on an Android 14 emulator: the encoder with Android's Canvas and WebP encoder for every framing mode and a tight budget; three GIFs through editor → preview → pack; the pack read back through the content provider like WhatsApp does, every file checked against WhatsApp's validator rules (size, dimensions, animation, frame durations, length, tray, emoji); pack screen with a recreate, Add to WhatsApp without WhatsApp installed, home screen, settings, and sharing a GIF into the app.
