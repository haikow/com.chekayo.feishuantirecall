#!/usr/bin/env python3
"""Unified single-source version bumper for FeishuKit (local CLI & GitHub Actions Web UI).

Updates all 5 version locations atomically from a single source of truth:
  1. app/src/main/AndroidManifest.xml        (legacy vc, vn)
  2. app/src/main/.../AntiRecall.java        (MODULE_VERSION, MODULE_VERSION_CODE)
  3. app/src/main/.../ModuleBuild.java       (VERSION, VERSION_CODE, BUILD)
  4. version.json                            (legacy vc, vn, changelog, release URL)
  5. version-api102.json                     (1000+vc, vn-api102, changelog, release URL)
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import subprocess
import sys

REPO_SLUG = "haikow/com.chekayo.feishuantirecall"
DEFAULT_CHANNEL = "https://t.me/fucklark"
SEMVER_RE = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")
TAG_RE = re.compile(r"^(\d+)-(\d+\.\d+\.\d+)(-api102)?$")


def read_current_manifest_version(root: pathlib.Path) -> tuple[int, str]:
    mf = (root / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
    m_vc = re.search(r'android:versionCode="(\d+)"', mf)
    m_vn = re.search(r'android:versionName="([^"]+)"', mf)
    if not m_vc or not m_vn:
        raise RuntimeError("无法从 app/src/main/AndroidManifest.xml 解析当前版本号")
    vn = m_vn.group(1).strip()
    if vn.endswith("-api102"):
        vn = vn[: -len("-api102")]
    return int(m_vc.group(1)), vn


def scan_git_tags(root: pathlib.Path) -> tuple[int, str, set[str], set[str]]:
    """Return (max_base_vc, latest_stable_tag, existing_tags, existing_base_vns)."""
    res = subprocess.run(
        ["git", "-C", str(root), "tag", "-l"],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    max_base_vc = 0
    latest_stable_vc = 0
    latest_stable_tag = ""
    existing_tags: set[str] = set()
    existing_vns: set[str] = set()
    if res.returncode == 0:
        for raw in res.stdout.splitlines():
            t = raw.strip()
            if not t:
                continue
            existing_tags.add(t)
            m = TAG_RE.match(t)
            if not m:
                continue
            vc = int(m.group(1))
            vn = m.group(2)
            is_api102 = bool(m.group(3))
            base_vc = vc - 1000 if (is_api102 or vc >= 1000) else vc
            existing_vns.add(vn)
            if base_vc > max_base_vc:
                max_base_vc = base_vc
            if not is_api102 and base_vc > latest_stable_vc:
                latest_stable_vc = base_vc
                latest_stable_tag = t
    return max_base_vc, latest_stable_tag, existing_tags, existing_vns


def compute_next_version_name(cur_vn: str, requested_vn: str) -> str:
    req = requested_vn.strip()
    if req.startswith(("v", "V")):
        req = req[1:].strip()
    if req.endswith("-api102"):
        raise ValueError(f"请填写主版本号（如 { req[:-7] }），脚本会自动派生 -api102 版本")
    if not req:
        m = SEMVER_RE.match(cur_vn)
        if not m:
            raise ValueError(f"当前版本号 {cur_vn!r} 非标准 X.Y.Z，请显式传入新版本号")
        return f"{int(m.group(1))}.{int(m.group(2))}.{int(m.group(3)) + 1}"
    if not SEMVER_RE.match(req):
        raise ValueError(f"新版本号格式无效: {req!r}（必须为三段数字 X.Y.Z，例如 1.8.20）")
    return req


def normalize_changelog(
    root: pathlib.Path,
    raw_changelog: str,
    prev_tag: str,
    allow_empty_fallback: bool,
) -> str:
    text = raw_changelog.replace("\\n", "\n").strip()
    items: list[str] = []
    if text:
        # 支持网页单行输入框使用 ｜ 或 | 或多段 " · " 分隔多条更新说明
        for line in re.split(r"\r?\n|\s*[｜|]\s*|\s+(?=·\s)", text):
            cleaned = line.strip().lstrip("·•- ").strip()
            if cleaned:
                items.append(f"· {cleaned}")
    else:
        rev_range = f"{prev_tag}..HEAD" if prev_tag else "HEAD~5..HEAD"
        res = subprocess.run(
            ["git", "-C", str(root), "log", rev_range, "--no-merges", "--encoding=UTF-8", "--pretty=format:%s"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
        if res.returncode == 0:
            for subj in res.stdout.splitlines():
                s = subj.strip()
                if not s or s.startswith("chore(release):"):
                    continue
                items.append(f"· {s.lstrip('·•- ').strip()}")

    if not items:
        if allow_empty_fallback:
            items.append("· 例行维护与问题修复")
        else:
            raise ValueError(
                f"更新说明为空，且自上次发版标签 ({prev_tag or '无'}) 以来没有新提交记录；"
                "请填写更新说明或先合入新提交后再发版。"
            )
    return "\n".join(items)


def bump_all(
    root: pathlib.Path,
    requested_vn: str = "",
    raw_changelog: str = "",
    allow_empty_fallback: bool = False,
) -> dict[str, object]:
    cur_vc, cur_vn = read_current_manifest_version(root)
    max_tag_vc, prev_tag, existing_tags, existing_vns = scan_git_tags(root)

    new_vc = max(cur_vc, max_tag_vc) + 1
    api102_vc = 1000 + new_vc
    new_vn = compute_next_version_name(cur_vn, requested_vn)
    api102_vn = f"{new_vn}-api102"
    tag = f"{new_vc}-{new_vn}"

    if new_vn == cur_vn or new_vn in existing_vns or tag in existing_tags:
        raise ValueError(f"版本号 {new_vn} (或标签 {tag}) 已存在，请使用更新的版本号")
    if tuple(int(x) for x in new_vn.split(".")) <= tuple(int(x) for x in cur_vn.split(".")):
        raise ValueError(f"新版本号 {new_vn} 必须大于当前版本号 {cur_vn}")

    changelog = normalize_changelog(root, raw_changelog, prev_tag, allow_empty_fallback)
    summary = changelog.splitlines()[0].lstrip("· ").strip()
    release_url = f"https://github.com/{REPO_SLUG}/releases/tag/{tag}"

    # 1. AndroidManifest.xml
    mf_path = root / "app/src/main/AndroidManifest.xml"
    mf_text = mf_path.read_text(encoding="utf-8")
    mf_text, n1 = re.subn(r'android:versionCode="\d+"', f'android:versionCode="{new_vc}"', mf_text, count=1)
    mf_text, n2 = re.subn(r'android:versionName="[^"]+"', f'android:versionName="{new_vn}"', mf_text, count=1)
    if n1 != 1 or n2 != 1:
        raise RuntimeError("更新 AndroidManifest.xml 版本字段失败")
    mf_path.write_text(mf_text, encoding="utf-8")

    # 2. AntiRecall.java
    ar_path = root / "app/src/main/java/com/chekayo/feishuantirecall/AntiRecall.java"
    ar_text = ar_path.read_text(encoding="utf-8")
    ar_text, n1 = re.subn(r'MODULE_VERSION\s*=\s*"[^"]+"', f'MODULE_VERSION = "{new_vn}"', ar_text, count=1)
    ar_text, n2 = re.subn(r'MODULE_VERSION_CODE\s*=\s*\d+', f'MODULE_VERSION_CODE = {new_vc}', ar_text, count=1)
    if n1 != 1 or n2 != 1:
        raise RuntimeError("更新 AntiRecall.java 版本常量失败")
    ar_path.write_text(ar_text, encoding="utf-8")

    # 3. ModuleBuild.java
    mb_path = root / "app/src/main/java/com/chekayo/feishuantirecall/ModuleBuild.java"
    mb_text = mb_path.read_text(encoding="utf-8")
    mb_text, n1 = re.subn(r'VERSION\s*=\s*"[^"]+"', f'VERSION = "{new_vn}"', mb_text, count=1)
    mb_text, n2 = re.subn(r'VERSION_CODE\s*=\s*\d+', f'VERSION_CODE = {new_vc}', mb_text, count=1)
    mb_text, n3 = re.subn(r'BUILD\s*=\s*"[^"]+"', f'BUILD = "{new_vn}-release"', mb_text, count=1)
    if n1 != 1 or n2 != 1 or n3 != 1:
        raise RuntimeError("更新 ModuleBuild.java 版本常量失败")
    mb_path.write_text(mb_text, encoding="utf-8")

    # 4 & 5. version.json & version-api102.json
    def write_version_json(rel_path: str, code: int, name: str) -> None:
        p = root / rel_path
        old = json.loads(p.read_text(encoding="utf-8")) if p.exists() else {}
        channel = old.get("channel") or DEFAULT_CHANNEL
        data: dict[str, object] = {
            "versionCode": code,
            "versionName": name,
            "changelog": changelog,
            "channel": channel,
            "downloads": [release_url, channel],
            "download": release_url,
        }
        if old.get("notice"):
            data["notice"] = old["notice"]
        p.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    write_version_json("version.json", new_vc, new_vn)
    write_version_json("version-api102.json", api102_vc, api102_vn)

    return {
        "prev_vc": cur_vc,
        "prev_vn": cur_vn,
        "prev_tag": prev_tag,
        "vc": new_vc,
        "api102_vc": api102_vc,
        "vn": new_vn,
        "base_vn": new_vn,
        "api102_vn": api102_vn,
        "tag": tag,
        "line": "legacy",
        "ver_file": "version.json",
        "summary": summary,
        "changelog": changelog,
    }


def main() -> int:
    ap = argparse.ArgumentParser(description="Bump FeishuKit dual-variant version files atomically.")
    ap.add_argument("--root", default=".", help="Repository root directory")
    ap.add_argument("--version", default="", help="Target versionName (X.Y.Z); empty = auto patch +1")
    ap.add_argument("--changelog", default="", help="Changelog text; empty = auto-summarize git commits")
    ap.add_argument("--allow-empty-changelog", action="store_true", help="Fallback to generic line if no commits")
    ap.add_argument("--github-output", default="", help="Optional path to append GITHUB_OUTPUT key=value pairs")
    args = ap.parse_args()

    try:
        meta = bump_all(
            pathlib.Path(args.root).resolve(),
            requested_vn=args.version,
            raw_changelog=args.changelog,
            allow_empty_fallback=args.allow_empty_changelog,
        )
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    if args.github_output:
        with open(args.github_output, "a", encoding="utf-8") as out:
            for k in ("tag", "vc", "api102_vc", "vn", "base_vn", "api102_vn", "line", "ver_file", "summary"):
                val = str(meta[k]).replace("\r", " ").replace("\n", " ")
                out.write(f"{k}={val}\n")

    print(
        f"BUMP_OK: {meta['prev_vn']} (vc={meta['prev_vc']}) -> "
        f"{meta['vn']} (vc={meta['vc']} / api102={meta['api102_vc']}, tag={meta['tag']})"
    )
    print(meta["changelog"])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
