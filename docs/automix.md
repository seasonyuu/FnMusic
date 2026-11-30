# AutoMix on Android

AutoMix is an opt-in Beta mode in **Settings → Playback settings → Playback transition**. The default
is None. Existing Crossfade settings migrate once to None/Crossfade and retain
their 1–8 second duration. AutoMix can fall back to Crossfade (enabled by default)
or normal track advancement. A settings read failure leaves transitions off.

The behavioral reference is [SPlayer-Next PR #429](https://github.com/SPlayer-Dev/SPlayer-Next/pull/429),
fixed at [`ae4d3255de854ed36e8eeaa447d03f0aa0589cd2`](https://github.com/SPlayer-Dev/SPlayer-Next/tree/ae4d3255de854ed36e8eeaa447d03f0aa0589cd2).
FnMusic implements Android orchestration and musical algorithms independently;
no SPlayer application or native-engine source is bundled. Model/runtime/DSP
licenses are separate from the FnMusic Apache-2.0 license.

## Components and execution

`:core:automix` owns model installation, musical features, planning, vocal
protection, disk windows and Signalsmith Stretch JNI. `:core:player` owns actual
Media3 extraction, queue identity, deadlines, audible position and the single
output. `:core:model` supplies settings, component and transition state contracts.

All inference uses ONNX Runtime Android **1.28.0**, CPU FP32, two execution threads,
sequential execution, with spinning and persistent CPU arenas disabled. There is
no GPU, quantized or server-side substitute. The non-exported bound service runs
in `:automix`; the Application skips AppGraph/player/database initialization in
that process. Binder carries file descriptors and small metadata, never PCM or
tensors. Cancellation unbinds the service and releases its disposable process;
Binder death becomes a preparation failure without killing playback.

Beat This! and HT Demucs v2 are required together. Settings show two equally sized,
outlined model cards with download progress filling each card from left to right.
The user starts **Download all** or **Remove all**; individual model operations
are not exposed. Download all installs missing/invalid models sequentially,
preserving installed models on retry. Cancellation stops the batch and discards
the unfinished archive; a partially installed pair remains unavailable until
completed. Removal invalidates pending plans and removes both model directories.
Opening settings or choosing AutoMix never downloads models. Downloads expose size,
speed, progress, cancel, retry, validation errors and removal. Archive size and
SHA-256, a pinned manifest, every model/check digest, entry names and expanded
size are checked before installation. Interrupted swaps recover their previous
model before abandoned staging is cleaned. Installed files are validated again
at startup; **Installed** becomes **Ready** only after actual model execution and
its published FP32 test vector (`rtol=1e-3`, `atol=1e-3`).

| Component | Download bytes | Archive SHA-256 |
| --- | ---: | --- |
| Beat This! 1.1.0 / v2 | 76,981,537 | `2bc9a93d9b69fe175294438f1f85ce1ca5d2e8f7bc5e1f0306cd3822eb5ec221` |
| HT Demucs 4.0.1 / v2 | 98,431,199 | `4444b909b1621a051e58f761ec28679d53c1cee3d2e527b87fdd2c04271d8a05` |

The two models occupy about 262 MB unpacked. They live under the app's no-backup
directory, separately from persistent media caching. The APK bundles the runtime
and native DSP, not weights. Both arm64-v8a and x86_64 are built. Sources and
notices appear in [third_party/README.md](../third_party/README.md) and the app's
offline open-source catalogue.

## Algorithm correspondence

| Stage | Android behavior |
| --- | --- |
| Feature windows | Current tail and incoming head, at most 40 s each; 22.05 kHz stereo to mono features, 1024-point Hann mel spectrum, 128 Slaney bands, 20 ms hop; 4096-point chroma and 100 ms RMS/novelty. Windows shorter than the model's 30 s context fall back. |
| Beat evidence | Original Beat This! FP32 model, 1500-frame contexts with six-frame boundaries and overlapping prediction stitching. No fabricated grid for insufficient evidence. |
| Grid/anchors | At least eight beats across three seconds, stability ≥0.85, least-squares period, local downbeat support and half/double-time folding. |
| Planning | Original-entry preference, 8/4/2-bar candidates, energy/chroma/phrase-end scores, 3.5–18 s limit. ≤8% tempo correction supports phrase or handoff; ≤25% folded difference can use an original-speed bridge. |
| Separation | Original HT Demucs FP32, 44.1 kHz stereo, 172032-frame windows, 25% overlap-add, ±1.5 s context where available, at most 24 s per side. |
| Vocal protection | Entire skipped incoming intro is included; unsupported window coverage rejects the plan. Activity detection, 100 ms breathing-gap search, 400–900 ms voice handoff, shortened phrase retry; either voice losing >1 s rejects the plan. |
| Mixing | Separate drums/bass/vocals/residual accompaniment envelopes; 150 Hz kick separation, linear bass exchange, squared-sine incoming drums, power constraint and incoming/outgoing loudness ratio. Bridge rhythm handoff is about 250 ms. |
| Tempo | Only outgoing audio changes rate. Original and stems pass through the same eight-channel transform, with lookahead/latency removed and finite tail drain. User speed/pitch must be default. |

## Playback ownership and timing

Analysis starts once the current pair has stable durations and seekability. Only
one pair and one extra decoder run at a time. Actual source identity includes
account epoch, quality, queue entry and URI; equal song IDs do not conflate repeat
entries. The window decoder uses the same authentication and quality source
factory as playback. It seeks slightly early and trims by PCM timestamps, yields
when the audible slot needs buffer, and emits finite stereo windows. It never
reports a track as played. Unseekable, incomplete or changed sources fall back.

NAS HLS uses analysis leases separately from playback leases. Shared song
sessions take heartbeat positions from playback owners; an analysis tail read
cannot move the playback heartbeat or quit another owner's active session. The
legacy player owner is retained during analysis maintenance. The NAS wire
protocol is unchanged; see [api.md](../api.md).

Completed plans remain dormant until the 45 s scheduling window. Preparation
checks the entry deadline, including already-rendered output; continuation and
stem stream must be ready at least two seconds before entry. `PcmMixer` checks
its own rendered cursor again when installing. Stale account/quality/settings
results cannot install. A failed pair is not repeatedly analyzed in the same
context.

The outgoing raw decoder supplies audio until the planned start. During AutoMix,
a bounded 2 MiB mailbox supplies two eight-channel stem frames; all disk reads,
resampling and time stretching happen on background workers. The output thread
only applies envelopes, shared EQ, limiting and quantization. No inference,
file reads or blocking waits occur in its frame loop.

`PcmOutputTimeline` changes source-time slope only at the actual entry frame.
At completion it maps the incoming decoder to the end of the portion already
mixed. The queue, MediaSession metadata, artwork and lyrics change when that
frame becomes **audible**, not when it was decoded/rendered. Decoder continuation
is trimmed to that same endpoint. AirPlay replays final processed PCM after FLUSH
without applying DSP again. Pause keeps pending state; seek, manual skip, route
change and successor replacement cancel/rebuild from audible position. Disabling
transitions allows an already-started mix to finish. Process recovery does not
restore a partially mixed transition.

The player displays the executed mode, so AutoMix fallback says “交叉过渡中”. Mini
and full-player progress fills glow only during an audible transition. The glow
uses the theme accent and a single slow swell; disabled system animations keep a
steady highlight.

## Bounds and fallback

Model preparation requires at least 1536 MiB available memory and no system
low-memory/severe thermal signal. While inference runs, a 500 ms monitor checks
cancellation, context, temperature and a 256 MiB memory reserve. These conservative
initial limits follow measured FP32 peak memory; they are not a device benchmark.

The analyzer retains at most eight compact profiles and four completed window
pairs, bounded to 256 MiB including reserved workspace. Active files are pinned
against eviction. Raw features and intermediate stems are removed after use;
startup removes abandoned derived windows. Playback's existing PCM limits are
unchanged. Insufficient resources, missing/invalid models, incompatible tempo,
vocal loss, unavailable source, missed deadline and worker failure have distinct
state reasons and never silently select a smaller model.

## Verification and remaining acceptance

`AutoMixReferenceTest` compares 36 independently generated profiles against
numeric results from the fixed upstream revision: strategy, vocal acceptance,
loss values and all envelope endpoints. Expected values and their provenance are
under `core/automix/src/test/resources`; tests do not execute upstream code.

Local commands:

```sh
./gradlew testDebugUnitTest :core:model:test :app:assembleDebug :app:assembleRelease
./gradlew :core:automix:assembleDebugAndroidTest :core:player:assembleDebugAndroidTest \
  :feature:music:assembleDebugAndroidTest :app:assembleDebugAndroidTest
```

Use a verified dedicated emulator and install with `adb install -r`, then invoke
`am instrument` directly; do not use uninstall or clear-data cleanup. Follow
[testing.md](testing.md). Scoped classes:

- `core.automix`: `AutoMixComponentManagerTest` (small offline archive fixtures), `ModelInferenceTest`, `WorkerIsolationTest`,
  `NativeTimeStretchTest`, `AutoMixAnalyzerTest`.
- `core.player`: `AutoMixWindowDecoderTest`, `AutoMixQueuePlaybackTest`,
  `AutoMixOutputBudgetTest`, `CrossfadePlaybackTest`, `PcmDecodePipelineTest`,
  `PcmOutputPipelineTest`.
- `feature.music`: `PlaybackTransitionSettingsTest`, `PlayerSliderTest`.

Real-model tests require `-e automix_models true` and the fixed model/check files
under the **test APK's** `files/automix-models`. `AutoMixAnalyzerTest` also requires
`beat.manifest.json` and `demucs.manifest.json` there. Without the explicit flag,
these tests are skipped, not claimed as successful model verification. The test
installs fixtures into its own no-backup directory. Generated music exercises the
real models and planner; fixed-plan playback fixtures separately verify session
and queue mechanics.

On the dedicated FnMusic_Crossfade_Test emulator with 4 GiB RAM, the real model
chain produced a 15.609 s phrase, outgoing rate 1.02494, and 749233 frames at
48 kHz in about 24.5 s. Published vectors passed; measured peak process RSS was
about 585 MiB for Beat This! and 1.15 GiB for Demucs. A 2 GiB emulator triggered
system memory recovery and was insufficient for the complete test environment.
These are emulator observations, not phone latency, temperature or battery claims.

On the same emulator, the DSP portion (stem envelopes, ten-band EQ and
quantization) measured p50 0.106 ms and p99 0.158 ms per 480-frame / 10 ms block,
after 200 warm-up blocks and across 1000 measured blocks. This excludes disk
preparation, receiver transport and the system's AudioTrack scheduling. The
finite-window device suite also seeks a generated offline fragmented-MP4 HLS
fixture; it makes no live NAS requests.

Physical-phone cold/warm profiling, long-session thermal/battery measurements,
live NAS reads, Bluetooth routing and real AirPlay listening remain separate
acceptance checks. Generated fixtures and receiver simulation do not establish
subjective musical quality, vocal preservation on every recording, or a real
receiver's audible output.
