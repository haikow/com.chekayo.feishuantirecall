package com.chekayo.feishuantirecall;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.text.InputType;
import android.view.View;
import android.view.ViewParent;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

final class ArchiveSettings {
    static final class Snapshot {
        final ArchiveOptions options;
        final String syncSubtitle;
        final String messageRevision;
        final String messagesSubtitle;
        final String archiveRevision;
        final boolean hasCounts;
        final int totalResignedCount;
        final int currentResignedCount;
        final int totalProfileCount;
        final int currentProfileCount;
        final int unreadEventCount;

        private Snapshot(ArchiveOptions options, String syncSubtitle, String messageRevision,
                         String messagesSubtitle, String archiveRevision, boolean hasCounts,
                         int totalResignedCount, int currentResignedCount,
                         int totalProfileCount, int currentProfileCount,
                         int unreadEventCount) {
            this.options = options;
            this.syncSubtitle = syncSubtitle;
            this.messageRevision = messageRevision;
            this.messagesSubtitle = messagesSubtitle;
            this.archiveRevision = archiveRevision;
            this.hasCounts = hasCounts;
            this.totalResignedCount = totalResignedCount;
            this.currentResignedCount = currentResignedCount;
            this.totalProfileCount = totalProfileCount;
            this.currentProfileCount = currentProfileCount;
            this.unreadEventCount = unreadEventCount;
        }

        static Snapshot withoutCounts(ArchiveOptions options, String syncSubtitle,
                                      String messageRevision, String messagesSubtitle) {
            return new Snapshot(options, syncSubtitle, messageRevision, messagesSubtitle,
                    null, false, 0, -1, 0, -1, 0);
        }

        static Snapshot withCounts(ArchiveOptions options, String syncSubtitle,
                                   String messageRevision, String messagesSubtitle,
                                   String archiveRevision,
                                   int totalResignedCount, int currentResignedCount,
                                   int totalProfileCount, int currentProfileCount,
                                   int unreadEventCount) {
            return new Snapshot(options, syncSubtitle, messageRevision, messagesSubtitle,
                    archiveRevision, true, totalResignedCount, currentResignedCount,
                    totalProfileCount, currentProfileCount, unreadEventCount);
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
        void saveOptions(int minutes, SaveCallback callback);
    }

    private final Context context;
    private final Context appContext;
    private final Io io;
    final Ui.NavRow syncStatus;
    final Ui.NavRow frequency;
    final Ui.NavRow archive;
    final Ui.NavRow notifications;
    final LifecycleWatcher watcher;
    final ArchiveRefreshScheduler scheduler;

    private int minutes = ArchiveOptions.DEFAULT_MINUTES;
    private int unreadEventCount;
    private boolean lastResign;
    private boolean optionsLoaded;
    private boolean lastLoadFailed;
    private String lastSyncSubtitle;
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

        syncStatus = Ui.navRow(context, "组织档案同步", "正在读取…", Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View view) { requestRefresh(); }
        });
        frequency = Ui.navRow(context, "自动更新频率", "正在读取…", Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View view) { editFrequency(); }
        });
        Ui.setRowEnabled(frequency, false);

        archive = Ui.navRow(context, "同事档案", "正在读取…", Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View view) {
                int initialTab = unreadEventCount > 0 ? ArchiveListPage.TAB_EVENTS : ArchiveListPage.TAB_ACTIVE;
                ArchiveListPage.showArchive(context, initialTab);
            }
        });

        parent.addView(syncStatus);
        addRow(parent, frequency);
        if (Config.MODULE_PKG.equals(context.getPackageName())) {
            addRow(parent, Ui.navRow(context, "档案来源应用", "选择当前查看的来源", Ui.ACCENT,
                    new View.OnClickListener() {
                        @Override public void onClick(View view) { chooseSource(); }
                    }));
        }
        addRow(parent, archive);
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
        syncActive();
    }

    void onConfigUpdated() {
        if (closed) return;
        boolean resignEnabled = Config.resign;
        boolean changed = resignEnabled != lastResign;
        lastResign = resignEnabled;
        if (optionsLoaded && savingCount == 0) {
            Ui.setRowEnabled(frequency, resignEnabled);
        }
        if (scheduler.isActive()) {
            scheduler.requestRefresh(changed);
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        attached = false;
        windowVisible = false;
        hostForeground = false;
        scheduler.setActive(false);
    }

    private void syncActive() {
        boolean active = !closed && hostForeground && attached && windowVisible && !focusLost && isHierarchyVisible();
        scheduler.setActive(active);
    }

    private boolean isHierarchyVisible() {
        if (watcher.getVisibility() != View.VISIBLE) return false;
        ViewParent parent = watcher.getParent();
        while (parent instanceof View) {
            if (((View) parent).getVisibility() != View.VISIBLE) return false;
            parent = parent.getParent();
        }
        return true;
    }

    private void startLoad(final int token) {
        io.load(revision, messageRevision, new LoadCallback() {
            @Override public void onSuccess(Snapshot snapshot) {
                if (closed) return;
                boolean changed = false;
                if (scheduler.canApply(token)) {
                    changed = applySnapshot(snapshot);
                }
                scheduler.finish(token, changed);
            }

            @Override public void onFailure() {
                if (closed) return;
                if (scheduler.canApply(token)) {
                    applyFailure();
                }
                scheduler.finish(token, false);
            }
        });
    }

    private boolean applySnapshot(Snapshot snapshot) {
        boolean changed = lastLoadFailed || !optionsLoaded
                || snapshot.options.minutes != minutes
                || !snapshot.syncSubtitle.equals(lastSyncSubtitle)
                || (snapshot.messagesSubtitle != null && !snapshot.messageRevision.equals(messageRevision))
                || snapshot.hasCounts;
        lastLoadFailed = false;
        optionsLoaded = true;
        minutes = snapshot.options.minutes;
        lastResign = Config.resign;
        lastSyncSubtitle = snapshot.syncSubtitle;
        Ui.setRowEnabled(frequency, Config.resign && savingCount == 0);
        Ui.textIfChanged(frequency.subtitle, snapshot.options.formatSummary());
        Ui.textIfChanged(syncStatus.subtitle, snapshot.syncSubtitle);
        if (snapshot.messagesSubtitle != null) {
            messageRevision = snapshot.messageRevision;
            Ui.textIfChanged(notifications.subtitle, snapshot.messagesSubtitle);
        }
        if (snapshot.hasCounts) {
            revision = snapshot.archiveRevision;
            unreadEventCount = snapshot.unreadEventCount;
            Ui.textIfChanged(archive.subtitle, formatArchiveSummary(
                    snapshot.totalProfileCount, snapshot.currentProfileCount,
                    snapshot.totalResignedCount, snapshot.unreadEventCount));
        }
        return changed;
    }

    private void applyFailure() {
        lastLoadFailed = true;
        Ui.textIfChanged(syncStatus.subtitle, "读取失败，正在重试");
        if (optionsLoaded) {
            Ui.setRowEnabled(frequency, Config.resign && savingCount == 0);
        }
    }

    private void editFrequency() {
        if (closed) return;
        final int[] presetValues = { 60, 360, 720, 1440, ArchiveOptions.MANUAL_ONLY, -1 };
        final String[] presetLabels = {
                "每 1 小时", "每 6 小时（默认）", "每 12 小时", "每 24 小时", "仅手动刷新", "自定义分钟…"
        };
        int checked = 5;
        for (int i = 0; i < presetValues.length - 1; i++) {
            if (presetValues[i] == minutes) { checked = i; break; }
        }
        Ui.showDialog(new AlertDialog.Builder(context)
                .setTitle("自动更新频率")
                .setSingleChoiceItems(presetLabels, checked, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        if (closed || which < 0 || which >= presetValues.length) return;
                        int selected = presetValues[which];
                        if (selected == -1) {
                            editCustomFrequency();
                        } else {
                            save(selected);
                        }
                    }
                })
                .setNegativeButton("取消", null));
    }

    private void editCustomFrequency() {
        if (closed) return;
        final EditText input = new EditText(context);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setHint("0 表示仅手动，1–10080 为分钟数");
        input.setText(String.valueOf(minutes));
        input.selectAll();
        final AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(context)
                .setTitle("自定义自动更新频率（分钟）")
                .setView(input)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (closed) { dialog.dismiss(); return; }
                try {
                    int value = Integer.parseInt(input.getText().toString().trim());
                    if (value < ArchiveOptions.MANUAL_ONLY || value > ArchiveOptions.MAX_MINUTES) {
                        throw new NumberFormatException();
                    }
                    save(value);
                    dialog.dismiss();
                } catch (NumberFormatException invalid) {
                    input.setError("请输入 0 至 10080 的整数");
                }
            }
        });
    }

    private void beginSave() {
        if (++savingCount != 1) return;
        scheduler.setPaused(true);
        Ui.setRowEnabled(frequency, false);
    }

    private void endSave() {
        if (--savingCount != 0) return;
        if (!closed && optionsLoaded) {
            Ui.setRowEnabled(frequency, Config.resign);
        }
        scheduler.setPaused(false);
    }

    void save(final int interval) {
        if (closed) return;
        beginSave();
        io.saveOptions(interval, new SaveCallback() {
            @Override public void onDone(boolean saved, ArchiveOptions persisted) {
                if (!saved) showToast("设置未同步，请重试");
                if (saved && persisted != null) {
                    optionsLoaded = true;
                    minutes = persisted.minutes;
                    if (!closed) {
                        Ui.textIfChanged(frequency.subtitle, persisted.formatSummary());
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
                    if (!Config.resign) {
                        notifyResult("请先在「功能」开启「组织档案」");
                    } else if (ArchiveRuntime.current(appContext) == null) {
                        if (Config.MODULE_PKG.equals(appContext.getPackageName())) {
                            ArchiveSync.requestPull(appContext);
                            notifyResult("已请求飞书同步当前范围，请保持飞书在后台运行");
                        } else {
                            notifyResult("当前账号或企业尚未确认，请先登录并重启飞书");
                        }
                    } else {
                        ArchiveSync.requestRefresh(appContext);
                        notifyResult("已触发快路径刷新当前组织");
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
                                new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface dialog, final int index) {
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

    static String formatArchiveSummary(int totalProfiles, int currentProfiles,
                                       int totalResigned, int unreadEvents) {
        if (totalProfiles < 0) return "读取失败，请刷新重试";
        StringBuilder sb = new StringBuilder();
        sb.append(totalProfiles).append(" 人");
        if (currentProfiles >= 0 && currentProfiles < totalProfiles) {
            sb.append("（当前 ").append(currentProfiles).append("）");
        }
        sb.append(" · 离职 ").append(Math.max(0, totalResigned));
        if (unreadEvents > 0) {
            sb.append(" · ").append(unreadEvents).append(" 条未读动态");
        }
        return sb.toString();
    }

    static String formatSyncSubtitle(ArchiveScope current, JSONObject meta, boolean isModule, boolean resignEnabled) {
        if (!resignEnabled) return "组织档案未开启（请在「功能」开启）";
        if (current == null) {
            return isModule ? "尚未从飞书同步当前范围 · 点击拉取" : "当前账号或企业尚未确认";
        }
        if (meta == null || meta.length() == 0) {
            return isModule ? "等待飞书推送副本 · 点击立即拉取" : "尚未采集 · 点击立即刷新";
        }
        String phase = meta.optString("phase", "idle");
        boolean baseline = meta.optBoolean("baselineComplete", false);
        int deptDone = meta.optInt("departments_done", 0);
        int deptTotal = meta.optInt("departments_total", 0);
        int roster = meta.optInt("roster_count", 0);
        int basicDone = meta.optInt("basic_done", 0);
        int basicTotal = meta.optInt("basic_total", 0);
        int detailsDone = meta.optInt("details_done", 0);
        int detailsTotal = meta.optInt("details_total", 0);
        long lastFast = meta.optLong("lastFastPathAt", meta.optLong("lastSuccess", 0));

        if ("fast_departments".equals(phase)) {
            if (deptTotal > 0) {
                return "正在扫描部门（" + deptDone + "/" + deptTotal + " 页 · " + roster + " 人）";
            }
            return "正在启动部门扫描…";
        }
        if ("fast_basic".equals(phase)) {
            return "正在核验成员状态（" + basicDone + "/" + basicTotal + "）";
        }
        if ("slow_details".equals(phase)) {
            String base = baseline ? "花名册已就绪 · 补全详情" : "正在补全详情";
            if (detailsTotal > 0) return base + "（" + detailsDone + "/" + detailsTotal + "）· 点击刷新";
            return base + "…";
        }
        StringBuilder sb = new StringBuilder();
        if (lastFast > 0) {
            sb.append("上次更新 ").append(formatShortTime(lastFast));
        } else {
            sb.append("等待首次同步");
        }
        sb.append(baseline ? " · 基线就绪" : " · 待建基线");
        if (detailsTotal > 0) {
            sb.append(" · 详情 ").append(detailsDone).append("/").append(detailsTotal);
        }
        sb.append(" · 点击刷新");
        return sb.toString();
    }

    private static String formatShortTime(long millis) {
        try {
            return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(millis));
        } catch (Throwable ignored) {
            return "?";
        }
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
                        File archiveFile = notifEnabled ? NotifArchive.resolveArchiveFile() : null;
                        final String stamp = !notifEnabled ? "off" : (archiveFile == null ? "on:none" :
                                "on:" + archiveFile.getAbsolutePath() + ":" + archiveFile.lastModified() + ":" + archiveFile.length());
                        final String messages = stamp.equals(previousMessageRevision) ? null :
                                (notifEnabled ? "已启用 · " + NotifArchive.count() + " 条" : "未启用");

                        File root = HistoricalArchiveScanner.resolveFilesDir(app);
                        ArchiveScope current = ArchiveRuntime.current(app);
                        JSONObject meta = null;
                        int unread = 0;
                        long metaStamp = 0;
                        long eventsStamp = 0;
                        if (current != null) {
                            File scopeDir = current.directory(root);
                            File metaFile = new File(scopeDir, "archive_sync_meta.json");
                            if (metaFile.isFile()) {
                                metaStamp = metaFile.lastModified() ^ metaFile.length();
                                meta = ArchiveScopeStore.read(metaFile);
                            }
                            File evFile = new File(scopeDir, "employment_events.json");
                            if (evFile.isFile()) {
                                eventsStamp = evFile.lastModified() ^ evFile.length();
                            }
                            synchronized (Config.PROFILES_LOCK) {
                                unread = EmploymentEvents.pendingSummary(scopeDir).total;
                            }
                        }
                        final boolean isModule = Config.MODULE_PKG.equals(app.getPackageName());
                        final String syncText = formatSyncSubtitle(current, meta, isModule, Config.resign);
                        final String next = HistoricalArchiveScanner.fingerprint(root, current)
                                + "|m=" + metaStamp + "|e=" + eventsStamp + "|u=" + unread;
                        final HistoricalArchiveScanner.ScopedData counts = next.equals(previousRevision) ? null :
                                HistoricalArchiveScanner.load(root, current, HistoricalArchiveScanner.SCOPE_ALL);
                        final int unreadFinal = unread;
                        final Snapshot snapshot = counts == null
                                ? Snapshot.withoutCounts(options, syncText, stamp, messages)
                                : Snapshot.withCounts(options, syncText, stamp, messages, next,
                                        counts.totalResignedCount, counts.currentResignedCount,
                                        counts.totalProfileCount, counts.currentProfileCount,
                                        unreadFinal);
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

        @Override public void saveOptions(final int interval, final SaveCallback callback) {
            ConfigSync.execute(new Runnable() {
                @Override public void run() {
                    boolean ok = false;
                    ArchiveOptions next = null;
                    try {
                        next = new ArchiveOptions(interval);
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
