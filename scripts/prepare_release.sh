#!/usr/bin/env bash
# 维护者一键发版准备脚本（单一版本源自动派生 legacy + api102 全部版本文件 + 双包编译校验 + 全量单测 + 打 tag）
#
# 用法:
#   scripts/prepare_release.sh <新版本号, 如 1.8.20> "<更新说明(多条用 \n 分隔)>" [--push]
#
# 动作:
#   1. 自动读取当前 versionCode 并 +1（api102 自动派生 1000 + vc 及 <vn>-api102）
#   2. 同步更新 AndroidManifest.xml、AntiRecall.java、ModuleBuild.java、version.json、version-api102.json
#   3. 执行 ./build.sh all + verify_dual_apks.sh + run_unit_tests.sh 确保双包零误差
#   4. 创建发版 commit 与 tag <vc>-<vn>（默认留在本地，传 --push 时才推送到 origin 触发三端自动发布）
set -euo pipefail

NEW_VN="${1:?用法: $0 <新版本号, 如 1.8.20> \"<更新说明>\" [--push]}"
CHANGELOG="${2:?请提供更新说明文本}"
DO_PUSH="${3:-}"

if [[ "$NEW_VN" == *-api102 ]]; then
  echo "ERROR: 请传入主版本号（如 1.8.20），脚本会自动派生 ${NEW_VN}" >&2
  exit 1
fi

PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$PROJ"

if [[ -n "$(git status --porcelain)" ]]; then
  echo "ERROR: 当前工作区有未提交改动，请先 commit 或 stash 后再执行发版准备。" >&2
  exit 1
fi

CUR_VC="$(grep -oE 'android:versionCode="[0-9]+"' app/src/main/AndroidManifest.xml | head -1 | grep -oE '[0-9]+')"
NEW_VC="$((CUR_VC + 1))"
API102_VC="$((1000 + NEW_VC))"
API102_VN="${NEW_VN}-api102"
TAG="${NEW_VC}-${NEW_VN}"

echo "== [1/4] 更新单一版本源及派生清单: v${NEW_VN} (legacy vc=${NEW_VC} / api102 vc=${API102_VC}) =="
python3 - "$NEW_VC" "$NEW_VN" "$API102_VC" "$API102_VN" "$TAG" "$CHANGELOG" <<'PY'
import json
import pathlib
import re
import sys

vc, vn, api_vc, api_vn, tag, raw_chg = sys.argv[1:7]
vc_int, api_vc_int = int(vc), int(api_vc)
chg = raw_chg.replace("\\n", "\n").strip()

# 1. app/src/main/AndroidManifest.xml
mf = pathlib.Path("app/src/main/AndroidManifest.xml")
mf_text = mf.read_text(encoding="utf-8")
mf_text = re.sub(r'android:versionCode="\d+"', f'android:versionCode="{vc}"', mf_text, count=1)
mf_text = re.sub(r'android:versionName="[^"]+"', f'android:versionName="{vn}"', mf_text, count=1)
mf.write_text(mf_text, encoding="utf-8")

# 2. AntiRecall.java
ar = pathlib.Path("app/src/main/java/com/chekayo/feishuantirecall/AntiRecall.java")
ar_text = ar.read_text(encoding="utf-8")
ar_text = re.sub(r'MODULE_VERSION\s*=\s*"[^"]+"', f'MODULE_VERSION = "{vn}"', ar_text, count=1)
ar_text = re.sub(r'MODULE_VERSION_CODE\s*=\s*\d+', f'MODULE_VERSION_CODE = {vc}', ar_text, count=1)
ar.write_text(ar_text, encoding="utf-8")

# 3. ModuleBuild.java
mb = pathlib.Path("app/src/main/java/com/chekayo/feishuantirecall/ModuleBuild.java")
mb_text = mb.read_text(encoding="utf-8")
mb_text = re.sub(r'VERSION\s*=\s*"[^"]+"', f'VERSION = "{vn}"', mb_text, count=1)
mb_text = re.sub(r'VERSION_CODE\s*=\s*\d+', f'VERSION_CODE = {vc}', mb_text, count=1)
mb_text = re.sub(r'BUILD\s*=\s*"[^"]+"', f'BUILD = "{vn}-release"', mb_text, count=1)
mb.write_text(mb_text, encoding="utf-8")

# 4. version.json & version-api102.json
def update_vjson(path_str, code, name, apk_name):
    p = pathlib.Path(path_str)
    data = json.loads(p.read_text(encoding="utf-8")) if p.exists() else {}
    data["versionCode"] = code
    data["versionName"] = name
    base_dl = f"https://github.com/haikow/com.chekayo.feishuantirecall/releases/download/{tag}/{apk_name}"
    data["download"] = f"https://gh-proxy.com/{base_dl}"
    data["downloads"] = [
        f"https://gh-proxy.com/{base_dl}",
        f"https://ghproxy.net/{base_dl}",
        base_dl,
    ]
    data["changelog"] = chg
    p.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

update_vjson("version.json", vc_int, vn, f"feishukit-{vn}-legacy.apk")
update_vjson("version-api102.json", api_vc_int, api_vn, f"feishukit-{vn}-api102.apk")
PY

echo "== [2/4] 同源双包编译 + DEX 纯净度静态验证 + 全量单元测试 =="
./build.sh all
bash scripts/ci/verify_dual_apks.sh feishu-antirecall.apk feishu-antirecall-api102.apk
bash scripts/ci/run_unit_tests.sh
rm -f feishu-antirecall.apk feishu-antirecall.apk.idsig feishu-antirecall-api102.apk feishu-antirecall-api102.apk.idsig

echo "== [3/4] 提交版本变更并创建标签 ${TAG} =="
git add app/src/main/AndroidManifest.xml \
        app/src/main/java/com/chekayo/feishuantirecall/AntiRecall.java \
        app/src/main/java/com/chekayo/feishuantirecall/ModuleBuild.java \
        version.json version-api102.json
git commit -m "chore(release): v${NEW_VN} (vc ${NEW_VC} / api102 ${API102_VC})"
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
