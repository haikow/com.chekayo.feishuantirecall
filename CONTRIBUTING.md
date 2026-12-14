# 贡献指南

欢迎 PR，尤其是**适配新飞书 / Lark 版本**。这是本项目最需要社区力量的地方 —— 维护者一个人跟不动飞书的更新节奏。

## 底线（提 PR 前务必确认）

**绝不提交以下内容**（`.gitignore` 已尽量拦截，但请自查）：

1. **飞书 / Lark 的二进制或反编译产物** —— `liblark.so`、IDA `.i64`/`.idb`、jadx dump、`base-*.apk` 等。版权风险 + DMCA 触发点。用文字描述"哪个函数 / 第几列 / 什么偏移"即可。
2. **签名私钥** —— `*.keystore` / `*.jks`。
3. **抓取到的真实数据** —— 花名册 JSON、他人 profile、聊天导出。
4. **任何真实身份信息** —— 真名、真实手机号/邮箱、真实 chat_id / user_id / tenant_id。请用 `<PLACEHOLDER>` 或明显的占位符。

## 怎么给新飞书版本重新定位偏移

防撤回走 native SQL 层，抗混淆能力强；防已读走 Java + native，混淆一变就容易崩。通用流程：

1. **拿目标版本 APK** 本地分析（**不入库**）。抽出 `lib/arm64-v8a/liblark.so`。
2. **静态定位**：用 IDA / radare2 搜锚点字符串（如 SQL 语句、`is_recalled`、回执 RPC 名），从字符串交叉引用回溯到目标函数。
3. **动态验证**：`frida/` 和 `stealth-read/` 下有现成探针脚本。attach 到飞书，hook 候选函数，实测触发（发/撤回一条测试消息、打开一个会话）确认命中。
4. **落地**：把新偏移 / 新混淆符号写进对应 hook（`native/jni/` 或 `app/.../*.java`），做**版本自适应**（按 `versionCode` 分支，别写死一个版本）。
5. **验证矩阵**：注明你测过的飞书版本号 + 设备 / Android 版本，PR 描述里贴上。

## 代码与构建规范（单主干同源双变体）

- 本仓库已在单主干上同时产出 **Legacy (Xposed API 82)** 与 **Modern (libxposed API 102)** 双变体包：
  - `app/src/main/java`：全部公共业务代码，**禁止直接 `import de.robv.*` 或 `import io.github.libxposed.*`**，请统一调用框架中立的 `HookBridge` 与 `Reflect`。
  - `app/src/legacy` / `app/src/api102`：仅放两套 Xposed 入口与极薄后端适配层。
- **PR 无需修改版本号**：提功能或修复 PR 时请**不要**修改 `AndroidManifest.xml` / `version*.json` 等版本号文件（避免多个 PR 并行冲突），维护者会在发版时通过脚本统一递增双变体版本号。
- 保持现有代码风格；注释可中文；新功能优先做成**按签名/类型自适应**，不要为单一飞书版本写死混淆名。
- 提 PR 前请在本地执行：`./build.sh all && bash scripts/ci/verify_dual_apks.sh && bash scripts/ci/run_unit_tests.sh`。

## 提交

- 个人 fork → PR。commit message 讲清"改了什么 + 在哪个飞书版本上验证过"。
