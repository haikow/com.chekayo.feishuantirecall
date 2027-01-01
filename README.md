# FeishuKit

> 给飞书 / Lark 加点"超能力"的逆向工具集 —— Xposed/LSPosed 模块 + Linux 桌面端补丁 + 逆向研究脚本。

**社区维护，best-effort。** 飞书更新频繁，随时可能打崩现有 hook。欢迎为新版本提 PR —— 见 [CONTRIBUTING.md](CONTRIBUTING.md)。

---

## ⚠️ 免责声明（先读）

- 本项目为**纯粹的 FOSS 项目**，整体逻辑完全开源、接受社区公开审计，**不包含任何赞助专属功能、网络提权或后门**。赞助（爱发电）仅作无偿鼓励，与功能解锁无关。
- 本项目**非盈利**，仅供**安全研究、代码学习、调试分析与个人学习**之目的。使用者需自行承担全部风险与法律责任。
- 飞书 / Lark 是**企业办公工具**。在你所在组织的账号上使用对抗性功能（防撤回、防已读、批量归档同事资料等）**可能违反公司制度、劳动合同，乃至《个人信息保护法》**。后果自负。
- **切勿**将本仓库用于抓取、传播他人个人信息。相关研究脚本仅演示技术机制。
- 仓库内**不包含**任何 ByteDance/飞书的二进制、反编译产物或抓取到的真实数据 —— 也请贡献者不要提交这类内容（见 `.gitignore`）。

---

## 功能一览

Android（Xposed/LSPosed 模块，包名 `com.chekayo.feishuantirecall`）：

仓库版本为 **1.8.20**（API 102 为 **1.8.20-api102**）。更新说明：[legacy](version.json) · [API 102](version-api102.json) · [文档索引](docs/README.md)。

| 功能 | 说明 |
|---|---|
| **防撤回** | 他人的原消息保留并显示撤回虚线标识；自己的消息正常撤回，已撤回消息仅保留内容查看入口 |
| **防对方已读** | 清空出站已读回执的 message 列表，只看不回＝未读 |
| **单条标记已读** | 长按消息菜单手动将单条消息标记为已读 |
| **会话滑动标为已读** | 在左右滑动操作中独立选择，主动提交该会话未读消息的已读回执 |
| **后台消息存档** | 从通知回捞后台被撤回消息的原文 |
| **AI 预览与速览** | 统一控制输入框上方「消息速览」与消息下方「相关知识 / 豆包工作」预览条：默认原地展开收起完整全文（支持 `[1][2]` 引用跳转、底部参考资料清单与选字复制，不走额度校验），也可原生显示或完全隐藏 |
| **屏蔽 AI 额度用完提示** | 独立开关，隐藏聊天侧「额度已用完」升级提示弹窗 |
| **消息时间常驻** | 常驻与格式化独立设置，点击切换当前格式与完整年月日时分秒；兼容旧渲染与 Blueprint 链路 |
| **界面与数据管理** | 独立 App 设置、外观配置与宿主配置同步；数据备份及按来源应用、账号、企业隔离档案 |
| **诊断日志** | 中文概览、重复合并及分类筛选，固定高度滚动阅读，支持查看原始日志 |
| **双 API 版本维护** | 同步维护 legacy API82 与 modern API102 构建 |
| **移除聊天水印 / 解除下载与保密限制 / 审计无痕** | 设置面板「解除限制」分组 |
| **被踢群 / 退群提醒** | 保留被移出群的本地记录，退群事件 Toast + 日志 |
| **组织通讯录与组织动态** | 两阶段解耦 SDK 采集（快路径建立花名册/基线，慢路径按变更增量补齐详情）+ 跨重启断点续跑；追踪离职、新入职、调岗与职务变动，顶部横幅汇总提醒 |
| **同事档案与离职归档** | 「记录 → 同事档案」近全屏四标签视图（动态 / 同事 / 离职 / 全部），支持部门树/平铺、离职时间倒序、多账号范围切换、详情个人变动履历与打开资料卡；100055 自动跳过 |

设置入口：桌面图标 **FeishuKit** · LSPosed 模块详情「启动」· 飞书「我 → 设置 → 模块设置」。

Linux 桌面端（`linux-desktop-unread/`）：Electron `.asar` 补丁 + autopatch systemd 单元（升级后自动重打补丁）。

> ⚠️ 组织通讯录 / 花名册 / 离职资料归档涉及**他人个人信息**，敏感度远高于防撤回。请谨慎，务必只在合规前提下用于自身研究。

---

## 仓库结构

```
app/                    Android Xposed 模块（Java）
native/jni/             native hook（C++，SQL 层拦截 + inline hook）
stubs/                  Xposed API 编译期桩（无需 XposedBridge 源）
frida/                  frida 动态探针（逆向定位用）
stealth-read/           防已读回执研究脚本（frida hunt / 反汇编 / 抓取）
linux-desktop-unread/   Linux 桌面端 .asar 补丁 + autopatch
scripts/                水印嵌入/提取等杂项
build.sh / build.ps1    一键构建（Linux / Windows）
*.md                    各功能逆向方法论与复盘
```

## 构建

需要 JDK 11+、Android SDK（build-tools + platform）、Android NDK。

```bash
./build.sh all      # Linux/macOS: 一次编译同源产出 legacy + api102 双包（默认）
./build.sh legacy   # 仅构建传统 API 82 包 (feishu-antirecall.apk)
./build.sh api102   # 仅构建 libxposed API 102 包 (feishu-antirecall-api102.apk)
# 或 pwsh ./build.ps1 -Flavor all   # Windows
```

- 脚本会自动探测 SDK/NDK/JDK；也可用环境变量覆盖（`ANDROID_HOME` / `ANDROID_NDK_HOME` / `JAVA_HOME`）。
- **签名**：缺 keystore 时脚本自动生成本地 `debug.keystore`（不入库）。正式发布请用你自己的 keystore（`KEYSTORE=/path/to/your.jks ./build.sh`）。

## 安装

1. Root + [LSPosed](https://github.com/LSPosed/LSPosed)（或 Xposed 框架）。
2. 安装 Release 中的 APK（或本地 `build.ps1` / `build.sh` 产物），在 LSPosed 勾选作用域为飞书 / Lark，重启飞书。
3. 打开设置：桌面 **FeishuKit** 图标，或飞书「我 → 设置 → 模块设置」。
4. 「功能」调整开关，「记录」查看本地数据，「设置 → 数据管理」查看占用、备份、恢复和清理数据。三个页签首次打开时创建，切换或返回前台时保留各自的滚动位置。

在「功能 → AI 预览与速览」选择「原生显示」「原地展开收起」或「完全隐藏」，统一作用于聊天输入框上方的「消息速览 / AI 预览」与消息下方的「相关知识 / 豆包工作」预览条。选择「原地展开收起」时，折叠态保留原生紧凑预览条（去掉冗余「查看 / 展开」蓝字并在原生 `×` 左侧添加 `▾` 箭头），点击预览正文或 `▾` 在原地展开完整全文（支持 `[1][2]` 引用跳转、底部参考资料清单与长按选字复制，不跳原生详情也不触发额度校验）；点击 `▴` 或空白正文收起，点击 `×` 走原生关闭。如需隐藏聊天侧「额度已用完」升级弹窗，可单独开启「屏蔽 AI 额度用完提示」。

「记录」页可见时才定时检查档案变化。进入页面、返回前台或保存设置后会刷新，数据无变化时检查间隔逐步从 4 秒延长至 8、15、30 秒。切走页面或窗口失去焦点后暂停检查。此间隔只影响界面显示，与组织档案的定时更新频率无关。[真机测试与复测方法](tests/performance/README.md)

组织档案默认关闭，开启后默认每 6 小时自动执行快路径刷新（可在「记录 → 自动更新频率」调整周期或设为「仅手动刷新」）。关闭开关不会删除已存资料。后台消息和退群记录清空前会要求确认。

### 本地数据管理

- **存储范围**　按配置、记录、档案和诊断统计当前应用内所有账号的模块文件。桌面应用与飞书各有独立目录。清理本地副本后，其他应用持有的副本仍可能再次同步。
- **分类清理**　点选记录、档案或诊断可查看范围、文件数与大小，确认后删除。批量清理始终保留配置。确认期间新增或大小、修改时间发生变化的文件会跳过。
- **记录与诊断保留期**　默认永久保留，可选 7、30 或 90 天。确认后立即检查一次，以后每次打开模块设置时再检查。按整份文件最后修改时间清理，持续写入的文件可能保留更早的内容。配置和档案不参与自动清理。
- **备份与恢复**　ZIP 包含本地配置、记录与档案，**未加密**，解压后总量上限为 32 MiB（含清单）。诊断日志和本机保留期不随备份迁移。选择备份后先校验并显示来源、版本、日期、大小及新增和覆盖范围，确认后才写入。取消会丢弃暂存文件，写入失败时尝试回滚。请妥善保管备份，恢复期间不要切换账号或结束应用。

剪贴板导入只修改配置文本中明确提供的选项。

## 版本适配

飞书 native `liblark.so` 每个版本都可能重排符号、混淆变更（例如 7.71.8 的混淆重排就打崩过 Java 兜底）。定位锚点与更新方法见：

- `防撤回-逆向方法论手册.md`
- `防已读-逆向结论-v7.69.6.md` / `防已读-复盘-从native碰墙到Java破局.md`
- [CONTRIBUTING.md](CONTRIBUTING.md) —— 怎么给新版本重新定位偏移并提 PR

## 同源双变体发布（legacy / api102）

仓库采用**单主干（`main`）同源双变体架构**：70+ 个核心业务类（`app/src/main`）与 `libantirecall.so` 100% 共用，仅通过 `HookBridge` 挂接两套轻量后端（`app/src/legacy` 与 `app/src/api102`），一次编译同时产出两套 APK，**功能一致、包名相同、同一签名**（可互相覆盖安装，数据不丢）：

| 变体 | 源码后端 | 适用框架 | versionCode | 更新检查 |
|---|---|---|---|---|
| **legacy（稳定包）** | `app/src/legacy` | 传统 LSPosed / XposedBridge API 82 | 正常递增 | `version.json` |
| **api102（新框架包）** | `app/src/api102` | 仅 libxposed API 102 新框架（LSPosed v2.2+ modern） | = legacy + 1000 | `version-api102.json` |

发布形态：

- **本仓库**：每个版本一个 Release 挂两个包（`feishukit-<版本>-legacy.apk` / `feishukit-<版本>-api102.apk`）+ 选择说明表。
- **模块市场镜像（Xposed-Modules-Repo）**：自动按独立 tag 同步稳定版（单 `legacy` 包，标记 Latest）与预览版（单 `api102` 包，标记 Prerelease）。
- `api102` 包在旧框架（如 API 82/101）上不会加载；拿不准选哪个就装 `legacy`。
- 贡献者提 PR **只需基于 `main` 提交一份业务代码**（且无需修改版本号文件），CI 会自动对两个变体同时编译并做 DEX 纯净度校验。

## 赞助 / Sponsor

飞书更新频繁，跟版本、重新定位偏移、修复 hook 需要持续投入。如果 FeishuKit 帮到了你，欢迎赞助支持我持续维护、适配新版本：

- **爱发电**：https://ifdian.net/a/haikow
- **微信赞赏码**：

<img src="app/src/main/assets/reward.png" width="240" alt="微信赞赏码">

赞助纯属无偿鼓励，与功能无关 —— 本项目所有功能开源免费，**不含任何赞助专属内容**。

## 发布自动化（GitHub Actions bot，2026-10 起）

- **PR 即时检查**（`pr-check.yml`）：PR 一开即自动跑门禁（`scripts/pr_gate.sh` G1–G8，评论「🤖 自动审查」到 PR）+ 同源双包无私钥编译 + DEX API 纯净度静态校验（`scripts/ci/verify_dual_apks.sh`）+ 全量回归单测。维护者本地也可用 `scripts/review_pr.sh <PR号>` 一键隔离试合并与真机冒烟。
- **统一发布**（`publish.yml`，支持纯网页一键发版与本地 tag 发版）：
  - **纯网页一键发版（无需本地电脑）**：网页合入 PR 后 → 打开 **Actions → `publish` → `Run workflow`** → 填写更新说明（留空则自动汇总上次发版以来的提交标题；新版本号留空则自动末位 `+1`）→ 云端自动递增 5 处版本清单、双包编译签名与单测校验、回写 `main` 并打 tag、同步发布到 GitHub Release + 插件市场 + Telegram 频道置顶。
  - **本地命令发版**：执行 `scripts/prepare_release.sh [新版本号] ["更新说明"] --push`（或直接 push `<vc>-<vn>` tag）同样触发云端三端发布。
- 安全约束：发布 workflow 仅由 tag push / 手动触发；第三方 action 钉 commit SHA；不用 `pull_request_target`；fork PR 拿不到任何 secrets。

> ⚠️ **私钥风险声明（2026-10 维护者决策）**：签名私钥以 `KEYSTORE_BASE64` 存于 GitHub Secrets。私钥上云后，GitHub 账号/PAT/恶意 workflow 任一失守 = 攻击者可签出通过本模块防篡改校验的"官方更新"，且该 key 无法更换（换了老用户断升级）。缓解：tag-only 触发 + 最小权限 + action 钉 SHA + 建议为 GitHub 账号启用 2FA。回退路径：删除 secrets 与 workflows 即恢复纯本地发布（本地全流程脚本保留于 `scripts/` 与维护者机器）。

## 贡献者 / Contributors

感谢每一位让 FeishuKit 变得更好的贡献者：

| 贡献者 | 贡献 |
|---|---|
| [@SonderZhong](https://github.com/SonderZhong) | 界面与设置体验、数据备份、档案分类、账号隔离、撤回提示、时间常驻、单条标记已读、消息速览与相关知识屏蔽、legacy / API102 双线维护 |
| [@haikow](https://github.com/haikow) | 项目发起与社区维护 |
| [@naiheSH](https://github.com/naiheSH) | 修复屏蔽消息速览误拦搜索页导致的闪退（#5） |
| [@HansYeoh](https://github.com/HansYeoh) | 飞书 8.x 适配：messages 列序运行时自适应 + 双 provider hook（#6） |
| [@a251231](https://github.com/a251231) | 旧档案即刻迁移与企业隔离兼容修复、架构性能与 CI 门禁优化（#15、#17） |

> 欢迎提 PR 参与适配与修复， CONTRIBUTING.md 有方法论；所有被合入的贡献都会在这里署名。

## License

[GPL-3.0](LICENSE)（copyleft，防闭源套壳）。
