# Choosing verification

Use checks that exercise the changed behavior. The commands below are alternatives,
not a checklist to run for every edit. Build prerequisites are in the
[development guide](development.md#build-from-source).

## Local checks

| Change | Starting point |
| --- | --- |
| Documentation only | Review links and command examples; `git diff --check` |
| Android module logic | `./gradlew :data:testDebugUnitTest` (replace `:data` with the affected Android module) |
| One regression | Add `--tests '*RelevantTestClass'` to that module's unit-test task |
| App wiring or resources | `./gradlew :app:assembleDebug` plus tests for affected behavior |
| Shared changes spanning Android modules | `./gradlew testDebugUnitTest` |
| Python verification tools | `python3 -m unittest discover -s scripts -p 'test_verify_*.py' -v` |

`:core:model` is a Kotlin/JVM module, so its test task is `:core:model:test`,
not `testDebugUnitTest`. An APK build verifies compilation and packaging, not
runtime behavior. Python discovery includes test classes declared after a file's
`unittest.main()` block.

Normal lyric unit tests use fixtures; leave `FNMUSIC_LYRICS_SMOKE` unset for local
verification. Dependency resolution may still require network access. Live NAS
verifiers and opt-in lyric smoke checks are separate integration checks, not part
of the local fixture suite.

## Device checks

Follow the [app and data preservation rules](../AGENTS.md#emulator-app-and-data-preservation).
Use an explicitly designated test emulator for any test that may uninstall apps
or clear data, including when cleanup behavior is unknown. Existing connected
emulators are not automatically disposable.

Select and verify the dedicated emulator's serial before running a device task:

```sh
adb devices -l
# Set TEST_EMULATOR_SERIAL to the verified dedicated emulator's serial first.
ANDROID_SERIAL="${TEST_EMULATOR_SERIAL:?Set a dedicated test emulator serial}" \
  ./gradlew :feature:music:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.seasonyuu.fnmusic.feature.music.LocalOutputSheetTest
```

Gradle device-test cleanup can remove installed packages. Reinstalling afterward
does not restore deleted data. Keep instrumentation class filters scoped to the
module that contains them.

For feature-specific verification:

- [Local audio output](local-audio-output.md): routing tests and physical-output acceptance.
- [Car projection](car-projection.md): Shizuku authorization and external-display acceptance.
- [Liquid menu](liquid-menu.md#repeatable-verification): rendering and interaction matrix.
  Its script currently selects the first connected device for each API level and
  does not honor `ANDROID_SERIAL`; ensure all eligible connected devices are
  dedicated test emulators before running it.
- [AirPlay](airplay.md#build-and-offline-checks): native/offline checks and separately
  enabled receiver verification. Advancing playback counters alone do not prove audible output.

If a safe test device is unavailable, complete relevant local checks and report
the device-validation gap. If an in-place installation fails, report the error
and known cause before corrective action; do not resolve it by uninstalling or
clearing the daily-use app.

## Completion evidence

Report the checks actually run and their outcome, plus any skipped checks and
remaining manual acceptance. Rerun affected checks after a fix; a passing run need
not be repeated unless a later change invalidates it.

## Equalizer on Pixel 10 Pro Fold

The opt-in fold tests use the debug activity's generated WAV tracks and the real MediaSession. They exercise both editor entries, change the emulator posture and font scale, and restore display settings and the previous EQ configuration. Starting the fixture replaces the current playback queue. Choose the Pixel 10 Pro Fold AVD by name and confirm its serial before running.

Build locally and install in place. Run the named instrumentation classes directly to preserve installed apps and data:

```sh
./gradlew testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :core:player:assembleDebugAndroidTest
adb -s "$TEST_EMULATOR_SERIAL" emu avd name
adb -s "$TEST_EMULATOR_SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$TEST_EMULATOR_SERIAL" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$TEST_EMULATOR_SERIAL" install -r core/player/build/outputs/apk/androidTest/debug/player-debug-androidTest.apk
adb -s "$TEST_EMULATOR_SERIAL" shell am instrument -w -e equalizer_fold true \
  -e class com.seasonyuu.fnmusic.EqualizerFoldTest \
  com.seasonyuu.fnmusic.debug.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$TEST_EMULATOR_SERIAL" shell am instrument -w -r \
  -e class com.seasonyuu.fnmusic.core.player.EqualizerAudioProcessorTest,com.seasonyuu.fnmusic.core.player.EqualizerPlaybackRestartTest,com.seasonyuu.fnmusic.core.player.AirPlayAudioSinkTest \
  com.seasonyuu.fnmusic.core.player.test/androidx.test.runner.AndroidJUnitRunner
```

The fold tests save screenshots in the debug app's cache. For example, retrieve the inner display in light appearance with `adb -s "$TEST_EMULATOR_SERIAL" exec-out run-as com.seasonyuu.fnmusic.debug cat cache/equalizer-inside-light.png > inside-light.png`. The audio tests report p99 processing time for 10 ms stereo buffers and steady-state AudioTrack underruns. Real receiver and Bluetooth listening are separate manual checks.

For cold-start verification, unlock the same emulator and run the following phases as separate instrumentation invocations. Check that each reports one passing test. The seed phase saves the previous EQ settings and persists a 500 Hz cut. The verify phase checks the new process ID, plays the fixture through the MediaSession, and measures the PCM written to the local AudioTrack. It restores the previous settings on exit. If interrupted between phases, repeat the command with `-e equalizer_cold restore` to recover the saved settings.

```sh
for phase in seed verify; do
  adb -s "$TEST_EMULATOR_SERIAL" shell am instrument -w -r -e equalizer_cold "$phase" \
    -e class com.seasonyuu.fnmusic.EqualizerColdPlaybackTest \
    com.seasonyuu.fnmusic.debug.test/androidx.test.runner.AndroidJUnitRunner
done
```

## Sleep timer offline acceptance

The debug APK includes `SleepTimerVerificationActivity`, which generates local quiet
WAV audio and uses the real player, now-playing UI, timer and settings store without
NAS authentication. It does not select a remote receiver. Starting playback replaces
the in-memory queue with two fixture tracks; it does not clear application data.

Use only the emulator authorized for the task. For the current task that is the
already-running `emulator-5554`; do not start another emulator or target a phone.
Install the debug APK in place, then launch:

```sh
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 shell am start -n com.seasonyuu.fnmusic.debug/com.seasonyuu.fnmusic.SleepTimerVerificationActivity
```

Check both player menus, default/remembered switch behavior, repeated preset selection,
hour/minute wheel snapping and the 24-hour boundary, artwork tint updates, preset-label
transitions, menu countdown updates, and a one-minute timer
while playing local audio in the background with the screen off. Check light/dark,
large text and narrow/landscape layouts, then restore display settings. The test
entry uses the same saved duration as the app, so restore the previous duration and
leave the timer off after acceptance. Do not run device test tasks with unknown cleanup
behavior on a daily-use emulator. `SleepTimerSheetTest` can be compiled using
`:feature:music:assembleDebugAndroidTest` without installing or running its test APK.
