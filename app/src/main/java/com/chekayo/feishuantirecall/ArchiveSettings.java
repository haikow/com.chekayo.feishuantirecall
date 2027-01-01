package com.chekayo.feishuantirecall;

import android.app.AlertDialog;
import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.view.ViewParent;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.File;

final class ArchiveSettings {
    static final class Snapshot {
        final ArchiveOptions options;
        final String scopeLabel;
        final String messageRevision;
        final String messagesSubtitle;
        final String archiveRevision;
        final boolean hasCounts;
        final int totalResignedCount;
        final int currentResignedCount;
        final int totalProfileCount;
        final int currentProfileCount;

        private Snapshot(ArchiveOptions options, String scopeLabel, String messageRevision,
                         String messagesSubtitle, String archiveRevision, boolean hasCounts,
                         int totalResignedCount, int currentResignedCount,
                         int totalProfileCount, int currentProfileCount) {
            this.options = options;
            this.scopeLabel = scopeLabel;
            this.messageRevision = messageRevision;
            this.messagesSubtitle = messagesSubtitle;
            this.archiveRevision = archiveRevision;
            this.hasCounts = hasCounts;
            this.totalResignedCount = totalResignedCount;
            this.currentResignedCount = currentResignedCount;
            this.totalProfileCount = totalProfileCount;
            this.currentProfileCount = currentProfileCount;
        }

        static Snapshot withoutCounts(ArchiveOptions options, String scopeLabel,
                                      String messageRevision, String messagesSubtitle) {
            return new Snapshot(options, scopeLabel, messageRevision, messagesSubtitle,
                    null, false, 0, -1, 0, -1);
        }

        static Snapshot withCounts(ArchiveOptions options, String scopeLabel,
                                   String messageRevision, String messagesSubtitle,
                                   String archiveRevision,
                                   int totalResignedCount, int currentResignedCount,
                                   int totalProfileCount, int currentProfileCount) {
            return new Snapshot(options, scopeLabel, messageRevision, messagesSubtitle,
                    archiveRevision, true, totalResignedCount, currentResignedCount,
                    totalProfileCount, currentProfileCount);
        }
    }

    interface LoadCallback {
        void onSuccess(Snapshot snapshot);
        void onFailure();
    }

    interface SaveCallback {
        void onDone(boolean saved, ArchiveOptions persisted);
    }

    interface Io {
        void load(String previousRevision, String previousMessageRevision, LoadCallback callback);
        void saveOptions(Boolean enabled, Integer interval, SaveCallback callback);
    }

    private final Context context;
    private final Context appContext;
    private final Io io;
    final Ui.ToggleRow schedule;
    final Ui.NavRow frequency;
    final Ui.NavRow scope;
    final Ui.NavRow resigned;
    final Ui.NavRow profiles;
    final Ui.NavRow notifications;
    final LifecycleWatcher watcher;
    final ArchiveRefreshScheduler scheduler;

    private int minutes = ArchiveOptions.DEFAULT_MINUTES;
    private boolean lastEnabled;
    private boolean lastResign;
    private boolean optionsLoaded;
    private boolean lastLoadFailed;
    private String lastScopeLabel;
    private String revision;
    private String messageRevision;
    private int savingCount;
    private boolean hostForeground;
    private boolean attached;
    private boolean windowVisible;
    private boolean focusLost;
    private boolean closed;

    static ArchiveSettings add(Context context, LinearLayout parent, Ui.NavRow notifications,
                               boolean hostForeground) {
        return new ArchiveSettings(context, parent, notifications, hostForeground,
                ArchiveRefreshScheduler.MAIN_TIMER, null);
    }

    ArchiveSettings(final Context context, LinearLayout parent, Ui.NavRow notifications,
                    boolean hostForeground, ArchiveRefreshScheduler.Timer timer, Io customIo) {
        this.context = context;
        Context app = context.getApplicationContext();
        this.appContext = app != null ? app : context;
        this.notifications = notifications;
        this.hostForeground = hostForeground;
        this.io = customIo != null ? customIo : new DefaultIo(this.appContext);
        this.scheduler = new ArchiveRefreshScheduler(
                timer != null ? timer : ArchiveRefreshScheduler.MAIN_TIMER,
                new ArchiveRefreshScheduler.Loader() {
                    @Override public void load(final int token) {
                        startLoad(token);
                    }
                });

        schedule = Ui.switchRow(context, "定时更新组织档案", "正在读取…", false, new Ui.OnToggle() {
            @Override public void on(boolean enabled) { save(Boolean.valueOf(enabled), null); }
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
        watcher = new LifecycleWatcher(context);
        parent.addView(watcher, new LinearLayout.LayoutParams(0, 0));
    }

    private void addRow(LinearLayout parent, View row) {
        parent.addView(Ui.dividerRow(context));
        parent.addView(row);
    }

    void setHostForeground(boolean foreground) {
        if (closed) return;
        hostForeground = foreground;
        if (!foreground) focusLost = false;
        syncActive();
    }

    void onConfigUpdated() {
        if (closed) return;
        scheduler.requestRefresh(true);
    }

    void close() {
        if (closed) return;
        closed = true;
        focusLost = false;
        scheduler.setActive(false);
    }

    private void syncActive() {
        boolean visible = !closed && hostForeground && attached && windowVisible
                && !focusLost && isViewHierarchyVisible(scope);
        scheduler.setActive(visible);
    }

    private static boolean isViewHierarchyVisible(View view) {
        View current = view;
        while (current != null) {
            if (current.getVisibility() != View.VISIBLE) return false;
            ViewParent parent = current.getParent();
            if (!(parent instanceof View)) return true;
            current = (View) parent;
        }
        return false;
    }

    private void startLoad(final int token) {
        io.load(revision, messageRevision, new LoadCallback() {
            @Override public void onSuccess(Snapshot snapshot) {
                boolean changed = false;
                if (scheduler.canApply(token) && snapshot != null) {
                    changed = applySnapshot(snapshot);
                }
                scheduler.finish(token, changed);
            }

            @Override public void onFailure() {
                if (scheduler.canApply(token)) {
                    applyFailure();
                }
                scheduler.finish(token, false);
            }
        });
    }

    private boolean applySnapshot(Snapshot snapshot) {
        boolean resignEnabled = Config.resign;
        boolean changed = !optionsLoaded
                || lastLoadFailed
                || lastEnabled != snapshot.options.enabled
                || minutes != snapshot.options.minutes
                || lastResign != resignEnabled
                || !snapshot.scopeLabel.equals(lastScopeLabel);
        optionsLoaded = true;
        lastLoadFailed = false;
        lastEnabled = snapshot.options.enabled;
        minutes = snapshot.options.minutes;
        lastResign = resignEnabled;
        lastScopeLabel = snapshot.scopeLabel;

        schedule.bind(snapshot.options.enabled);
        Ui.setRowEnabled(schedule, resignEnabled);
        Ui.setRowEnabled(frequency, resignEnabled);
        Ui.textIfChanged(schedule.subtitle, resignEnabled ? "仅在飞书运行时更新" : "请先在「功能」开启组织档案");
        Ui.textIfChanged(frequency.subtitle, minutes + " 分钟 · 默认 60 分钟");
        Ui.textIfChanged(scope.subtitle, snapshot.scopeLabel);
        if (snapshot.messagesSubtitle != null) {
            changed = true;
            messageRevision = snapshot.messageRevision;
            Ui.textIfChanged(notifications.subtitle, snapshot.messagesSubtitle);
        }
        if (snapshot.hasCounts) {
            changed = true;
            revision = snapshot.archiveRevision;
            Ui.textIfChanged(resigned.subtitle, HistoricalArchiveScanner.formatCountSubtitle(
                    snapshot.totalResignedCount, snapshot.currentResignedCount));
            Ui.textIfChanged(profiles.subtitle, HistoricalArchiveScanner.formatCountSubtitle(
                    snapshot.totalProfileCount, snapshot.currentProfileCount));
        }
        return changed;
    }

    private void applyFailure() {
        lastLoadFailed = true;
        Ui.textIfChanged(scope.subtitle, "读取失败，正在重试");
        if (optionsLoaded) {
            Ui.setRowEnabled(schedule, Config.resign);
            Ui.setRowEnabled(frequency, Config.resign);
        }
    }

    private void editFrequency() {
        if (closed) return;
        final EditText input = new EditText(context);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setText(String.valueOf(minutes));
        input.selectAll();
        final AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(context).setTitle("自动更新频率（分钟）")
                .setView(input).setPositiveButton("保存", null).setNegativeButton("取消", null));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (closed) { dialog.dismiss(); return; }
                try {
                    int value = Integer.parseInt(input.getText().toString());
                    if (value < 1 || value > ArchiveOptions.MAX_MINUTES) throw new NumberFormatException();
                    save(null, Integer.valueOf(value));
                    dialog.dismiss();
                } catch (NumberFormatException invalid) { input.setError("请输入 1 至 10080 的整数"); }
            }
        });
    }

    private void beginSave() {
        if (++savingCount != 1) return;
        scheduler.setPaused(true);
        Ui.setRowEnabled(schedule, false);
        Ui.setRowEnabled(frequency, false);
    }

    private void endSave() {
        if (--savingCount != 0) return;
        if (!closed && optionsLoaded) {
            schedule.bind(lastEnabled);
            Ui.setRowEnabled(schedule, Config.resign);
            Ui.setRowEnabled(frequency, Config.resign);
        }
        scheduler.setPaused(false);
    }

    private void save(final Boolean enabled, final Integer interval) {
        if (closed) return;
        beginSave();
        io.saveOptions(enabled, interval, new SaveCallback() {
            @Override public void onDone(boolean saved, ArchiveOptions persisted) {
                if (!saved) showToast("设置未同步，请重试");
                if (saved && persisted != null) {
                    optionsLoaded = true;
                    lastEnabled = persisted.enabled;
                    minutes = persisted.minutes;
                    if (!closed) {
                        Ui.textIfChanged(frequency.subtitle, minutes + " 分钟 · 默认 60 分钟");
                    }
                }
                endSave();
            }
        });
    }

    private void showToast(final String message) {
        if (!closed && attached) {
            try { Toast.makeText(context, message, Toast.LENGTH_SHORT).show(); }
            catch (Throwable ignored) { }
        }
    }

    private void notifyResult(final String message) {
        DataViews.MAIN.post(new Runnable() {
            @Override public void run() { showToast(message); }
        });
    }

    private void requestRefresh() {
        ConfigSync.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (!Config.resign) notifyResult("请先在「功能」开启「组织档案」");
                    else if (ArchiveRuntime.current(appContext) == null) notifyResult("当前账号或企业尚未确认，请先登录并重启飞书");
                    else {
                        ArchiveSync.requestRefresh(appContext);
                        notifyResult("已请求刷新当前组织");
                    }
                } finally {
                    DataViews.MAIN.post(new Runnable() {
                        @Override public void run() {
                            if (!closed) scheduler.requestRefresh(true);
                        }
                    });
                }
            }
        });
    }

    private void chooseSource() {
        ConfigSync.execute(new Runnable() {
            @Override public void run() {
                final File root = appContext.getFilesDir();
                final String[] sources = ArchiveScopeStore.sources(root);
                if (sources.length == 0) { notifyResult("请先打开飞书同步当前范围"); return; }
                DataViews.MAIN.post(new Runnable() {
                    @Override public void run() {
                        if (closed || !scheduler.isActive()) return;
                        Ui.showDialog(new AlertDialog.Builder(context).setTitle("档案来源").setItems(sources,
                                new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface dialog, final int index) {
                                selectSource(root, sources[index]);
                            }
                        }));
                    }
                });
            }
        });
    }

    private void selectSource(final File root, final String source) {
        if (closed) return;
        beginSave();
        ConfigSync.execute(new Runnable() {
            @Override public void run() {
                try {
                    ArchiveScopeStore.select(root, source);
                } catch (Exception failure) {
                    notifyResult("切换失败");
                } finally {
                    DataViews.MAIN.post(new Runnable() {
                        @Override public void run() { endSave(); }
                    });
                }
            }
        });
    }

    private static String scopeLabel(ArchiveScope current) {
        if (current == null) return "当前账号或企业尚未确认";
        return "来源 " + current.source + " · 账号 " + current.account + " · 企业 " + current.tenant;
    }

    private static final class DefaultIo implements Io {
        private final Context app;

        DefaultIo(Context app) {
            this.app = app;
        }

        @Override public void load(final String previousRevision, final String previousMessageRevision,
                                   final LoadCallback callback) {
            DataViews.IO.execute(new Runnable() {
                @Override public void run() {
                    try {
                        final ArchiveOptions options = ArchiveRuntime.options(app);
                        final boolean notifEnabled = Config.notifarchive;
                        File archive = notifEnabled ? NotifArchive.resolveArchiveFile() : null;
                        final String stamp = !notifEnabled ? "off" : (archive == null ? "on:none" :
                                "on:" + archive.getAbsolutePath() + ":" + archive.lastModified() + ":" + archive.length());
                        final String messages = stamp.equals(previousMessageRevision) ? null :
                                (notifEnabled ? "已启用 · " + NotifArchive.count() + " 条" : "未启用");
                        File root = HistoricalArchiveScanner.resolveFilesDir(app);
                        ArchiveScope current = ArchiveRuntime.current(app);
                        final String label = scopeLabel(current);
                        final String next = HistoricalArchiveScanner.fingerprint(root, current);
                        final HistoricalArchiveScanner.ScopedData counts = next.equals(previousRevision) ? null :
                                HistoricalArchiveScanner.load(root, current, HistoricalArchiveScanner.SCOPE_ALL);
                        final Snapshot snapshot = counts == null
                                ? Snapshot.withoutCounts(options, label, stamp, messages)
                                : Snapshot.withCounts(options, label, stamp, messages, next,
                                        counts.totalResignedCount, counts.currentResignedCount,
                                        counts.totalProfileCount, counts.currentProfileCount);
                        DataViews.MAIN.post(new Runnable() {
                            @Override public void run() { callback.onSuccess(snapshot); }
                        });
                    } catch (Exception failure) {
                        DataViews.MAIN.post(new Runnable() {
                            @Override public void run() { callback.onFailure(); }
                        });
                    }
                }
            });
        }

        @Override public void saveOptions(final Boolean enabled, final Integer interval,
                                          final SaveCallback callback) {
            ConfigSync.execute(new Runnable() {
                @Override public void run() {
                    boolean ok = false;
                    ArchiveOptions next = null;
                    try {
                        ArchiveOptions old = ArchiveRuntime.options(app);
                        next = new ArchiveOptions(
                                enabled == null ? old.enabled : enabled.booleanValue(),
                                interval == null ? old.minutes : interval.intValue());
                        ArchiveRuntime.saveOptions(app, next);
                        ok = true;
                    } catch (Exception ignored) { }
                    final boolean saved = ok;
                    final ArchiveOptions persisted = next;
                    DataViews.MAIN.post(new Runnable() {
                        @Override public void run() { callback.onDone(saved, persisted); }
                    });
                }
            });
        }
    }

    final class LifecycleWatcher extends View {
        LifecycleWatcher(Context context) {
            super(context);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void onAttachChanged(boolean isAttached, boolean isWindowVisible) {
            attached = isAttached;
            windowVisible = isAttached && isWindowVisible;
            focusLost = false;
            syncActive();
        }

        void onWindowVisibility(int visibility) {
            windowVisible = visibility == View.VISIBLE;
            if (!windowVisible) focusLost = false;
            syncActive();
        }

        void onHierarchyVisibilityChanged() {
            syncActive();
        }

        void onWindowFocus(boolean hasWindowFocus) {
            focusLost = !hasWindowFocus;
            syncActive();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            onAttachChanged(true, getWindowVisibility() == View.VISIBLE);
        }

        @Override protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            onAttachChanged(false, false);
        }

        @Override protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            onWindowVisibility(visibility);
        }

        @Override protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            onHierarchyVisibilityChanged();
        }

        @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
            super.onWindowFocusChanged(hasWindowFocus);
            onWindowFocus(hasWindowFocus);
        }
    }
}
