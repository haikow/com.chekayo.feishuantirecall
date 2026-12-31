package com.chekayo.feishuantirecall;

import android.app.AlertDialog;
import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.File;

final class ArchiveSettings implements Runnable, View.OnAttachStateChangeListener {
    private final Context context;
    private final Ui.ToggleRow schedule;
    private final Ui.NavRow frequency;
    private final Ui.NavRow scope;
    private final Ui.NavRow resigned;
    private final Ui.NavRow profiles;
    private final Ui.NavRow notifications;
    private int minutes = ArchiveOptions.DEFAULT_MINUTES;
    private String revision;
    private String messageRevision;
    private boolean loading;
    private boolean saving;

    static void add(Context context, LinearLayout parent, Ui.NavRow notifications) {
        new ArchiveSettings(context, parent, notifications);
    }

    private ArchiveSettings(final Context context, LinearLayout parent, Ui.NavRow notifications) {
        this.context = context;
        this.notifications = notifications;
        schedule = Ui.switchRow(context, "定时更新组织档案", "正在读取…", false, new Ui.OnToggle() {
            @Override public void on(boolean enabled) { save(enabled, null); }
        });
        frequency = Ui.navRow(context, "自动更新频率", "正在读取…", Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View view) { editFrequency(); }
        });
        Ui.setRowEnabled(schedule, false);
        Ui.setRowEnabled(frequency, false);
        scope = Ui.navRow(context, "立即刷新当前组织", "正在读取…", Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View view) { requestRefresh(); }
        });
        resigned = Ui.navRow(context, "离职名单", "正在读取…", Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View view) { ArchiveListPage.showResignedList(context); }
        });
        profiles = Ui.navRow(context, "全员档案", "正在读取…", Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View view) { ArchiveListPage.showAllProfiles(context); }
        });
        parent.addView(schedule);
        addRow(parent, frequency);
        addRow(parent, scope);
        if (Config.MODULE_PKG.equals(context.getPackageName())) {
            addRow(parent, Ui.navRow(context, "档案来源应用", "选择当前查看的来源", Ui.ACCENT,
                    new View.OnClickListener() {
                        @Override public void onClick(View view) { chooseSource(); }
                    }));
        }
        addRow(parent, resigned);
        addRow(parent, profiles);
        scope.addOnAttachStateChangeListener(this);
    }

    private void addRow(LinearLayout parent, View row) {
        parent.addView(Ui.dividerRow(context));
        parent.addView(row);
    }

    @Override public void onViewAttachedToWindow(View view) { refresh(); }
    @Override public void onViewDetachedFromWindow(View view) { DataViews.MAIN.removeCallbacks(this); }

    private void refresh() {
        DataViews.MAIN.removeCallbacks(this);
        if (scope.isAttachedToWindow()) DataViews.MAIN.post(this);
    }

    @Override public void run() {
        if (!scope.isAttachedToWindow()) return;
        DataViews.MAIN.postDelayed(this, 2000);
        if (!scope.isShown() || loading || saving) return;
        loading = true;
        final String previous = revision;
        final String previousMessages = messageRevision;
        DataViews.IO.execute(new Runnable() {
            @Override public void run() {
                try {
                    final ArchiveOptions options = ArchiveRuntime.options(context);
                    final String label = AccountPaths.label(context);
                    File archive = Config.notifarchive ? NotifArchive.resolveArchiveFile() : null;
                    final String stamp = archive == null ? "" :
                            archive.getAbsolutePath() + ":" + archive.lastModified() + ":" + archive.length();
                    final String messages = stamp.equals(previousMessages) ? null :
                            (Config.notifarchive ? "已启用 · " + NotifArchive.count() + " 条" : "未启用");
                    File root = HistoricalArchiveScanner.resolveFilesDir(context);
                    ArchiveScope current = ArchiveRuntime.current(context);
                    final String next = HistoricalArchiveScanner.fingerprint(root, current);
                    final HistoricalArchiveScanner.ScopedData counts = next.equals(previous) ? null :
                            HistoricalArchiveScanner.load(root, current, HistoricalArchiveScanner.SCOPE_ALL);
                    DataViews.MAIN.post(new Runnable() {
                        @Override public void run() {
                            loading = false;
                            if (!scope.isAttachedToWindow() || saving) return;
                            minutes = options.minutes;
                            schedule.bind(options.enabled);
                            Ui.setRowEnabled(schedule, Config.resign);
                            Ui.setRowEnabled(frequency, Config.resign);
                            Ui.textIfChanged(schedule.subtitle, Config.resign ? "仅在飞书运行时更新" : "请先在「功能」开启组织档案");
                            Ui.textIfChanged(frequency.subtitle, minutes + " 分钟 · 默认 60 分钟");
                            Ui.textIfChanged(scope.subtitle, label);
                            if (messages != null) {
                                messageRevision = stamp;
                                Ui.textIfChanged(notifications.subtitle, messages);
                            }
                            if (counts == null) return;
                            revision = next;
                            Ui.textIfChanged(resigned.subtitle, HistoricalArchiveScanner.formatCountSubtitle(
                                    counts.totalResignedCount, counts.currentResignedCount));
                            Ui.textIfChanged(profiles.subtitle, HistoricalArchiveScanner.formatCountSubtitle(
                                    counts.totalProfileCount, counts.currentProfileCount));
                        }
                    });
                } catch (Exception failure) {
                    DataViews.MAIN.post(new Runnable() {
                        @Override public void run() {
                            loading = false;
                            if (scope.isAttachedToWindow()) Ui.textIfChanged(scope.subtitle, "读取失败，正在重试");
                        }
                    });
                }
            }
        });
    }

    private void editFrequency() {
        final EditText input = new EditText(context);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setText(String.valueOf(minutes));
        input.selectAll();
        final AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(context).setTitle("自动更新频率（分钟）")
                .setView(input).setPositiveButton("保存", null).setNegativeButton("取消", null));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                try {
                    int value = Integer.parseInt(input.getText().toString());
                    if (value < 1 || value > ArchiveOptions.MAX_MINUTES) throw new NumberFormatException();
                    save(null, value);
                    dialog.dismiss();
                } catch (NumberFormatException invalid) { input.setError("请输入 1 至 10080 的整数"); }
            }
        });
    }

    private void save(final Boolean enabled, final Integer interval) {
        saving = true;
        Ui.setRowEnabled(schedule, false);
        Ui.setRowEnabled(frequency, false);
        ConfigSync.execute(new Runnable() {
            @Override public void run() {
                try {
                    ArchiveOptions old = ArchiveRuntime.options(context);
                    ArchiveRuntime.saveOptions(context, new ArchiveOptions(enabled == null ? old.enabled : enabled,
                            interval == null ? old.minutes : interval));
                } catch (Exception failure) {
                    notifyResult("设置未同步，请重试");
                } finally {
                    DataViews.MAIN.post(new Runnable() {
                        @Override public void run() { saving = false; refresh(); }
                    });
                }
            }
        });
    }

    private void notifyResult(final String message) {
        DataViews.MAIN.post(new Runnable() {
            @Override public void run() {
                if (scope.isAttachedToWindow()) Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void requestRefresh() {
        ConfigSync.execute(new Runnable() {
            @Override public void run() {
                if (!Config.resign) notifyResult("请先在「功能」开启「组织档案」");
                else if (ArchiveRuntime.current(context) == null) notifyResult("当前账号或企业尚未确认，请先登录并重启飞书");
                else {
                    ArchiveSync.requestRefresh(context);
                    notifyResult("已请求刷新当前组织");
                }
            }
        });
    }

    private void chooseSource() {
        ConfigSync.execute(new Runnable() {
            @Override public void run() {
                final File root = context.getFilesDir();
                final String[] sources = ArchiveScopeStore.sources(root);
                if (sources.length == 0) { notifyResult("请先打开飞书同步当前范围"); return; }
                DataViews.MAIN.post(new Runnable() {
                    @Override public void run() {
                        if (!scope.isAttachedToWindow()) return;
                        Ui.showDialog(new AlertDialog.Builder(context).setTitle("档案来源").setItems(sources,
                                new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface dialog, final int index) {
                                ConfigSync.execute(new Runnable() {
                                    @Override public void run() {
                                        try { ArchiveScopeStore.select(root, sources[index]); }
                                        catch (Exception failure) { notifyResult("切换失败"); }
                                    }
                                });
                            }
                        }));
                    }
                });
            }
        });
    }
}
