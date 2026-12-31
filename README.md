# AuthRec

![AuthRec: pocket photography and cinematography](docs/banner.webp)

<p align="center"><a href="docs/tour/interface.md"><img src="docs/tour/box-interface.webp" width="20%" alt="Interface"></a><a href="docs/tour/looks.md"><img src="docs/tour/box-looks.webp" width="20%" alt="Looks"></a><a href="docs/tour/words.md"><img src="docs/tour/box-words.webp" width="20%" alt="Words"></a><a href="docs/tour/photo.md"><img src="docs/tour/box-photo.webp" width="20%" alt="Photo"></a><a href="docs/tour/gallery.md"><img src="docs/tour/box-gallery.webp" width="20%" alt="Gallery"></a></p>

Android camera app that records **log video straight from the sensor's RAW stream**. The GPU
does demosaic → colour → log → LUT in real time; the phone's ISP only meters (exposure, white
balance, colour matrix, lens shading).

## Features

**Recording**
- Open gate 4096×3072 (or 2K superpixel) from 14-bit RAW, 24/25/30 fps
- Apple Log / S-Log3 / LogC3, or the look baked in
- HEVC 10-bit, HEVC 8-bit, H.264; up to 150 Mbps
- 4:3, 16:9, 2:1, 2.39:1 and vertical support; the viewfinder shows the frame beside the controls
  or as large as the screen allows
- ISP source as an option: the camera's own 10-bit HLG video with your log and look on top, for
  far less heat, with the phone's sharpening, noise reduction and colour boost turned down where
  it allows (its tone stays in the picture)
- Pause / resume, stills while recording (the recorded frame, with the look)

**Lenses and zoom**
- Finds lenses hidden from normal apps (ultrawide, telephoto where the phone allows)
- Zoom by pinch or by sliding along the lens track, with a ruler showing the zoom and its 35 mm
  equivalent; past the next lens's field of view that lens takes over, also in the middle of a clip
  (Settings → App → Zoom changes lens)
- Change lens while recording: the clip carries on

**Looks**
- Live 3D LUTs and looks; LUT import; profiles (the look with its adjustments and the video
  format) sharable as a file with the LUT inside; a shelf for the ones you don't use every day
- Look editor (tone with a custom curve, colour, toning, mixer, and Texture / Clarity / Dehaze kept
  with the look as a profile) on the camera's frame or bundled reference scenes; exports `.cube`
- Look AI: describe a look in words, or pick a picture whose colours become a look. Runs on the
  phone; the language model (2.8 GB) is downloaded once, when you ask for it
- eDR (extended dynamic range): customizable highlight and shadow recovery
- EVO (exposure value optimizer): eases the exposure down, smoothly, when bright surfaces blow out
- Texture / Clarity / Dehaze (with a highlight bloom) for photos and look-baked video

**Exposure, focus, clean-up**
- AE Auto / Priority / Locked / Manual, ISO and shutter dials
- Tap to focus and follow, long-press to lock; native or contrast-detect AF; focus peaking
- Temporal colour noise reduction (Quality or Fast) with hot pixel fix
- Torch for video and photos

**Photo mode**
- A burst aligned and merged in RAW, colour noise reduction on the merged frame, the look
  applied; JPEG (+ optional DNG); manual shutter up to ½ s

**App**
- Glass interface (or the Classic layout); Simple and Pro mode; the screen turns upright with the
  phone; as much or as little information over the image as you like
- Gallery, a tap from the viewfinder: videos play in the app (or open in another), with Compress
  (HEVC / H.264 / AV1 on the CPU, size-capped for grain), photos in a grid you pinch (grouped by date from a step out), RAW
  beside its JPEG as one; swipe from one to the other, dates up the left side

## Status

1.0. Developed on a Xiaomi 14 (Android 16 / HyperOS 3); tested on a Xiaomi 15 Ultra, Xiaomi 12
and realme GT Master Edition. Needs Android 12+, Camera2 RAW support, and a strong GPU
(Snapdragon 8 Gen 2 or stronger recommended). The phone warms up quickly under this load (the app
warns, and stops a recording before the phone would close it); support for other SoC families
such as MediaTek or Google Tensor is unconfirmed.

## Install

Download `AuthRec-<version>.apk` from [Releases](https://github.com/lahaan/AuthRec/releases) and
open it.

**Reporting a problem:** Settings → App → **Send diagnostics** and share the file (plus the clip
itself, as a file, if a recording looks wrong).

**Updating:** Settings → App → **Check for updates** looks for a newer version here on GitHub
(pre-releases too) and installs it over yours, keeping your settings and looks.

**Privacy:** the app goes online only when you ask it to: to check for (and download) an update, and
to download the look AI's model.

## Build

`./gradlew assembleDebug` (Android Studio's JDK; NDK and CMake from the SDK manager, versions in
`app/build.gradle.kts`). The first build compiles x265, x264, SVT-AV1 and llama.cpp (a few
minutes). Release builds are signed when a git-ignored `keystore.properties` sets `storeFile`,
`storePassword`, `keyAlias` and `keyPassword`. adb test hooks: `CameraActivity.handleCommands`.

## Licence

[GPL-3.0](LICENSE). Bundled (`app/src/main/cpp/third_party`):
[x265](https://x265.org) 4.2 and [x264](https://www.videolan.org/developers/x264.html) (GPL-2.0-or-later),
[SVT-AV1](https://gitlab.com/AOMediaCodec/SVT-AV1) 4.2.0 (BSD-3-Clause-Clear + AOM patent licence)
for Compress; [llama.cpp](https://github.com/ggml-org/llama.cpp) (MIT) for the look AI. The look
AI's language model, Gemma 4 E2B (Apache-2.0), is downloaded on request, not bundled.
Licence texts ship in the app (Settings → App → About & licences).
