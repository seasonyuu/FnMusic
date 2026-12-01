# Website screenshots

Captured on 2026-12-01 from the `Pixel_10_Pro_Fold` AVD using the Android app built from `v0.4.0` (`dcaa083`). The capture build is the debug variant of the same release source. No image compositing, UI replacement or cropping is applied.

| File | Screen | Native size |
| --- | --- | --- |
| `equalizer-fold.png` | Expanded inner display, player equalizer sheet | 2076 × 2152 |
| `crossfade-cover.png` | Folded cover display, crossfade settings | 1080 × 2364 |
| `automix-cover.png` | Folded cover display, AutoMix settings with models not downloaded | 1080 × 2364 |
| `library.png` | Folded cover display, music library | 1080 × 2364 |
| `player.png` | Folded cover display, paused player | 1080 × 2364 |
| `lyrics.png` | Folded cover display, online lyrics settings | 1080 × 2364 |

The emulator was updated in place. Existing application data was preserved; the original equalizer state, transition mode/duration and device posture were restored after capture. No model download or playback was started for these images.

Capture uses `adb exec-out screencap -p -d <display-id>` with the active physical display from `adb shell dumpsys SurfaceFlinger --display-id`. Explicit display selection avoids a multi-display warning contaminating the PNG stream.

Artwork shown in the app belongs to its respective rights holders; these images do not extend the project's code license to music artwork or other third-party material. See the repository's [license scope](https://github.com/seasonyuu/FnMusic/blob/main/LICENSE-SCOPE.md).
