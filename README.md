# SoundCutter

Split a long recording into smaller M4A files on Android 10 or later. Choose a file or share audio from your recorder. Set a size limit and repeat a few seconds at each cut so a sentence is easier to follow across parts.

<img src="docs/media/demo.gif" width="300" alt="SoundCutter selecting and splitting a synthetic recording on an Android 16 emulator">

## How it works

- Choose **1–2,000 MB** per part and **0–30 seconds** of overlap. Defaults are 80 MB and 5 seconds. Each limit includes overlap and container overhead. One MB is 1,000,000 bytes.
- AAC in M4A or MP4 is copied without re-encoding. Other decodable mono or stereo tracks, including supported MP3, WAV and Ogg/Opus files, are converted to AAC in M4A at 96 kbps mono or 128 kbps stereo. Codec support varies by device.
- Save to `Music/SoundCutter/<recording name>/` or pick a parent folder. The app remembers the folder permission and creates one subfolder per recording.
- File names show minutes and seconds. For example, `0.00-23.40.m4a` and `23.35-47.00.m4a` share five seconds. Minutes continue past 59.
- Follow progress in a notification, cancel a split, preview parts or share one or all of them. Reopening the app restores the last successful list. Earlier exports stay on disk.

Processing is local. No account, internet permission or analytics are required. Temporary copies and conversions need free storage. Protected or unsupported tracks may fail. If an overlap cannot fit, raise the part size or reduce the overlap. A forced stop interrupts the job.

## Build and install

Check [Releases](https://github.com/aToom13/SoundCutter/releases) for signed APKs or build locally with JDK 17, Android SDK Platform 36 and Build Tools 35.0.0 and 36.0.0.

Set `ANDROID_HOME` or put your SDK location in an untracked `local.properties` as `sdk.dir=/path/to/sdk`. Use the included Gradle wrapper.

```sh
./gradlew assembleDebug testDebugUnitTest lint assembleRelease
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
```

Replace `emulator-5554` with your emulator serial. Android only permits an in-place update signed by the same key. Use a fresh emulator if the existing installation has a different signature.

### Release signing

Without `keystore.properties`, Gradle builds `app/build/outputs/apk/release/app-release-unsigned.apk`. Sign it before installation or distribution. To sign during the build, create a private `keystore.properties` in the repository root with `storeFile` (absolute or relative to the repository root), `storePassword`, `keyAlias` and `keyPassword`. Keep the key outside the repository. Never commit signing credentials.

GitHub Actions runs a clean build, unit tests and lint. Its artifact contains a debug APK, an unsigned release APK and `SHA256SUMS`. After extracting the artifact, run `sha256sum -c SHA256SUMS` in its root.

## Test with synthetic audio

Install FFmpeg with AAC, MP3 and Opus encoders. Generate the fixtures without connecting to a device:

```sh
bash tools/check-device.sh --fixtures-only
```

This creates an 80-second AAC pink-noise recording and three short tones in `app/build/test-audio/`. A clean build removes them. No personal recordings are needed. To regenerate them, build the test APKs and run the full check, put ADB on your PATH and start a disposable emulator with at least 1 GB free:

```sh
SOUND_CUTTER_SERIAL=emulator-5554 bash tools/check-device.sh
```

The check constructs a recording over 300 MB and two hours long. It verifies the 80 MB cap, identical AAC samples, five-second and zero overlap, MP3/WAV/Ogg conversion, cancellation and MediaStore export.

For the optional folder and background-service check, select a writable test folder in the app first. Keep the emulator idle during the check.

```sh
adb -s emulator-5554 shell am instrument -w -e folderOnly true com.atom13.soundcutter.test/com.atom13.soundcutter.SplitterCheck
```

## License

[MIT](LICENSE) © 2026 Atom13.
