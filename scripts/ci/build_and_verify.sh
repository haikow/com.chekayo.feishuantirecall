#!/usr/bin/env bash
# CI/本地共用: 在指定工作树里构建指定变体（或同源双变体）并校验签名证书指纹。
# 用法:
#   build_and_verify.sh <工作目录> <期望证书SHA256> <输出legacy_apk路径> [输出api102_apk路径]
#   或单变体兼容模式:
#   FLAVOR=api102 build_and_verify.sh <工作目录> <期望证书SHA256> <输出api102_apk路径>
set -euo pipefail
WORKDIR="$(cd "$1" && pwd)"
EXPECT_SIG="$2"
OUT_PRIMARY="$3"
OUT_SECONDARY="${4:-}"
REQ_FLAVOR="${FLAVOR:-}"

cd "$WORKDIR"
if [ -z "${KEYSTORE:-}" ]; then
  if [ -f debug.keystore ]; then export KEYSTORE="$WORKDIR/debug.keystore"; fi
fi

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
BT="$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"
APKSIGNER="${BT%/}/apksigner"

verify_and_copy() {
  local src_apk="$1" dst_apk="$2" label="$3"
  [ -s "$src_apk" ] || { echo "MISSING_APK $src_apk ($label)"; exit 1; }
  local cert
  cert="$("$APKSIGNER" verify --print-certs "$src_apk" 2>/dev/null | grep -oE '[0-9a-f]{64}' | head -1)"
  if [ "$cert" != "$EXPECT_SIG" ]; then
    echo "SIGNATURE_MISMATCH [$label] got=$cert want=$EXPECT_SIG — 私钥或代码异常, 拒绝发布"
    exit 2
  fi
  echo "SIGNATURE_OK [$label] $cert -> $dst_apk"
  mkdir -p "$(dirname "$dst_apk")"
  cp "$src_apk" "$dst_apk"
}

if [ -n "$OUT_SECONDARY" ]; then
  ./build.sh all >/tmp/ci_build.log 2>&1 || { tail -50 /tmp/ci_build.log; echo "BUILD_FAILED (all)"; exit 1; }
  tail -12 /tmp/ci_build.log
  verify_and_copy "feishu-antirecall.apk" "$OUT_PRIMARY" "legacy"
  verify_and_copy "feishu-antirecall-api102.apk" "$OUT_SECONDARY" "api102"
elif [ "$REQ_FLAVOR" = "api102" ]; then
  ./build.sh api102 >/tmp/ci_build.log 2>&1 || { tail -50 /tmp/ci_build.log; echo "BUILD_FAILED (api102)"; exit 1; }
  tail -8 /tmp/ci_build.log
  verify_and_copy "feishu-antirecall-api102.apk" "$OUT_PRIMARY" "api102"
else
  ./build.sh legacy >/tmp/ci_build.log 2>&1 || { tail -50 /tmp/ci_build.log; echo "BUILD_FAILED (legacy)"; exit 1; }
  tail -8 /tmp/ci_build.log
  verify_and_copy "feishu-antirecall.apk" "$OUT_PRIMARY" "legacy"
fi
