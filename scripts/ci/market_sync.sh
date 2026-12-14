#!/usr/bin/env bash
# CI/本地共用: Xposed-Modules-Repo 市场仓库同步——README 变更日志插段 + 稳定版 Release(单legacy包) + api102 prerelease(单api102包)。
# 用法: market_sync.sh <tag> <vn> <legacy.apk|-> <api102.apk|-> <release_notes.md> <changelog首行摘要>
#   环境变量: GH_TOKEN 必须是能写 Xposed-Modules-Repo/com.chekayo.feishuantirecall 的 PAT (CI: MARKET_PAT)
# 市场仓库铁律: 任何 Release 绝不多包(更新器行为不可控)——稳定版与 api102 预览版必须使用各自独立的 tag！
set -euo pipefail
TAG="$1"; VN="$2"; LEGACY="$3"; API102="$4"; NOTES="$5"; SUMMARY="$6"
MARKET="Xposed-Modules-Repo/com.chekayo.feishuantirecall"
BASE_VC="${TAG%%-*}"
BASE_VN="${VN%-api102}"
gh_retry() { for i in 1 2 3 4 5; do out=$(gh api "$@" 2>/dev/null) && { echo "$out"; return 0; }; sleep $((i*2)); done; echo "GH_FAILED" >&2; return 1; }

# 1. README 变更日志插段（若该版本已存在则幂等跳过）
gh_retry "repos/$MARKET/contents/README.md" > /tmp/market_readme.json
rc=0
python3 - "$BASE_VN" "$SUMMARY" <<'PY' > /tmp/market_put.json || rc=$?
import base64, json, sys
vn, summary = sys.argv[1], sys.argv[2]
meta = json.load(open('/tmp/market_readme.json'))
text = base64.b64decode(meta['content']).decode('utf-8')
marker = "## 更新日志\n\n"
if f"### v{vn}\n" in text:
    sys.exit(10)
assert marker in text, 'missing changelog marker'
entry = f"### v{vn}\n\n- {summary}\n\n"
text = text.replace(marker, marker + entry, 1)
json.dump({'message': f'docs: 变更日志 v{vn}',
           'content': base64.b64encode(text.encode('utf-8')).decode('ascii'),
           'sha': meta['sha']}, open('/tmp/market_put.json', 'w', encoding='utf-8'))
PY
if [ "$rc" -eq 0 ]; then
  gh_retry -X PUT "repos/$MARKET/contents/README.md" --input /tmp/market_put.json >/dev/null && echo "market README updated"
elif [ "$rc" -eq 10 ]; then
  echo "market README already contains v${BASE_VN}, skipping README edit"
else
  echo "market README update script failed (rc=$rc)" >&2
  exit "$rc"
fi

# 2. 稳定版 Release(单 legacy 包，tag = <vc>-<vn>)
if [ "$LEGACY" != "-" ] && [ -f "$LEGACY" ]; then
  LEGACY_TAG="${BASE_VC}-${BASE_VN}"
  gh release create "$LEGACY_TAG" -R "$MARKET" \
    -t "v${BASE_VN} · ${SUMMARY}（legacy 稳定版；api102 见预览版）" \
    -F "$NOTES" 2>/dev/null || echo "stable release $LEGACY_TAG exists"
  for i in 1 2 3 4 5; do
    gh release upload "$LEGACY_TAG" -R "$MARKET" --clobber "$LEGACY" 2>/dev/null && { echo "market stable uploaded ($LEGACY_TAG)"; break; }
    sleep $((i*2))
  done
fi

# 3. api102 独立 prerelease(单 api102 包，tag = <1000+vc>-<vn>-api102，绝不与稳定版混挂同一 tag)
if [ "$API102" != "-" ] && [ -f "$API102" ]; then
  if [[ "$TAG" == *-api102 ]]; then
    API102_TAG="$TAG"
  else
    API102_TAG="$((1000 + BASE_VC))-${BASE_VN}-api102"
  fi
  gh release create "$API102_TAG" -R "$MARKET" \
    -t "v${BASE_VN}-api102 · 预览版（仅 libxposed API 102 新框架）" \
    -F "$NOTES" --prerelease 2>/dev/null || echo "prerelease $API102_TAG exists"
  for i in 1 2 3 4 5; do
    gh release upload "$API102_TAG" -R "$MARKET" --clobber "$API102" 2>/dev/null && { echo "market prerelease uploaded ($API102_TAG)"; break; }
    sleep $((i*2))
  done
fi
