package com.chekayo.feishuantirecall;

import android.app.AlertDialog;
import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** 定时拉取仅在宿主运行且档案总开关开启时执行，频率以整数分钟保存。 */
final class ArchiveSettings {
    static void add(final Context context, LinearLayout parent) {
        parent.addView(Ui.switchRow(context, "定时更新组织档案", "飞书运行时检查当前账号、企业的成员状态",
                ArchiveRuntime.options(context).enabled, new Ui.OnToggle() {
            public void on(boolean enabled) {
                ArchiveOptions old = ArchiveRuntime.options(context);
                try { ArchiveRuntime.saveOptions(context, new ArchiveOptions(enabled, old.minutes)); }
                catch (Exception ignored) { Toast.makeText(context, "设置未同步，请重试", Toast.LENGTH_SHORT).show(); }
            }
        }));
        parent.addView(Ui.dividerRow(context));
        final View row = Ui.navRow(context, "自动更新频率", ArchiveRuntime.options(context).minutes + " 分钟 · 默认 60 分钟",
                Ui.ACCENT, null);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View ignored) {
                final EditText input = new EditText(context);
                input.setInputType(InputType.TYPE_CLASS_NUMBER); input.setSingleLine(true);
                input.setText(String.valueOf(ArchiveRuntime.options(context).minutes)); input.selectAll();
                LinearLayout box = new LinearLayout(context); box.setOrientation(LinearLayout.VERTICAL);
                int p = Ui.dp(context, 20); box.setPadding(p, p, p, p); box.addView(input);
                TextView note = new TextView(context); note.setText("单位：分钟，范围 1–10080。宿主关闭、退出账号或关闭档案功能时停止拉取。");
                note.setTextColor(Ui.subColor(context)); note.setTextSize(12); box.addView(note);
                final AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(context).setTitle("自动更新频率")
                        .setView(box).setPositiveButton("保存", null).setNegativeButton("取消", null));
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    public void onClick(View view) {
                        try {
                            int minutes = Integer.parseInt(input.getText().toString());
                            ArchiveRuntime.saveOptions(context, new ArchiveOptions(ArchiveRuntime.options(context).enabled, minutes));
                            TextView subtitle = (TextView) ((android.view.ViewGroup) ((android.view.ViewGroup) row).getChildAt(0)).getChildAt(1);
                            subtitle.setText(minutes + " 分钟 · 默认 60 分钟"); dialog.dismiss();
                        } catch (NumberFormatException invalid) { input.setError("请输入整数分钟"); }
                        catch (IllegalArgumentException invalid) { input.setError("请输入 1 至 10080 分钟"); }
                        catch (Exception unavailable) { input.setError("设置未同步，请重试"); }
                    }
                });
            }
        });
        parent.addView(row); parent.addView(Ui.dividerRow(context));
        final View refreshRow = Ui.navRow(context, "立即刷新当前组织", AccountPaths.label(context), Ui.ACCENT,
                new View.OnClickListener() {
                    public void onClick(View v) {
                        if (!Config.resign) {
                            Toast.makeText(context, "请先在「核心」开启「离职同事统计」", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (ArchiveRuntime.current(context) == null) {
                            Toast.makeText(context, "当前账号或企业尚未确认，请先登录并重启飞书", Toast.LENGTH_LONG).show();
                            return;
                        }
                        ArchiveSync.requestRefresh(context);
                        Toast.makeText(context, "已请求迁移旧档案并刷新当前组织", Toast.LENGTH_SHORT).show();
                    }
                });
        final TextView scopeSubtitle = (TextView) ((android.view.ViewGroup) ((android.view.ViewGroup) refreshRow).getChildAt(0)).getChildAt(1);
        final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
        final Runnable refreshScopeLabel = new Runnable() {
            public void run() {
                if (!refreshRow.isAttachedToWindow()) return;
                scopeSubtitle.setText(AccountPaths.label(context));
                ui.postDelayed(this, 2000);
            }
        };
        refreshRow.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View view) { ui.removeCallbacks(refreshScopeLabel); ui.post(refreshScopeLabel); }
            public void onViewDetachedFromWindow(View view) { ui.removeCallbacks(refreshScopeLabel); }
        });
        parent.addView(refreshRow);
        if (Config.MODULE_PKG.equals(context.getPackageName())) {
            parent.addView(Ui.dividerRow(context));
            parent.addView(Ui.navRow(context, "档案来源应用", "多个飞书应用分别保存，选择当前查看的来源", Ui.ACCENT,
                    new View.OnClickListener() { public void onClick(View view) {
                        final String[] sources = ArchiveScopeStore.sources(context.getFilesDir());
                        if (sources.length == 0) { Toast.makeText(context, "请先打开飞书同步当前范围", Toast.LENGTH_SHORT).show(); return; }
                        new AlertDialog.Builder(context).setTitle("档案来源").setItems(sources,
                                new android.content.DialogInterface.OnClickListener() { public void onClick(android.content.DialogInterface dialog, int index) {
                                    try { ArchiveScopeStore.select(context.getFilesDir(), sources[index]); }
                                    catch (Exception ignored) { Toast.makeText(context, "切换失败", Toast.LENGTH_SHORT).show(); }
                                } }).show();
                    } }));
        }
    }
    private ArchiveSettings() { }
}
