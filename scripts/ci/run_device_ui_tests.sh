#!/usr/bin/env bash
# 在连接的真实 Android 设备上通过隔离 app_process 执行真实 View / Canvas / Animation / Looper 生命周期回归测试。
# 用法: scripts/ci/run_device_ui_tests.sh <adb_serial>
set -euo pipefail

SERIAL="${1:?Usage: $0 <adb_serial>}"
PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$PROJ"

JDKHOME="${JAVA_HOME:-}"
if [[ -z "$JDKHOME" || ! -x "$JDKHOME/bin/javac" ]]; then
  for cand in \
    /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
    /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
    /opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home; do
    [[ -x "$cand/bin/javac" ]] && { JDKHOME="$cand"; break; }
  done
fi
JAVAC="${JDKHOME:+$JDKHOME/bin/}javac"
JAR="${JDKHOME:+$JDKHOME/bin/}jar"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
[[ -d "$SDK" ]] || SDK="$HOME/Android/Sdk"
ANDROID_JAR="$(ls "$SDK"/platforms/*/android.jar | sort -V | tail -1)"
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"
D8="${BT%/}/d8"

[[ -d build/app ]] || ./build.sh legacy

OUT="$PROJ/build/device-ui-test"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex"

"$JAVAC" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -cp "build/app:build/stubs" -d "$OUT/classes" tests/recall/RecallTranslationDeviceTest.java
"$JAR" cf "$OUT/test.jar" -C "$OUT/classes" . -C build/app .
"$D8" --min-api 29 --lib "$ANDROID_JAR" --output "$OUT/dex" "$OUT/test.jar"
"$JAR" cf "$OUT/test-dex.jar" -C "$OUT/dex" .

HEX_ID="$(python3 -c 'import uuid; print(uuid.uuid4().hex)')"
DEV_DIR="/data/local/tmp/feishukit-translation-test-${HEX_ID}"
cleanup_dev() {
  adb -s "$SERIAL" shell "rm -rf '$DEV_DIR'" >/dev/null 2>&1 || true
}
trap cleanup_dev EXIT

adb -s "$SERIAL" shell "mkdir -p '$DEV_DIR'"
adb -s "$SERIAL" push "$OUT/test-dex.jar" "$DEV_DIR/test.jar" >/dev/null
adb -s "$SERIAL" shell "CLASSPATH=$DEV_DIR/test.jar app_process /system/bin com.chekayo.feishuantirecall.RecallTranslationDeviceTest $DEV_DIR"
