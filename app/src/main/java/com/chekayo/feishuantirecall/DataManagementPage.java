package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** 当前应用本地模块数据统计、分类清理、保留期与备份恢复管理页。 */
public final class DataManagementPage {
    private DataManagementPage() { }

    static void show(Context context, Runnable onChanged) {
        final PageSession session = new PageSession(context, onChanged);

        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(context, 12);
        box.setPadding(pad, Ui.dp(context, 4), pad, Ui.dp(context, 8));

        LinearLayout summaryCard = Ui.card(context);
        int cp = Ui.dp(context, 16);
        summaryCard.setPadding(cp, cp, cp, cp);
        session.totalSizeView = new TextView(context);
        session.totalSizeView.setText("正在统计…");
        session.totalSizeView.setTextSize(22);
        session.totalSizeView.setTypeface(null, Typeface.BOLD);
        session.totalSizeView.setTextColor(Ui.titleColor(context));
        summaryCard.addView(session.totalSizeView);

        session.totalCountView = new TextView(context);
        session.totalCountView.setText("正在统计模块文件");
        session.totalCountView.setTextSize(13);
        session.totalCountView.setTextColor(Ui.subColor(context));
        session.totalCountView.setPadding(0, Ui.dp(context, 4), 0, 0);
        summaryCard.addView(session.totalCountView);
        box.addView(summaryCard);

        box.addView(Ui.section(context, "本地数据分类"));
        LinearLayout categoryCard = Ui.card(context);
        LocalDataStore.Category[] categories = LocalDataStore.Category.values();
        for (int i = 0; i < categories.length; i++) {
            final LocalDataStore.Category category = categories[i];
            if (i > 0) categoryCard.addView(Ui.dividerRow(context));
            int accent = category.clearable ? Ui.ACCENT : Ui.subColor(context);
            Ui.NavRow row = Ui.navRow(context, category.label, "统计中…", accent,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            onCategoryClicked(session, category);
                        }
                    });
            session.categoryRows.put(category, row);
            categoryCard.addView(row);
        }
        box.addView(categoryCard);

        box.addView(Ui.section(context, "保留期"));
        LinearLayout retentionCard = Ui.card(context);
        session.retentionRow = Ui.navRow(context, "记录与诊断保留期", "读取中…", Ui.ACCENT,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showRetentionPicker(session);
                    }
                });
        retentionCard.addView(session.retentionRow);
        box.addView(retentionCard);

        box.addView(Ui.section(context, "备份与恢复"));
        LinearLayout migrationCard = Ui.card(context);
        migrationCard.addView(Ui.navRow(context, "导出模块备份",
                "ZIP 含配置、记录与档案，未加密", Ui.SUCCESS,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        DataMigration.chooseExport(session.context, session.afterExport);
                    }
                }));
        migrationCard.addView(Ui.dividerRow(context));
        migrationCard.addView(Ui.navRow(context, "从备份恢复",
                "先临时校验并预览覆盖范围，确认后写入", Ui.WARNING,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        DataMigration.chooseImport(session.context, session.afterImport);
                    }
                }));
        box.addView(migrationCard);

        box.addView(Ui.section(context, "批量清理"));
        LinearLayout dangerCard = Ui.card(context);
        session.clearAllRow = Ui.navRow(context, "清空记录、档案与日志",
                "统计中…（保留配置）", Ui.DANGER,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        onClearAllClicked(session);
                    }
                });
        session.clearAllRow.title.setTextColor(Ui.DANGER);
        dangerCard.addView(session.clearAllRow);
        box.addView(dangerCard);

        box.addView(Ui.footer(context, "含当前应用内所有账号的模块文件。其他应用中的副本需单独管理。"));

        ScrollView scroll = new ScrollView(context);
        scroll.setBackgroundColor(Color.TRANSPARENT);
        scroll.addView(box);

        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle("本地数据管理")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                session.closed.set(true);
            }
        });
        Ui.showDialog(dialog);
        reload(session);
    }

    private static void reload(final PageSession session) {
        if (!session.isAlive()) return;
        final int generation = session.loadGeneration.incrementAndGet();
        DataMigration.IO.execute(new Runnable() {
            @Override public void run() {
                session.root = session.context.getFilesDir();
                final LocalDataStore.StorageSummary summary = LocalDataStore.inspect(session.root);
                postUi(session, new Runnable() {
                    @Override public void run() {
                        if (generation != session.loadGeneration.get()) return;
                        applySummary(session, summary);
                    }
                });
            }
        });
    }

    private static void applySummary(PageSession session, LocalDataStore.StorageSummary summary) {
        session.currentSummary = summary;
        session.totalSizeView.setText(LocalDataStore.formatBytes(summary.totalBytes));
        session.totalCountView.setText("共 " + summary.totalFiles + " 个文件");

        for (LocalDataStore.Category category : LocalDataStore.Category.values()) {
            Ui.NavRow row = session.categoryRows.get(category);
            if (row == null) continue;
            LocalDataStore.CategorySummary item = summary.get(category);
            if (category.clearable) {
                row.subtitle.setText(item.fileCount + " 个文件 · "
                        + LocalDataStore.formatBytes(item.totalBytes)
                        + (item.fileCount > 0 ? " · 可清理" : ""));
                Ui.setRowEnabled(row, item.fileCount > 0);
            } else {
                row.subtitle.setText(item.fileCount + " 个文件 · "
                        + LocalDataStore.formatBytes(item.totalBytes) + " · 保留");
                Ui.setRowEnabled(row, true);
            }
        }

        session.retentionRow.subtitle.setText(LocalDataStore.formatRetention(summary.retentionDays)
                + " · 按文件修改时间");

        int clearableCount = summary.clearableFiles();
        long clearableBytes = summary.clearableBytes();
        session.clearAllRow.subtitle.setText(clearableCount > 0
                ? "共 " + clearableCount + " 个文件 · " + LocalDataStore.formatBytes(clearableBytes) + "（保留配置）"
                : "暂无可清除的记录、档案或日志（保留配置）");
        Ui.setRowEnabled(session.clearAllRow, clearableCount > 0);
    }

    private static void onCategoryClicked(final PageSession session, final LocalDataStore.Category category) {
        if (!session.isAlive()) return;
        if (!category.clearable) {
            Ui.showDialog(new AlertDialog.Builder(session.context)
                    .setTitle("配置受保护")
                    .setMessage("范围：" + category.scope + "\n\n清理时始终保留配置。")
                    .setPositiveButton("知道了", null));
            return;
        }
        LocalDataStore.StorageSummary summary = session.currentSummary;
        if (summary == null || session.busy.get()) return;
        LocalDataStore.CategorySummary item = summary.get(category);
        if (item.fileCount <= 0) {
            toast(session.context, "暂无可清除的" + category.label);
            return;
        }
        String message = "将清除以下本地数据：\n\n"
                + "分类：" + category.label + "\n"
                + "范围：" + category.scope + "\n"
                + "数量：" + item.fileCount + " 个文件\n"
                + "大小：" + LocalDataStore.formatBytes(item.totalBytes) + "\n\n"
                + "包括当前应用所有账号，清除后无法恢复。";
        Ui.showDialog(new AlertDialog.Builder(session.context)
                .setTitle("确认清除" + category.label)
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认清除", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        executeClear(session, summary, category);
                    }
                }));
    }

    private static void onClearAllClicked(final PageSession session) {
        if (!session.isAlive()) return;
        LocalDataStore.StorageSummary summary = session.currentSummary;
        if (summary == null || session.busy.get()) return;
        int totalClearable = summary.clearableFiles();
        if (totalClearable <= 0) {
            toast(session.context, "暂无可清除的数据");
            return;
        }
        LocalDataStore.CategorySummary records = summary.get(LocalDataStore.Category.RECORDS);
        LocalDataStore.CategorySummary archives = summary.get(LocalDataStore.Category.ARCHIVES);
        LocalDataStore.CategorySummary diagnostics = summary.get(LocalDataStore.Category.DIAGNOSTICS);
        String message = "将清空本应用所有账号的记录、档案与日志：\n\n"
                + "• 记录：" + records.fileCount + " 个（" + LocalDataStore.formatBytes(records.totalBytes) + "）\n"
                + "  " + LocalDataStore.Category.RECORDS.scope + "\n"
                + "• 档案：" + archives.fileCount + " 个（" + LocalDataStore.formatBytes(archives.totalBytes) + "）\n"
                + "  " + LocalDataStore.Category.ARCHIVES.scope + "\n"
                + "• 诊断：" + diagnostics.fileCount + " 个（" + LocalDataStore.formatBytes(diagnostics.totalBytes) + "）\n"
                + "  " + LocalDataStore.Category.DIAGNOSTICS.scope + "\n\n"
                + "合计：" + totalClearable + " 个文件，共 "
                + LocalDataStore.formatBytes(summary.clearableBytes()) + "\n"
                + "将保留配置与未知文件，删除后不可恢复。";
        Ui.showDialog(new AlertDialog.Builder(session.context)
                .setTitle("确认清空记录、档案与日志")
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认清空", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        executeClear(session, summary, null);
                    }
                }));
    }

    private static void executeClear(final PageSession session, final LocalDataStore.StorageSummary summary,
                                     final LocalDataStore.Category category) {
        if (!session.isAlive()) return;
        if (!session.busy.compareAndSet(false, true)) {
            toast(session.context, "正在处理中，请稍候");
            return;
        }
        DataMigration.IO.execute(new Runnable() {
            @Override public void run() {
                LocalDataStore.CleanupResult result;
                Throwable error = null;
                try {
                    result = LocalDataStore.clearConfirmed(session.root, summary, category);
                } catch (Throwable t) {
                    result = null;
                    error = t;
                } finally {
                    session.busy.set(false);
                }
                final LocalDataStore.CleanupResult finalResult = result;
                final Throwable finalError = error;
                postUi(session, new Runnable() {
                    @Override public void run() {
                        if (finalError != null || finalResult == null) {
                            toast(session.context, "清除失败：" + safeMessage(finalError));
                        } else if (finalResult.failedFiles > 0) {
                            toast(session.context, "清除完成：成功 " + finalResult.deletedFiles
                                    + " 个，失败 " + finalResult.failedFiles + " 个，释放 "
                                    + LocalDataStore.formatBytes(finalResult.freedBytes));
                        } else {
                            toast(session.context, "已清除 " + finalResult.deletedFiles
                                    + " 个文件，释放 " + LocalDataStore.formatBytes(finalResult.freedBytes));
                        }
                        reload(session);
                        if (finalResult != null && finalResult.deletedFiles > 0) {
                            notifyChanged(session);
                        }
                    }
                });
            }
        });
    }

    private static void showRetentionPicker(final PageSession session) {
        if (!session.isAlive() || session.busy.get()) return;
        LocalDataStore.StorageSummary summary = session.currentSummary;
        if (summary == null) return;
        final int currentDays = summary.retentionDays;
        final int[] options = LocalDataStore.RETENTION_OPTIONS;
        String[] labels = new String[options.length];
        int checked = 0;
        for (int i = 0; i < options.length; i++) {
            labels[i] = LocalDataStore.formatRetention(options[i]);
            if (options[i] == currentDays) checked = i;
        }
        Ui.showDialog(new AlertDialog.Builder(session.context)
                .setTitle("记录与诊断保留期")
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        if (which < 0 || which >= options.length) return;
                        int selected = options[which];
                        if (selected == currentDays) return;
                        if (selected == LocalDataStore.RETENTION_FOREVER) {
                            applyRetention(session, selected);
                        } else {
                            confirmRetentionRisk(session, selected);
                        }
                    }
                })
                .setNegativeButton("取消", null));
    }

    private static void confirmRetentionRisk(final PageSession session, final int days) {
        if (!session.isAlive()) return;
        String message = "按文件最后修改时间清理，包含本应用所有账号。\n\n"
                + "保留时长：" + LocalDataStore.formatRetention(days) + "\n"
                + "生效范围：仅「记录」与「诊断」两类本地文件\n"
                + "不受影响：不会自动删除「配置」与「档案」\n\n"
                + "超过 " + days + " 天未修改的记录与诊断文件将被永久删除且不可恢复。确认后立即清理，此后每次打开模块设置时检查。";
        Ui.showDialog(new AlertDialog.Builder(session.context)
                .setTitle("确认启用保留期清理")
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认生效", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        applyRetention(session, days);
                    }
                }));
    }

    private static void applyRetention(final PageSession session, final int days) {
        if (!session.isAlive()) return;
        if (!session.busy.compareAndSet(false, true)) {
            toast(session.context, "正在处理中，请稍候");
            return;
        }
        DataMigration.IO.execute(new Runnable() {
            @Override public void run() {
                LocalDataStore.CleanupResult cleanup = null;
                Throwable error = null;
                try {
                    LocalDataStore.setRetentionDays(session.root, days);
                    if (days > 0) {
                        cleanup = LocalDataStore.enforceRetention(session.root);
                    }
                } catch (Throwable t) {
                    error = t;
                } finally {
                    session.busy.set(false);
                }
                final LocalDataStore.CleanupResult finalCleanup = cleanup;
                final Throwable finalError = error;
                postUi(session, new Runnable() {
                    @Override public void run() {
                        if (finalError != null) {
                            toast(session.context, "保存保留期失败：" + safeMessage(finalError));
                        } else if (days == LocalDataStore.RETENTION_FOREVER) {
                            toast(session.context, "已设为永久保留");
                        } else if (finalCleanup != null && finalCleanup.failedFiles > 0) {
                            toast(session.context, "已设为 " + days + " 天，已清理 " + finalCleanup.deletedFiles
                                    + " 个过期文件，失败 " + finalCleanup.failedFiles + " 个");
                        } else if (finalCleanup != null && finalCleanup.deletedFiles > 0) {
                            toast(session.context, "已设为 " + days + " 天，立即清理 " + finalCleanup.deletedFiles
                                    + " 个过期文件，释放 " + LocalDataStore.formatBytes(finalCleanup.freedBytes));
                        } else {
                            toast(session.context, "已设为 " + days + " 天，暂无过期文件");
                        }
                        reload(session);
                        if (finalError == null) {
                            notifyChanged(session);
                        }
                    }
                });
            }
        });
    }

    private static void postUi(final PageSession session, final Runnable action) {
        DataViews.MAIN.post(new Runnable() {
            @Override public void run() {
                if (!session.isAlive()) return;
                action.run();
            }
        });
    }

    private static void notifyChanged(PageSession session) {
        if (session.onChanged == null || !session.isAlive()) return;
        try { session.onChanged.run(); } catch (Throwable ignored) {}
    }

    private static void toast(Context context, String text) {
        Toast.makeText(context, text, Toast.LENGTH_LONG).show();
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "未知错误";
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    private static final class PageSession {
        final Context context;
        final Activity activity;
        File root;
        final Runnable onChanged;
        final Runnable afterExport = new Runnable() {
            @Override public void run() { reload(PageSession.this); }
        };
        final Runnable afterImport = new Runnable() {
            @Override public void run() { reload(PageSession.this); notifyChanged(PageSession.this); }
        };
        final AtomicBoolean closed = new AtomicBoolean(false);
        final AtomicBoolean busy = new AtomicBoolean(false);
        final AtomicInteger loadGeneration = new AtomicInteger(0);
        final Map<LocalDataStore.Category, Ui.NavRow> categoryRows =
                new EnumMap<LocalDataStore.Category, Ui.NavRow>(LocalDataStore.Category.class);
        TextView totalSizeView;
        TextView totalCountView;
        Ui.NavRow retentionRow;
        Ui.NavRow clearAllRow;
        volatile LocalDataStore.StorageSummary currentSummary;

        PageSession(Context context, Runnable onChanged) {
            this.context = context;
            this.activity = DataMigration.activityOf(context);
            this.onChanged = onChanged;
        }

        boolean isAlive() {
            if (closed.get()) return false;
            if (activity != null && (activity.isFinishing() || activity.isDestroyed())) return false;
            return true;
        }
    }
}
