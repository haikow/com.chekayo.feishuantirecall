# 设置页真机验收

用独立的 `com.chekayo.feishuantirecall.perftest` 测试包运行桌面设置页。测试包复用 API 102 的 Java 源码与资源，仅注册测试 Activity，不注册模块入口、Provider，也不申请权限。构建时在临时源码副本中替换模块包名、关闭跨应用档案拉取并计数档案指纹检查。使用空目录和模拟读写队列，结果无法代表飞书进程、大档案读取或跨进程同步耗时。

## 复测

Windows PowerShell、JDK 17、Android SDK 和 NDK。保持设备解锁并关闭会抢焦点的浮窗。若已安装同名测试包，先核实来源。以下命令仅针对本次新安装的测试包。

```powershell
./build.ps1 -Flavor all
./tests/performance/build.ps1 -SdkRoot $env:ANDROID_HOME
$serial = (adb get-serialno).Trim()
adb -s $serial install --no-incremental -t build/performance/perf.apk
if ($LASTEXITCODE) { throw '安装测试包失败' }
try {
    Start-Sleep -Seconds 6
    ./tests/performance/run.ps1 -Serial $serial
} finally {
    adb -s $serial uninstall com.chekayo.feishuantirecall.perftest
}
```

- 每组先用 `am start -S -W` 冷启动 5 次，记录系统报告的 TotalTime。另计 Activity 进入 onCreate 到页签首次准备绘制的时间。
- 接着独立启动两轮，每轮按「记录 → 设置 → 功能」循环切换 13 次。用 performClick 到选中页签下一次 preDraw 的时间衡量切换，未包含触摸分发和屏幕合成。P95 取升序后第 ⌈0.95 × 样本数⌉ 项。
- 每轮用 `dumpsys gfxinfo` 统计启动和切页期间的总帧与慢帧。随后停在记录页 32 秒，统计 `HistoricalArchiveScanner.fingerprint` 调用次数。应用自动返回后台后继续观察至采样结束，约 7 秒。
- 最后一次独立启动执行生命周期断言。失焦、页签序列不完整、无统计结果或断言失败时，检查设备状态后重跑整组。

## AI 预览与速览交互检查

最后的检查还会使用模拟卡片运行 `MessagePeekTest`。测试布局复现飞书 8.1.12 聊天输入区的 `input_shrink → ai_smart_reply_container` 与消息下方 `EllipsizeAddSuffixView` 折叠后缀，验证折叠态保留原生摘要与 `▾` 箭头、去掉冗余「查看」字样、点击正文/箭头原地展开全文（不触发宿主详情页）、`[1][2]` 引用链接与底部参考资料清单、流式刷新、收起、原生关闭和三态切换。测试不会读取实际聊天记录。

在已启用模块的飞书中验收时，分别打开含输入框上方「消息速览」与消息下方「相关知识 / 豆包工作」的会话，确认折叠态保留紧凑摘要并在 `×` 左侧显示 `▾`，点击正文或 `▾` 原地展开全文与参考资料清单、点 `[1]` 引用可直达跳转且不误收起，点 `▴` 收回紧凑预览、点 `×` 彻底关闭；切至「原生显示」和「完全隐藏」确认实时生效；开启「屏蔽 AI 额度用完提示」确认不再弹出额度用完弹窗。

## 2027-01-01 实测

小米 2211133C，Android 17（API 37）。基线为合并上游后的 `e4746a0`，两组均使用相同的 fork 演练版本号。

| 指标 | 基线 | 最终版 |
|---|---:|---:|
| 每轮前台静置 32 秒的指纹检查 | 16 / 16 次 | 3 / 3 次 |
| 每轮 onStop 后的指纹检查 | 0 / 0 次 | 0 / 0 次 |
| 冷启动 TotalTime 中位数 | 281 ms | 319 ms，复测 291 ms |
| 页签首次准备绘制中位数 | 156 ms | 187 ms，复测 162 ms |
| 26 次切页中位数 / P95 | 9.5 / 21 ms | 9 / 24 ms |
| 两轮慢帧合计 | 28 / 318（8.81%） | 27 / 322（8.39%） |
| 各轮帧耗时 P95 | 28 / 25 ms | 23 / 22 ms |

冷启动 TotalTime 原始样本（毫秒）

- 基线为 281、319、318、268、227。
- 最终版为 319、274、340、267、326。另测一组为 297、248、301、260、291。

前台静置的指纹检查次数下降 81.25%。71 项设置页断言通过，覆盖可见性、退避、请求合并、过期结果、保存失败回滚、前后台切换与关闭。冷启动两组中位数均高于基线，切页 P95 也有所上升。单机小样本无法证实启动或流畅度改善。后续应在同一设备交替测量两版的多组冷启动，分开分析首屏配置读取和首次布局。
