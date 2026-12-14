import copy
import importlib.util
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("pr_versions", ROOT / "scripts/check_pr_versions.py")
VERSIONS = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERSIONS)
MANIFEST = "app/src/main/AndroidManifest.xml"
JAVA = "app/src/main/java/com/chekayo/feishuantirecall/AntiRecall.java"
PROP = "app/src/main/resources/META-INF/xposed/module.prop"
RELEASES = ["1031-1.8.9-api102", "32-1.8.10", "1032-1.8.10-api102"]


def fixture(modern=True):
    code, name = (1033, "1.8.11-api102") if modern else (33, "1.8.11")
    declarations = {
        MANIFEST: f'android:versionCode="{code}"\nandroid:versionName="{name}">',
        JAVA: f'static final int MODULE_VERSION_CODE = {code}; // same as manifest\n'
              f'static final String MODULE_VERSION = "{name}";',
        "version-api102.json" if modern else "version.json":
            f'  "versionCode": {code},\n  "versionName": "{name}",',
    }
    if modern:
        declarations[PROP] = f'version={name}\nversionCode={code}'
    return [{"filename": path, "patch": "\n".join("+" + line for line in text.splitlines())}
            for path, text in declarations.items()]


class VersionGateTest(unittest.TestCase):
    def check(self, files, modern=True, releases=None):
        return VERSIONS.check_versions(files, "libxposed-api-102-migration" if modern else "main",
                                       RELEASES if releases is None else releases)

    def test_modern_uses_suffix_and_four_locations(self):
        self.assertIn("1033，4 处一致", self.check(fixture()))

    def test_legacy_does_not_compare_to_modern_code(self):
        self.assertIn("33，3 处一致", self.check(fixture(False), False))

    def test_missing_update_json_cannot_be_replaced_by_documentation(self):
        files = fixture()
        files[2]["filename"] = "README.md"
        with self.assertRaisesRegex(ValueError, "version-api102.json"):
            self.check(files)

    def test_legacy_json_is_not_the_modern_update_source(self):
        files = fixture()
        files[2]["filename"] = "version.json"
        with self.assertRaises(ValueError):
            self.check(files)

    def test_missing_patch_fails_closed(self):
        files = fixture()
        del files[0]["patch"]
        with self.assertRaises(ValueError):
            self.check(files)

    def test_disagreement_at_each_location_is_rejected(self):
        for index in range(4):
            with self.subTest(index=index):
                files = fixture()
                files[index]["patch"] = files[index]["patch"].replace("1033", "1034")
                with self.assertRaisesRegex(ValueError, "不一致"):
                    self.check(files)

    def test_missing_or_wrong_channel_suffix_is_rejected(self):
        for modern, bad_suffix in ((True, ""), (True, "-other"), (False, "-api102")):
            files = fixture(modern)
            expected = "1.8.11-api102" if modern else "1.8.11"
            for file in files:
                file["patch"] = file["patch"].replace(expected, "1.8.11" + bad_suffix)
            with self.subTest(modern=modern, suffix=bad_suffix), self.assertRaises(ValueError):
                self.check(files, modern)

    def test_same_or_newer_prerelease_blocks_reused_code(self):
        for released in (1033, 1034):
            with self.subTest(released=released), self.assertRaisesRegex(ValueError, "必须大于"):
                self.check(fixture(), releases=RELEASES + [f"{released}-1.8.11-api102"])

    def test_release_order_is_irrelevant(self):
        self.assertEqual(self.check(fixture()), self.check(fixture(), releases=list(reversed(RELEASES))))

    def test_unknown_channel_or_missing_channel_release_fails_closed(self):
        with self.assertRaises(ValueError):
            VERSIONS.check_versions(fixture(), "unrecognized", RELEASES)
        for tags in ([], ["32-1.8.10"], ["1033-1.8.11-api102-preview"]):
            with self.subTest(tags=tags), self.assertRaises(ValueError):
                self.check(fixture(), releases=tags)

    def test_comments_do_not_count_as_production_declarations(self):
        files = fixture()
        files[1]["patch"] = files[1]["patch"].replace("+static", "+// static")
        with self.assertRaises(ValueError):
            self.check(files)

    def test_duplicate_declarations_are_rejected(self):
        files = fixture()
        files[1]["patch"] += "\n" + copy.copy(files[1]["patch"])
        with self.assertRaises(ValueError):
            self.check(files)

    def test_code_only_pr_without_version_changes_passes(self):
        code_only = [
            {"filename": "app/src/main/java/com/chekayo/feishuantirecall/DataViews.java",
             "patch": "+// UI improvement"},
            {"filename": JAVA,
             "patch": "+    static void helper() {}\n+// MODULE_VERSION = \"9.9.9\" in comment ignored"},
            {"filename": MANIFEST,
             "patch": '+    android:forceQueryable="true"'},
        ]
        res = self.check(code_only, modern=False)
        self.assertIn("纯代码 PR", res)

    def test_partial_version_bump_still_fails_closed(self):
        partial = [{"filename": "version.json", "patch": '+  "versionCode": 42,\n+  "versionName": "1.8.20",'}]
        with self.assertRaisesRegex(ValueError, "缺少必需的版本文件改动"):
            self.check(partial, modern=False)

    def test_unified_main_validates_derived_api102_json_when_included(self):
        files = fixture(False) + [
            {"filename": "version-api102.json",
             "patch": '+  "versionCode": 1033,\n+  "versionName": "1.8.11-api102",'}
        ]
        self.assertIn("33，3 处一致", self.check(files, modern=False))
        bad_derived = fixture(False) + [
            {"filename": "version-api102.json",
             "patch": '+  "versionCode": 1034,\n+  "versionName": "1.8.11-api102",'}
        ]
        with self.assertRaisesRegex(ValueError, "version-api102.json"):
            self.check(bad_derived, modern=False)

    def test_bump_version_files_auto_patch_and_changelog_formats(self):
        import importlib.util
        import json
        import pathlib
        import subprocess
        import tempfile

        spec = importlib.util.spec_from_file_location(
            "bump_version_files",
            pathlib.Path(__file__).resolve().parents[2] / "scripts" / "bump_version_files.py",
        )
        bumper = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(bumper)

        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            (root / "app/src/main/java/com/chekayo/feishuantirecall").mkdir(parents=True)
            (root / "app/src/main/AndroidManifest.xml").write_text(
                '<manifest package="com.chekayo.feishuantirecall"\n'
                '    android:versionCode="41"\n'
                '    android:versionName="1.8.19">\n</manifest>\n',
                encoding="utf-8",
            )
            (root / "app/src/main/java/com/chekayo/feishuantirecall/AntiRecall.java").write_text(
                'public class AntiRecall {\n'
                '    static final String MODULE_VERSION = "1.8.19";\n'
                '    static final int MODULE_VERSION_CODE = 41;\n}\n',
                encoding="utf-8",
            )
            (root / "app/src/main/java/com/chekayo/feishuantirecall/ModuleBuild.java").write_text(
                'final class ModuleBuild {\n'
                '    static final String VERSION = "1.8.19";\n'
                '    static final int VERSION_CODE = 41;\n'
                '    static final String BUILD = "1.8.19-release";\n}\n',
                encoding="utf-8",
            )
            (root / "version.json").write_text(
                '{"versionCode": 41, "versionName": "1.8.19", "changelog": "old"}\n',
                encoding="utf-8",
            )
            (root / "version-api102.json").write_text(
                '{"versionCode": 1041, "versionName": "1.8.19-api102", "changelog": "old"}\n',
                encoding="utf-8",
            )

            subprocess.run(["git", "-C", str(root), "init", "-q"], check=True)
            subprocess.run(["git", "-C", str(root), "config", "user.email", "t@example.com"], check=True)
            subprocess.run(["git", "-C", str(root), "config", "user.name", "Tester"], check=True)
            subprocess.run(["git", "-C", str(root), "add", "."], check=True)
            subprocess.run(["git", "-C", str(root), "commit", "-q", "-m", "chore(release): v1.8.19"], check=True)
            subprocess.run(["git", "-C", str(root), "tag", "41-1.8.19"], check=True)

            # 1) No new commit & empty changelog -> fail closed
            with self.assertRaisesRegex(ValueError, "更新说明为空"):
                bumper.bump_all(root, requested_vn="", raw_changelog="", allow_empty_fallback=False)

            # 2) Add a feature commit -> auto patch +1 & auto changelog extraction
            (root / "README.md").write_text("hello\n", encoding="utf-8")
            subprocess.run(["git", "-C", str(root), "add", "README.md"], check=True)
            subprocess.run(["git", "-C", str(root), "commit", "-q", "-m", "fix: 修复资料卡显示问题"], check=True)

            meta = bumper.bump_all(root, requested_vn="", raw_changelog="", allow_empty_fallback=False)
            self.assertEqual(meta["vc"], 42)
            self.assertEqual(meta["api102_vc"], 1042)
            self.assertEqual(meta["vn"], "1.8.20")
            self.assertEqual(meta["tag"], "42-1.8.20")
            self.assertEqual(meta["changelog"], "· fix: 修复资料卡显示问题")

            v_legacy = json.loads((root / "version.json").read_text(encoding="utf-8"))
            v_api102 = json.loads((root / "version-api102.json").read_text(encoding="utf-8"))
            self.assertEqual(v_legacy["versionCode"], 42)
            self.assertEqual(v_legacy["versionName"], "1.8.20")
            self.assertEqual(v_api102["versionCode"], 1042)
            self.assertEqual(v_api102["versionName"], "1.8.20-api102")
            self.assertIn("/releases/tag/42-1.8.20", v_legacy["download"])

            # 3) Multi-bullet single-line web input separated by ｜
            meta2 = bumper.bump_all(root, requested_vn="v1.9.0", raw_changelog="修复A ｜ 新增B", allow_empty_fallback=False)
            self.assertEqual(meta2["vc"], 43)
            self.assertEqual(meta2["vn"], "1.9.0")
            self.assertEqual(meta2["changelog"], "· 修复A\n· 新增B")
            with self.assertRaisesRegex(ValueError, "必须大于当前版本号"):
                bumper.bump_all(root, requested_vn="1.8.99", raw_changelog="x")


if __name__ == "__main__":
    unittest.main()
