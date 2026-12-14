#!/usr/bin/env bash
# CI/本地共用: 运行 Python 门禁单测 + Java 撤回与档案迁移回归测试。
# 必须在 ./build.sh 之后执行（依赖已编译的 build/app 与 build/stubs 或 build/libxposed/classes.jar）。
# 自动兜底 ANDROID_HOME / ANDROID_SDK_ROOT / Runner 默认 SDK 路径，防止空环境变量导致找不到 android.jar。
set -euo pipefail

WORKDIR="$(cd "${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}" && pwd)"
cd "$WORKDIR"

die() { echo "ERROR: $*" >&2; exit 1; }

# ── 1. Python PR 门禁单测 ─────────────────────────────────────────
if [[ -d tests/pr_gate ]]; then
  echo "== [1/2] Python PR gate unit tests =="
  python3 -m unittest discover -s tests/pr_gate -v
fi

# ── 2. JDK 与 Android SDK (android.jar) 探测 ─────────────────────
JDKHOME="${JAVA_HOME:-}"
if [[ -z "$JDKHOME" || ! -x "$JDKHOME/bin/javac" ]]; then
  for cand in \
    /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
    /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
    /opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home \
    /usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
    /usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home; do
    [[ -x "$cand/bin/javac" ]] && { JDKHOME="$cand"; break; }
  done
fi
if [[ -z "$JDKHOME" || ! -x "$JDKHOME/bin/javac" ]]; then
  if [[ -x /usr/libexec/java_home ]]; then
    JDKHOME="$(/usr/libexec/java_home 2>/dev/null || true)"
  fi
fi
if [[ -n "$JDKHOME" && -x "$JDKHOME/bin/javac" ]]; then
  JAVAC="$JDKHOME/bin/javac"
  JAVA="$JDKHOME/bin/java"
else
  command -v javac >/dev/null || die "javac not found"
  command -v java >/dev/null || die "java not found"
  JAVAC="$(command -v javac)"
  JAVA="$(command -v java)"
fi

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK" || ! -d "$SDK" ]]; then
  for cand in /usr/local/lib/android/sdk "$HOME/Android/Sdk" "$HOME/Library/Android/sdk" /opt/android-sdk; do
    [[ -d "$cand" ]] && { SDK="$cand"; break; }
  done
fi
ANDROID_JAR="${ANDROID_JAR:-}"
if [[ -z "$ANDROID_JAR" || ! -f "$ANDROID_JAR" ]]; then
  [[ -n "$SDK" && -d "$SDK" ]] || die "Android SDK not found (ANDROID_HOME/ANDROID_SDK_ROOT unset)"
  ANDROID_JAR="$(ls "$SDK"/platforms/*/android.jar 2>/dev/null | sort -V | tail -1)"
fi
[[ -n "$ANDROID_JAR" && -f "$ANDROID_JAR" ]] || die "android.jar not found under $SDK/platforms"
[[ -d build/app ]] || die "build/app not found; run ./build.sh first"

echo "== [2/2] Java recall & archive migration regression tests =="
echo "Using android.jar = $ANDROID_JAR"

rm -rf build/recall-tests
mkdir -p build/recall-tests

if [[ -d tests/recall/stubs ]]; then
  find tests/recall/stubs -name '*.java' | sort > build/recall-stubs.list
  if [[ -s build/recall-stubs.list ]]; then
    "$JAVAC" -encoding UTF-8 -source 8 -target 8 -d build/recall-tests @build/recall-stubs.list
  fi
fi

CP="build/recall-tests:build/app"
[[ -d build/stubs ]] && CP="$CP:build/stubs"
[[ -f build/libxposed/classes.jar ]] && CP="$CP:build/libxposed/classes.jar"
CP="$CP:$ANDROID_JAR"

TEST_SOURCES=()
TEST_CLASSES=()
if [[ -f build/libxposed/classes.jar ]]; then
  CANDIDATE_TESTS=(ArchiveMigrationRegressionTest)
else
  CANDIDATE_TESTS=(RecallBehaviorTest RecallAuditRegressionTest ArchiveMigrationRegressionTest)
fi
for cls in "${CANDIDATE_TESTS[@]}"; do
  src="tests/recall/${cls}.java"
  if [[ -f "$src" ]]; then
    TEST_SOURCES+=("$src")
    TEST_CLASSES+=("com.chekayo.feishuantirecall.${cls}")
  fi
done

if [[ "${#TEST_SOURCES[@]}" -eq 0 ]]; then
  echo "No Java test sources found under tests/recall/; skipping."
  exit 0
fi

"$JAVAC" -encoding UTF-8 -source 8 -target 8 -cp "$CP" -d build/recall-tests "${TEST_SOURCES[@]}"

for fqcn in "${TEST_CLASSES[@]}"; do
  "$JAVA" -cp "$CP" "$fqcn"
done

# ── 3. 若已执行 ./build.sh all（存在 build/api102/app），直接针对真实 api-102.0.0.aar + Api102HookBackend 跑专项回归 ──
if [[ -d build/api102/app && -f build/api102/libxposed/classes.jar && -f tests/recall/Api102BackendRegressionTest.java ]]; then
  echo "== [3/3] Real libxposed API 102 backend regression tests =="
  rm -rf build/api102-tests
  mkdir -p build/api102-tests
  if [[ -d tests/recall/stubs ]]; then
    find tests/recall/stubs -name '*.java' ! -path '*/de/robv/*' | sort > build/api102-stubs.list
    if [[ -s build/api102-stubs.list ]]; then
      "$JAVAC" -encoding UTF-8 -source 8 -target 8 -d build/api102-tests @build/api102-stubs.list
    fi
  fi
  API102_CP="build/api102-tests:build/api102/app:build/api102/stubs:build/api102/libxposed/classes.jar:$ANDROID_JAR"
  "$JAVAC" -encoding UTF-8 -source 8 -target 8 -cp "$API102_CP" -d build/api102-tests tests/recall/Api102BackendRegressionTest.java
  "$JAVA" -cp "$API102_CP" com.chekayo.feishuantirecall.Api102BackendRegressionTest
fi
