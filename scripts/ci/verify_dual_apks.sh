#!/usr/bin/env bash
# 静态校验同源构建产出的双变体 APK 结构与 DEX 符号纯净度：
#   1. legacy APK: 必含 assets/xposed_init、lib/arm64-v8a/libantirecall.so；禁含 META-INF/xposed/*；
#      DEX 内禁含 io/github/libxposed 任何符号引用。
#   2. api102 APK: 必含 META-INF/xposed/{java_init.list,module.prop,scope.list}、lib/arm64-v8a/libantirecall.so；
#      禁含 assets/xposed_init；DEX 内禁含 de/robv/android/xposed 任何符号引用，且不得把 libxposed API 类打进 DEX。
set -euo pipefail

PROJ="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
LEGACY_APK="${1:-$PROJ/feishu-antirecall.apk}"
API102_APK="${2:-$PROJ/feishu-antirecall-api102.apk}"

python3 - "$LEGACY_APK" "$API102_APK" <<'PY'
import struct
import sys
import zipfile

legacy_path, api102_path = sys.argv[1], sys.argv[2]

def fail(msg):
    print(f"VERIFY_FAIL: {msg}", file=sys.stderr)
    sys.exit(1)

def parse_dex_strings_and_classdefs(dex_bytes):
    if dex_bytes[:4] != b"dex\n":
        fail("invalid DEX magic")
    string_ids_size, string_ids_off = struct.unpack_from("<II", dex_bytes, 56)
    type_ids_size, type_ids_off = struct.unpack_from("<II", dex_bytes, 64)
    class_defs_size, class_defs_off = struct.unpack_from("<II", dex_bytes, 96)

    strings = []
    for i in range(string_ids_size):
        (str_data_off,) = struct.unpack_from("<I", dex_bytes, string_ids_off + i * 4)
        pos = str_data_off
        # skip ULEB128 utf16_size
        while dex_bytes[pos] & 0x80:
            pos += 1
        pos += 1
        end = dex_bytes.index(0, pos)
        strings.append(dex_bytes[pos:end].decode("utf-8", errors="replace"))

    types = []
    for i in range(type_ids_size):
        (desc_idx,) = struct.unpack_from("<I", dex_bytes, type_ids_off + i * 4)
        types.append(strings[desc_idx])

    defined_classes = set()
    for i in range(class_defs_size):
        (class_idx,) = struct.unpack_from("<I", dex_bytes, class_defs_off + i * 32)
        defined_classes.add(types[class_idx])

    return strings, types, defined_classes

# 1. Verify legacy APK
with zipfile.ZipFile(legacy_path, "r") as zf:
    names = set(zf.namelist())
    if "assets/xposed_init" not in names:
        fail("legacy APK missing assets/xposed_init")
    if "lib/arm64-v8a/libantirecall.so" not in names:
        fail("legacy APK missing lib/arm64-v8a/libantirecall.so")
    if any(n.startswith("META-INF/xposed/") for n in names):
        fail("legacy APK must not contain META-INF/xposed/*")
    xinit = zf.read("assets/xposed_init").decode("utf-8").strip()
    if xinit != "com.chekayo.feishuantirecall.LegacyXposedEntry":
        fail(f"unexpected legacy xposed_init: {xinit!r}")
    strings, types, defs = parse_dex_strings_and_classdefs(zf.read("classes.dex"))
    leaked_modern = [t for t in types if "io/github/libxposed/" in t]
    if leaked_modern:
        fail(f"legacy DEX references libxposed types: {leaked_modern[:5]}")
    if "Lcom/chekayo/feishuantirecall/LegacyXposedEntry;" not in defs:
        fail("legacy DEX missing LegacyXposedEntry class definition")

# 2. Verify api102 APK
with zipfile.ZipFile(api102_path, "r") as zf:
    names = set(zf.namelist())
    for req in ("META-INF/xposed/java_init.list", "META-INF/xposed/module.prop",
                "META-INF/xposed/scope.list", "lib/arm64-v8a/libantirecall.so"):
        if req not in names:
            fail(f"api102 APK missing {req}")
    if "assets/xposed_init" in names:
        fail("api102 APK must not contain assets/xposed_init")
    jinit = zf.read("META-INF/xposed/java_init.list").decode("utf-8").strip()
    if jinit != "com.chekayo.feishuantirecall.FeishuKitModule":
        fail(f"unexpected api102 java_init.list: {jinit!r}")
    mprop = zf.read("META-INF/xposed/module.prop").decode("utf-8")
    if "__API102_" in mprop or "minApiVersion=102" not in mprop:
        fail(f"invalid api102 module.prop:\n{mprop}")
    strings, types, defs = parse_dex_strings_and_classdefs(zf.read("classes.dex"))
    leaked_legacy = [t for t in types if "de/robv/android/xposed" in t]
    if leaked_legacy:
        fail(f"api102 DEX references legacy de.robv.android.xposed types: {leaked_legacy[:5]}")
    bundled_api = [c for c in defs if c.startswith("Lio/github/libxposed/")]
    if bundled_api:
        fail(f"api102 DEX bundled compile-only libxposed classes: {bundled_api[:5]}")
    if "Lcom/chekayo/feishuantirecall/FeishuKitModule;" not in defs:
        fail("api102 DEX missing FeishuKitModule class definition")

print("DUAL_APK_PURITY_OK: legacy (API 82) & api102 (libxposed 102) verified clean")
PY
