## 改动摘要

- 解决了什么问题 / 新增了什么功能：
- 核心实现思路（若涉及混淆类定位，请简述签名/锚点依据）：

## 真机验证环境

- 飞书 / Lark 版本号（如 `8.2.6`）：
- 宿主包名：`com.ss.android.lark` / `com.larksuite.suite` / 定制版（请注明）
- Android 系统版本与机型：
- Xposed 框架版本：LSPosed Legacy (API 82) / libxposed (API 102)

## 提交前自查清单

- [ ] **未修改版本号文件**（纯功能/修复 PR 无需修改 `AndroidManifest.xml` / `version*.json`，由维护者发版时统一递增，避免多 PR 冲突）
- [ ] 公共业务代码未直接引用 `de.robv.android.xposed.*` 或 `io.github.libxposed.*`（统一通过 `HookBridge` 与 `Reflect` 接入，保证单主干同时编出 `legacy` 与 `api102` 双包）
- [ ] 已脱敏：未提交任何飞书二进制/反编译产物（`.apk`/`.so`/`.dex`/`.i64`）及任何真实姓名、企业名、手机号、邮箱、真实 `user_id`/`tenant_id`/`chat_id`
- [ ] 本地已运行 `./build.sh all && bash scripts/ci/verify_dual_apks.sh && bash scripts/ci/run_unit_tests.sh` 通过
