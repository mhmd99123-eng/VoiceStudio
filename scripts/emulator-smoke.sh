#!/usr/bin/env bash
set -euo pipefail
pkg=com.voicestudio.local
adb install -g app/build/outputs/apk/debug/app-debug.apk
adb install -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb push smoke-input.onnx /data/local/tmp/voice-smoke.onnx
adb shell "run-as $pkg sh -c 'cat /data/local/tmp/voice-smoke.onnx > cache/smoke-input.onnx'"
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell input keyevent 82
adb shell am instrument -w "$pkg.test/$pkg.StudioSmokeRunner" | tee emulator-smoke.log
grep -Fqx 'VOICE_STUDIO_SMOKE_PASS' emulator-smoke.log
