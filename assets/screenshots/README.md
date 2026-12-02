# Website screenshots

Captured from the `Pixel_10_Pro_Fold` AVD. The settings screenshots were refreshed on 2026-12-02 using the debug build of `v0.4.1` (`a5758c3`). The unchanged library, player and lyrics screenshots were captured on 2026-12-01 using `v0.4.0` (`dcaa083`). No image compositing, UI replacement or cropping is applied.

| File | Screen | Native size | Version |
| --- | --- | --- | --- |
| `equalizer-fold.png` | Expanded inner display, enabled equalizer settings page | 2076 × 2152 | v0.4.1 |
| `equalizer-disabled-cover.png` | Folded cover display, disabled equalizer with manual controls expanded | 1080 × 2364 | v0.4.1 |
| `crossfade-cover.png` | Folded cover display, crossfade settings | 1080 × 2364 | v0.4.1 |
| `automix-cover.png` | Folded cover display, AutoMix settings with models not downloaded | 1080 × 2364 | v0.4.1 |
| `library.png` | Folded cover display, music library | 1080 × 2364 | v0.4.0 |
| `player.png` | Folded cover display, paused player | 1080 × 2364 | v0.4.0 |
| `lyrics.png` | Folded cover display, online lyrics settings | 1080 × 2364 | v0.4.0 |

The emulator was updated in place. Existing application data was preserved; the original equalizer state, transition mode/duration and device posture were restored after capture. No model download or playback was started for these images.

Capture uses `adb exec-out screencap -p -d <display-id>` with the active physical display from `adb shell dumpsys SurfaceFlinger --display-id`. Explicit display selection avoids a multi-display warning contaminating the PNG stream.

Artwork shown in the app belongs to its respective rights holders; these images do not extend the project's code license to music artwork or other third-party material. See the repository's [license scope](https://github.com/seasonyuu/FnMusic/blob/main/LICENSE-SCOPE.md).
