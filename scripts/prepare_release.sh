#!/usr/bin/env bash
# 维护者本地一键发版准备脚本（与云端 Actions 网页一键发版共用 scripts/bump_version_files.py）
#
# 用法:
#   scripts/prepare_release.sh [新版本号, 留空自动末位+1] ["更新说明(留空自动汇总提交)"] [--push]
#   示例:
#     scripts/prepare_release.sh --push
#     scripts/prepare_release.sh 1.8.20 "· 更新点1\n· 更新点2" --push
set -euo pipefail

NEW_VN=""
CHANGELOG=""
DO_PUSH=""

for arg in "$@"; do
  if [[ "$arg" == "--push" ]]; then
    DO_PUSH="--push"
  elif [[ -z "$NEW_VN" && "$arg" =~ ^v?[0-9]+\.[0-9]+\.[0-9]+(-api102)?$ ]]; then
    NEW_VN="$arg"
  elif [[ -z "$CHANGELOG" ]]; then
    CHANGELOG="$arg"
  else
    echo "ERROR: 未知或重复参数: $arg" >&2
    echo "用法: $0 [新版本号, 如 1.8.20] [\"更新说明\"] [--push]" >&2
    exit 1
  fi
done

PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJ"

if [[ -n "$(git status --porcelain)" ]]; then
  echo "ERROR: 当前工作区有未提交改动，请先 commit 或 stash 后再执行发版准备。" >&2
  exit 1
fi

META_FILE="$(mktemp)"
trap 'rm -f "$META_FILE"' EXIT

echo "== [1/4] 自动递增并同步 5 处版本清单 =="
python3 scripts/bump_version_files.py \
  --root "$PROJ" \
  --version "$NEW_VN" \
  --changelog "$CHANGELOG" \
  --github-output "$META_FILE"

TAG="$(grep '^tag=' "$META_FILE" | cut -d= -f2-)"
FINAL_VN="$(grep '^vn=' "$META_FILE" | cut -d= -f2-)"
FINAL_VC="$(grep '^vc=' "$META_FILE" | cut -d= -f2-)"
API102_VC="$(grep '^api102_vc=' "$META_FILE" | cut -d= -f2-)"

echo "== [2/4] 同源双包编译 + DEX 纯净度静态验证 + 全量单元测试 =="
./build.sh all
bash scripts/ci/verify_dual_apks.sh feishu-antirecall.apk feishu-antirecall-api102.apk
bash scripts/ci/run_unit_tests.sh
rm -rf build debug.keystore feishu-antirecall*.apk*

echo "== [3/4] 提交版本变更并创建标签 ${TAG} =="
git add app/src/main/AndroidManifest.xml \
        app/src/main/java/com/chekayo/feishuantirecall/AntiRecall.java \
        app/src/main/java/com/chekayo/feishuantirecall/ModuleBuild.java \
        version.json version-api102.json
git commit -m "chore(release): v${FINAL_VN} (vc ${FINAL_VC} / api102 ${API102_VC})"
git tag "$TAG"

if [[ "$DO_PUSH" == "--push" ]]; then
  echo "== [4/4] 推送主分支与标签 ${TAG}，触发 GitHub + 插件市场 + Telegram 三端发布 =="
  git push origin HEAD
  git push origin "$TAG"
else
  echo "== [4/4] 已在本地准备好 commit 与标签 ${TAG}（未推送） =="
  echo "确认无误后推送即可触发三端自动发布："
  echo "  git push origin HEAD && git push origin ${TAG}"
fi
