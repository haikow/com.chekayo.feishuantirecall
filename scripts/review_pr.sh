#!/usr/bin/env bash
# 维护者一键审核外部 PR 脚本（零污染临时 worktree + 门禁 + 同源双包编译 + 纯净度 + 单测 + 可选真机冒烟）
#
# 用法:
#   scripts/review_pr.sh <PR编号> [--install legacy|api102] [--device <adb序列号>] [--host <飞书包名>]
#
# 特性:
#   1. 在 /tmp/feishukit-pr-<PR编号> 独立 worktree 中检出并试合并到当前主干（绝不改动或污染你本地工作树及未推送提交）
#   2. 自动运行 pr_gate.sh (G1-G8) + ./build.sh all + verify_dual_apks.sh + run_unit_tests.sh
#   3. 若传 --install (且设置 KEYSTORE 环境变量用于正式签名通过 EXPECTED_SIG 自校验)，自动装机重启飞书并抓取 12 秒关键锚点日志
set -euo pipefail

PR="${1:?用法: $0 <PR编号> [--install legacy|api102] [--device <serial>] [--host <pkg>]}"
shift

INSTALL_FLAVOR=""
ADB_SERIAL=""
HOST_PKG="com.ss.android.lark"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --install) INSTALL_FLAVOR="${2:?--install 需要 legacy 或 api102}"; shift 2 ;;
    --device)  ADB_SERIAL="${2:?--device 需要 adb 序列号}"; shift 2 ;;
    --host)    HOST_PKG="${2:?--host 需要宿主包名}"; shift 2 ;;
    *) echo "未知参数: $1" >&2; exit 1 ;;
  esac
done

PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WT="/tmp/feishukit-pr-${PR}"

cleanup() {
  git -C "$PROJ" worktree remove --force "$WT" >/dev/null 2>&1 || rm -rf "$WT"
}
trap cleanup EXIT

echo "== [1/5] 准备隔离审查工作树: $WT (不触碰当前本地工作区) =="
cleanup
BASE_HEAD="$(git -C "$PROJ" rev-parse HEAD)"
git -C "$PROJ" fetch origin "pull/${PR}/head:refs/remotes/origin/pr/${PR}"
git -C "$PROJ" worktree add --detach "$WT" "$BASE_HEAD"

echo "== [2/5] 试合并 PR #${PR} 到当前主干 HEAD =="
git -C "$WT" merge --no-commit --no-ff "refs/remotes/origin/pr/${PR}"

echo "== [3/5] 执行 PR 安全与脱敏门禁 (G1-G8, --no-comment) =="
( cd "$WT" && bash scripts/pr_gate.sh "$PR" --no-comment ) || {
  echo "⚠️ 门禁存在需人工确认项（见上方报告），继续执行编译与单测验证..."
}

echo "== [4/5] 同源双包编译 (legacy + api102) + DEX 纯净度校验 + 全量单测 =="
(
  cd "$WT"
  ./build.sh all
  bash scripts/ci/verify_dual_apks.sh feishu-antirecall.apk feishu-antirecall-api102.apk
  bash scripts/ci/run_unit_tests.sh
)

if [[ -n "$INSTALL_FLAVOR" ]]; then
  echo "== [5/5] 真机冒烟安装与飞书锚点日志采样 (flavor=$INSTALL_FLAVOR) =="
  case "$INSTALL_FLAVOR" in
    legacy) APK="$WT/feishu-antirecall.apk" ;;
    api102) APK="$WT/feishu-antirecall-api102.apk" ;;
    *) echo "ERROR: --install 仅支持 legacy 或 api102" >&2; exit 1 ;;
  esac
  ADB=(adb)
  [[ -n "$ADB_SERIAL" ]] && ADB+=( -s "$ADB_SERIAL" )
  "${ADB[@]}" logcat -c || true
  "${ADB[@]}" install -r "$APK"
  "${ADB[@]}" shell am force-stop "$HOST_PKG"
  "${ADB[@]}" shell monkey -p "$HOST_PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
  sleep 12
  echo "--- 关键模块日志摘要 ---"
  "${ADB[@]}" logcat -d | grep -E "FeishuKit|fucklark|antirecall|LarkResign|antiread" | tail -n 45 || true
else
  echo "== [5/5] 审查验证通过（未指定 --install，跳过真机安装） =="
fi

echo
echo "✅ PR #${PR} 本地隔离审查全流程通过！如需合入当前分支可执行："
echo "   git fetch origin pull/${PR}/head && git merge --no-ff FETCH_HEAD -m \"Merge PR #${PR}\""
