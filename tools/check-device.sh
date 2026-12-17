#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p app/build/test-audio
ffmpeg -y -hide_banner -loglevel error -f lavfi -i 'anoisesrc=color=pink:sample_rate=44100:seed=13' -t 80 -ac 1 -c:a aac -b:a 160k app/build/test-audio/reference.m4a
ffmpeg -y -hide_banner -loglevel error -f lavfi -i 'sine=frequency=440:sample_rate=44100' -t 12 -c:a libmp3lame -b:a 96k app/build/test-audio/voice.mp3
ffmpeg -y -hide_banner -loglevel error -f lavfi -i 'sine=frequency=330:sample_rate=44100' -t 12 -c:a pcm_s16le app/build/test-audio/voice.wav
ffmpeg -y -hide_banner -loglevel error -f lavfi -i 'sine=frequency=550:sample_rate=48000' -t 12 -c:a libopus app/build/test-audio/voice.ogg
if [[ ${1:-} == --fixtures-only ]]; then exit 0; fi
serial=${SOUND_CUTTER_SERIAL:-${ANDROID_SERIAL:-}}
[[ $serial =~ ^emulator-[0-9]+$ ]] || { echo "Set SOUND_CUTTER_SERIAL to an emulator serial." >&2; exit 2; }
adb_cmd=(adb -s "$serial")
[[ $("${adb_cmd[@]}" shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]] || exit 2
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
"${adb_cmd[@]}" install -r app/build/outputs/apk/debug/app-debug.apk
"${adb_cmd[@]}" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
result_file=$(mktemp)
trap 'rm -f "$result_file"' EXIT
"${adb_cmd[@]}" shell am instrument -w com.atom13.soundcutter.test/com.atom13.soundcutter.SplitterCheck | tee "$result_file"
grep -q '^PASS:' "$result_file"
