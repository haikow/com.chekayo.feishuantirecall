#!/usr/bin/env bash
# FeishuKit Xposed 模块同源双变体构建脚本（Linux / macOS）
# 用法：
#   ./build.sh [legacy|api102|all]   （默认 legacy；all 仅编译一次 native .so 并同时产出双包）
# 产物：
#   legacy -> feishu-antirecall.apk
#   api102 -> feishu-antirecall-api102.apk
#
# 可选覆盖环境变量：
#   ANDROID_HOME / ANDROID_SDK_ROOT  Android SDK 根目录
#   ANDROID_NDK_HOME / NDK_HOME      Android NDK 根目录
#   JAVA_HOME                        JDK 11+ 根目录
#   ANDROID_JAR                      android.jar 路径
#   KEYSTORE / KEYSTORE_PASS / KEY_ALIAS / KEY_PASS
set -euo pipefail

FLAVOR="${1:-legacy}"
case "$FLAVOR" in
  legacy|api102|all) ;;
  *) echo "Usage: $0 [legacy|api102|all]" >&2; exit 1 ;;
esac

PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BUILD="$PROJ/build"

die() { echo "ERROR: $*" >&2; exit 1; }
file_size() { wc -c < "$1" | tr -d ' '; }
kb_size() { awk -v b="$(file_size "$1")" 'BEGIN { printf "%.1f", b / 1024 }' </dev/null; }

# ── 1. JDK（需要 11+，d8/apksigner 要求；兼容 macOS Homebrew / java_home） ──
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
if [[ -z "$JDKHOME" || ! -x "$JDKHOME/bin/javac" ]]; then
  command -v javac >/dev/null || die "JDK not found. Install JDK 11+ and set JAVA_HOME."
  JDKHOME="$(dirname "$(dirname "$(python3 -c 'import os,sys;print(os.path.realpath(sys.argv[1]))' "$(command -v javac)")")")"
fi
export JAVA_HOME="$JDKHOME"
JAVAC="$JDKHOME/bin/javac"
JAR="$JDKHOME/bin/jar"
KEYTOOL="$JDKHOME/bin/keytool"
echo "JDK = $JDKHOME ($("$JAVAC" -version 2>&1))"

# ── 2. Android SDK ────────────────────────────────────────────────
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK" || ! -d "$SDK" ]]; then
  for c in "$HOME/Android/Sdk" "$HOME/Library/Android/sdk" /opt/android-sdk; do
    [[ -d "$c" ]] && { SDK="$c"; break; }
  done
fi
[[ -n "$SDK" && -d "$SDK" ]] || die "Android SDK not found. Set ANDROID_HOME."
echo "SDK = $SDK"

# ── 3. Build-Tools（d8 / aapt2 / zipalign / apksigner） ───────────
BT="$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"
[[ -n "$BT" && -x "${BT}aapt2" ]] || die "build-tools not found under $SDK/build-tools"
BT="${BT%/}"
D8="$BT/d8"; AAPT2="$BT/aapt2"; ZIPALIGN="$BT/zipalign"; APKSIGNER="$BT/apksigner"
for t in "$D8" "$AAPT2" "$ZIPALIGN" "$APKSIGNER"; do
  [[ -x "$t" ]] || die "Required tool not found: $t"
done
echo "Build-Tools = $BT"

# ── 4. android.jar ────────────────────────────────────────────────
ANDROID_JAR="${ANDROID_JAR:-}"
if [[ -z "$ANDROID_JAR" || ! -f "$ANDROID_JAR" ]]; then
  ANDROID_JAR="$(ls "$SDK"/platforms/*/android.jar 2>/dev/null | sort -V | tail -1)"
fi
[[ -n "$ANDROID_JAR" && -f "$ANDROID_JAR" ]] || die "android.jar not found. Install an SDK platform."
echo "android.jar = $ANDROID_JAR"

# ── 5. NDK ────────────────────────────────────────────────────────
NDK="${ANDROID_NDK_HOME:-${NDK_HOME:-}}"
if [[ -z "$NDK" || ! -d "$NDK" ]]; then
  NDK="$(ls -d "$SDK"/ndk/*/ 2>/dev/null | sort -V | tail -1)"
  NDK="${NDK%/}"
fi
[[ -n "$NDK" && -d "$NDK" ]] || die "Android NDK not found. Set ANDROID_NDK_HOME."
HOSTOS="$(uname | tr '[:upper:]' '[:lower:]')"
CLANGPP=""
for tag in "${HOSTOS}-arm64" "${HOSTOS}-aarch64" "${HOSTOS}-x86_64"; do
  cand="$NDK/toolchains/llvm/prebuilt/$tag/bin/clang++"
  [[ -x "$cand" ]] && { CLANGPP="$cand"; break; }
done
[[ -n "$CLANGPP" ]] || die "clang++ not found under $NDK/toolchains/llvm/prebuilt"
echo "NDK = $NDK"
echo "clang++ = $CLANGPP"

# ── 6. Keystore ───────────────────────────────────────────────────
KS="${KEYSTORE:-}"
KS_PASS="${KEYSTORE_PASS:-android}"
KS_ALIAS="${KEY_ALIAS:-androiddebugkey}"
K_PASS="${KEY_PASS:-$KS_PASS}"
if [[ -z "$KS" || ! -f "$KS" ]]; then
  KS="$PROJ/debug.keystore"
  if [[ ! -f "$KS" ]]; then
    echo "Generating debug keystore at $KS ..."
    "$KEYTOOL" -genkeypair -v -keystore "$KS" -storepass "$KS_PASS" \
      -alias "$KS_ALIAS" -keypass "$K_PASS" -keyalg RSA -keysize 2048 \
      -validity 10000 -dname 'CN=Debug,O=Debug,C=US' >/dev/null 2>&1 || die "keytool failed"
  fi
fi
echo "Keystore = $KS (alias=$KS_ALIAS)"

# ── 7. 单一版本源解析（基准自 app/src/main/AndroidManifest.xml） ──
BASE_MF="$PROJ/app/src/main/AndroidManifest.xml"
BASE_VC="$(grep -oE 'android:versionCode="[0-9]+"' "$BASE_MF" | head -1 | grep -oE '[0-9]+')"
BASE_VN="$(grep -oE 'android:versionName="[^"]+"' "$BASE_MF" | head -1 | cut -d'"' -f2)"
BASE_VN="${BASE_VN%-api102}"
[[ -n "$BASE_VC" && -n "$BASE_VN" ]] || die "Failed to parse versionCode/versionName from $BASE_MF"

# ── 构建开始：Native .so 仅编译一次，双变体共享 ───────────────────
rm -rf "$BUILD"
mkdir -p "$BUILD/native"

echo; echo "== 0. NDK compile libantirecall.so (arm64-v8a, shared by all flavors) =="
NJNI="$PROJ/native/jni"
"$CLANGPP" --target=aarch64-linux-android24 -fPIC -shared -O2 -fvisibility=hidden \
  -fno-rtti -fno-exceptions -mno-outline-atomics -static-libstdc++ \
  -Wl,-z,now -Wl,-z,relro -Wl,-z,noexecstack -Wl,--no-undefined \
  -Wl,--pack-dyn-relocs=none -Wl,--hash-style=both \
  -o "$BUILD/native/libantirecall.so" "$NJNI/antirecall.cpp" "$NJNI/resign.cpp" "$NJNI/And64InlineHook.cpp" \
  -llog -ldl -lm
cp "$BUILD/native/libantirecall.so" "$BUILD/libantirecall.so"
echo "libantirecall.so = $(kb_size "$BUILD/native/libantirecall.so")KB"

write_module_build() {
  local gen_dir="$1" vn="$2" vc="$3"
  local pkg_dir="$gen_dir/com/chekayo/feishuantirecall"
  mkdir -p "$pkg_dir"
  cat > "$pkg_dir/ModuleBuild.java" <<EOF
package com.chekayo.feishuantirecall;

final class ModuleBuild {
    static final String VERSION = "${vn}";
    static final int VERSION_CODE = ${vc};
    static final String BUILD = "${vn}-release";
    private ModuleBuild() {}
}
EOF
}

build_legacy() {
  local fdir="$BUILD/legacy"
  local out_apk="$PROJ/feishu-antirecall.apk"
  local vc="$BASE_VC"
  local vn="$BASE_VN"
  mkdir -p "$fdir/stubs" "$fdir/app" "$fdir/gen" "$fdir/res" "$fdir/stage/lib/arm64-v8a"

  echo; echo "== [legacy] 1. javac stubs (API 82 + LambdaMetafactory, v${vn} vc=${vc}) =="
  find "$PROJ/stubs" -name '*.java' > "$fdir/stub.list"
  "$JAVAC" --release 8 -d "$fdir/stubs" @"$fdir/stub.list"

  echo "== [legacy] 2. javac module (src/main + src/legacy) =="
  write_module_build "$fdir/gen" "$vn" "$vc"
  find "$PROJ/app/src/main/java" -name '*.java' ! -name 'ModuleBuild.java' > "$fdir/src.list"
  find "$PROJ/app/src/legacy/java" -name '*.java' >> "$fdir/src.list"
  find "$fdir/gen" -name '*.java' >> "$fdir/src.list"
  "$JAVAC" -g -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
    -cp "$fdir/stubs" -d "$fdir/app" @"$fdir/src.list"

  echo "== [legacy] 3. d8 -> classes.dex (min-api 24, no desugar) =="
  find "$fdir/app" -name '*.class' > "$fdir/cls.list"
  "$D8" --min-api 24 --no-desugaring --output "$fdir" @"$fdir/cls.list"

  echo "== [legacy] 4. aapt2 compile + link =="
  cp -R "$PROJ/app/src/main/res/." "$fdir/res/"
  cp -R "$PROJ/app/src/legacy/res/." "$fdir/res/"
  "$AAPT2" compile --dir "$fdir/res" -o "$fdir/res.zip"
  "$AAPT2" link -o "$fdir/app-unsigned.apk" -I "$ANDROID_JAR" \
    --manifest "$PROJ/app/src/main/AndroidManifest.xml" \
    -A "$PROJ/app/src/main/assets" \
    -A "$PROJ/app/src/legacy/assets" \
    --min-sdk-version 24 --target-sdk-version 34 \
    "$fdir/res.zip"

  echo "== [legacy] 5. package classes.dex + libantirecall.so + sign =="
  cp "$fdir/classes.dex" "$fdir/stage/classes.dex"
  cp "$BUILD/native/libantirecall.so" "$fdir/stage/lib/arm64-v8a/libantirecall.so"
  ( cd "$fdir/stage" && zip -q -X "$fdir/app-unsigned.apk" classes.dex lib/arm64-v8a/libantirecall.so )
  "$ZIPALIGN" -p -f 4 "$fdir/app-unsigned.apk" "$fdir/app-aligned.apk"
  "$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$KS_PASS" \
    --ks-key-alias "$KS_ALIAS" --key-pass "pass:$K_PASS" \
    --out "$out_apk" "$fdir/app-aligned.apk"
  "$APKSIGNER" verify --print-certs "$out_apk" 2>&1 | head -3
  echo "APK [legacy] = $out_apk  size=$(kb_size "$out_apk")KB"

  # 同步 build/stubs 与 build/app 供单元测试脚本直接复用
  rm -rf "$BUILD/stubs" "$BUILD/app"
  cp -R "$fdir/stubs" "$BUILD/stubs"
  cp -R "$fdir/app" "$BUILD/app"
}

build_api102() {
  local fdir="$BUILD/api102"
  local out_apk="$PROJ/feishu-antirecall-api102.apk"
  local vc="$((1000 + BASE_VC))"
  local vn="${BASE_VN}-api102"
  local xapi_aar="$PROJ/third_party/libxposed/api-102.0.0.aar"
  [[ -f "$xapi_aar" ]] || die "libxposed API AAR not found: $xapi_aar"
  mkdir -p "$fdir/stubs" "$fdir/libxposed" "$fdir/app" "$fdir/gen" "$fdir/stage/lib/arm64-v8a" "$fdir/stage/META-INF/xposed"

  echo; echo "== [api102] 1. extract libxposed api-102.0.0 + compile LambdaMetafactory stub (v${vn} vc=${vc}) =="
  ( cd "$fdir/libxposed" && "$JAR" -xf "$xapi_aar" classes.jar )
  [[ -f "$fdir/libxposed/classes.jar" ]] || die "failed to extract classes.jar from $xapi_aar"
  # 刻意不把 stubs/de/robv 放入 api102 编译类路径，由编译器硬性保证零 legacy Xposed 引用
  "$JAVAC" --release 8 -d "$fdir/stubs" "$PROJ/stubs/java/lang/invoke/LambdaMetafactory.java"

  echo "== [api102] 2. javac module (src/main + src/api102) =="
  write_module_build "$fdir/gen" "$vn" "$vc"
  find "$PROJ/app/src/main/java" -name '*.java' ! -name 'ModuleBuild.java' > "$fdir/src.list"
  find "$PROJ/app/src/api102/java" -name '*.java' >> "$fdir/src.list"
  find "$fdir/gen" -name '*.java' >> "$fdir/src.list"
  "$JAVAC" -g -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
    -cp "$fdir/stubs:$fdir/libxposed/classes.jar" -d "$fdir/app" @"$fdir/src.list"

  echo "== [api102] 3. d8 -> classes.dex (min-api 29, libxposed classes.jar excluded from DEX) =="
  find "$fdir/app" -name '*.class' > "$fdir/cls.list"
  "$D8" --min-api 29 --output "$fdir" @"$fdir/cls.list"

  echo "== [api102] 4. aapt2 compile + link =="
  sed -e "s/__API102_VC__/${vc}/g" -e "s/__API102_VN__/${vn}/g" \
    "$PROJ/app/src/api102/AndroidManifest.xml" > "$fdir/AndroidManifest.xml"
  "$AAPT2" compile --dir "$PROJ/app/src/main/res" -o "$fdir/res.zip"
  "$AAPT2" link -o "$fdir/app-unsigned.apk" -I "$ANDROID_JAR" \
    --manifest "$fdir/AndroidManifest.xml" \
    -A "$PROJ/app/src/main/assets" \
    --min-sdk-version 29 --target-sdk-version 34 \
    "$fdir/res.zip"

  echo "== [api102] 5. package classes.dex + libantirecall.so + META-INF/xposed + sign =="
  cp "$fdir/classes.dex" "$fdir/stage/classes.dex"
  cp "$BUILD/native/libantirecall.so" "$fdir/stage/lib/arm64-v8a/libantirecall.so"
  cp "$PROJ/app/src/api102/resources/META-INF/xposed/java_init.list" "$fdir/stage/META-INF/xposed/java_init.list"
  cp "$PROJ/app/src/api102/resources/META-INF/xposed/scope.list" "$fdir/stage/META-INF/xposed/scope.list"
  sed -e "s/__API102_VC__/${vc}/g" -e "s/__API102_VN__/${vn}/g" \
    "$PROJ/app/src/api102/resources/META-INF/xposed/module.prop" > "$fdir/stage/META-INF/xposed/module.prop"
  ( cd "$fdir/stage" && zip -q -X "$fdir/app-unsigned.apk" \
      classes.dex lib/arm64-v8a/libantirecall.so \
      META-INF/xposed/java_init.list META-INF/xposed/module.prop META-INF/xposed/scope.list )
  "$ZIPALIGN" -p -f 4 "$fdir/app-unsigned.apk" "$fdir/app-aligned.apk"
  "$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$KS_PASS" \
    --ks-key-alias "$KS_ALIAS" --key-pass "pass:$K_PASS" \
    --out "$out_apk" "$fdir/app-aligned.apk"
  "$APKSIGNER" verify --print-certs "$out_apk" 2>&1 | head -3
  echo "APK [api102] = $out_apk  size=$(kb_size "$out_apk")KB"

  if [[ ! -d "$BUILD/app" ]]; then
    cp -R "$fdir/stubs" "$BUILD/stubs"
    cp -R "$fdir/app" "$BUILD/app"
  fi
}

case "$FLAVOR" in
  legacy) build_legacy ;;
  api102) build_api102 ;;
  all)    build_legacy; build_api102 ;;
esac

echo; echo "== BUILD COMPLETE (flavor=$FLAVOR) =="
