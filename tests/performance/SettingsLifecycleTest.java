package com.chekayo.feishuantirecall;

import android.content.Context;
import android.view.View;

/** 使用模拟时钟和读写队列，在独立测试包主线程验证设置页的生命周期。 */
final class SettingsLifecycleTest {
    private static int checks;

    static int run(Context context) {
        checks = 0;
        checkArchiveRefreshScheduler();
        checkArchiveSettingsView(context);
        checkTabsReloadLifecycle(context);
        return checks;
    }

    private static void check(boolean result, String name) {
        if (!result) throw new AssertionError(name);
        checks++;
    }

    private static final class FakeTimer implements ArchiveRefreshScheduler.Timer {
        Runnable task;
        long lastDelayMs = -1L;
        int scheduleCount;
        int cancelCount;

        @Override public void schedule(Runnable runnable, long delayMs) {
            task = runnable;
            lastDelayMs = delayMs;
            scheduleCount++;
        }

        @Override public void cancel(Runnable runnable) {
            if (task == runnable) task = null;
            cancelCount++;
        }

        void fire() {
            Runnable current = task;
            task = null;
            if (current != null) current.run();
        }
    }

    private static void checkArchiveRefreshScheduler() {
        final FakeTimer timer = new FakeTimer();
        final java.util.ArrayList<Integer> tokens = new java.util.ArrayList<Integer>();
        final int[] inFlightNow = {0};
        final int[] maxConcurrent = {0};
        final ArchiveRefreshScheduler scheduler = new ArchiveRefreshScheduler(timer, new ArchiveRefreshScheduler.Loader() {
            @Override public void load(int token) {
                tokens.add(Integer.valueOf(token));
                inFlightNow[0]++;
                if (inFlightNow[0] > maxConcurrent[0]) maxConcurrent[0] = inFlightNow[0];
            }
        });

        // 不可见状态下不启动读取，也不挂定时任务。
        scheduler.requestRefresh(false);
        scheduler.requestRefresh(true);
        check(tokens.isEmpty() && timer.task == null, "inactive scheduler ignores refresh requests");

        // 恢复可见仅触发一次读取，重复 setActive(true) 幂等。
        scheduler.setActive(true);
        scheduler.setActive(true);
        check(tokens.size() == 1 && scheduler.isInFlight(), "resume triggers exactly one immediate refresh");

        // 空闲退避：4s -> 8s -> 15s -> 30s -> 30s。
        int t1 = tokens.get(0).intValue();
        check(scheduler.canApply(t1), "active token can update UI");
        inFlightNow[0]--;
        scheduler.finish(t1, true);
        check(timer.task != null && timer.lastDelayMs == 4000L, "first fallback scheduled at 4s");

        long[] expectedIdle = { 8000L, 15000L, 30000L, 30000L };
        for (int i = 0; i < expectedIdle.length; i++) {
            timer.fire();
            int tok = tokens.get(tokens.size() - 1).intValue();
            check(scheduler.canApply(tok), "idle poll token valid");
            inFlightNow[0]--;
            scheduler.finish(tok, false);
            check(timer.task != null && timer.lastDelayMs == expectedIdle[i], "idle backoff step " + i);
        }

        // 数据有变化时重置退避回 4s。
        timer.fire();
        int changedTok = tokens.get(tokens.size() - 1).intValue();
        inFlightNow[0]--;
        scheduler.finish(changedTok, true);
        check(timer.task != null && timer.lastDelayMs == 4000L, "data change resets backoff to 4s");

        // 进行中合并多次刷新请求：后台最多一次读取，结束后仅补刷一次。
        timer.fire();
        int baseCount = tokens.size();
        int inflightTok = tokens.get(baseCount - 1).intValue();
        scheduler.requestRefresh(false);
        scheduler.requestRefresh(false);
        scheduler.requestRefresh(false);
        check(tokens.size() == baseCount && maxConcurrent[0] == 1, "duplicate requests coalesce while in flight");
        check(scheduler.canApply(inflightTok), "non-invalidating request preserves current token");
        inFlightNow[0]--;
        scheduler.finish(inflightTok, false);
        check(tokens.size() == baseCount + 1 && maxConcurrent[0] == 1, "coalesced requests run once after completion");
        int coalescedTok = tokens.get(tokens.size() - 1).intValue();
        inFlightNow[0]--;
        scheduler.finish(coalescedTok, false);
        check(timer.task != null && timer.lastDelayMs == 4000L, "coalesced manual refresh resets backoff");

        // 停止后取消定时任务，且在途结果变为过期、不再更新 UI、不再续约定时任务。
        scheduler.requestRefresh(false);
        int stoppedTok = tokens.get(tokens.size() - 1).intValue();
        scheduler.setActive(false);
        check(timer.task == null && !scheduler.isScheduled(), "stop cancels scheduled fallback timer");
        check(!scheduler.canApply(stoppedTok), "result arriving after stop is rejected");
        inFlightNow[0]--;
        scheduler.finish(stoppedTok, true);
        check(timer.task == null && !scheduler.isScheduled(), "stale completion after stop does not reschedule");

        // 停止后立即恢复（旧读取仍在途）：不并发开第二条读取，旧结果被丢弃后再发起一次新读取。
        scheduler.setActive(true);
        int rapidOld = tokens.get(tokens.size() - 1).intValue();
        int countBeforeBounce = tokens.size();
        scheduler.setActive(false);
        scheduler.setActive(true);
        check(tokens.size() == countBeforeBounce && maxConcurrent[0] == 1,
                "rapid stop-resume keeps single in-flight read");
        check(!scheduler.canApply(rapidOld), "pre-stop token rejected after rapid resume");
        inFlightNow[0]--;
        scheduler.finish(rapidOld, true);
        check(tokens.size() == countBeforeBounce + 1, "fresh read starts immediately once stale read ends");
        int rapidFresh = tokens.get(tokens.size() - 1).intValue();
        check(scheduler.canApply(rapidFresh), "fresh read after rapid resume accepted");
        inFlightNow[0]--;
        scheduler.finish(rapidFresh, false);

        // 保存/切换来源暂停期间：使在途读取过期，恢复后仅刷新一次。
        scheduler.requestRefresh(false);
        int preSaveTok = tokens.get(tokens.size() - 1).intValue();
        scheduler.setPaused(true);
        check(!scheduler.canApply(preSaveTok) && timer.task == null, "pause invalidates in-flight read and stops timer");
        scheduler.requestRefresh(false);
        scheduler.setPaused(false);
        int beforeFinish = tokens.size();
        inFlightNow[0]--;
        scheduler.finish(preSaveTok, true);
        check(tokens.size() == beforeFinish + 1 && maxConcurrent[0] == 1,
                "post-save refresh runs once after invalidated read finishes");
        int postSaveTok = tokens.get(tokens.size() - 1).intValue();
        check(scheduler.canApply(postSaveTok), "post-save token updates UI");
        inFlightNow[0]--;
        scheduler.finish(postSaveTok, true);

        // 强制刷新使旧在途结果失效。
        scheduler.requestRefresh(false);
        int supersededTok = tokens.get(tokens.size() - 1).intValue();
        scheduler.requestRefresh(true);
        check(!scheduler.canApply(supersededTok), "invalidated in-flight token rejected");
        inFlightNow[0]--;
        scheduler.finish(supersededTok, true);
        int freshForcedTok = tokens.get(tokens.size() - 1).intValue();
        check(scheduler.canApply(freshForcedTok), "forced follow-up token accepted");
        inFlightNow[0]--;
        scheduler.finish(freshForcedTok, false);
        scheduler.setActive(false);
        check(maxConcurrent[0] == 1, "scheduler never runs more than one read concurrently");
    }

    private static final class FakeArchiveIo implements ArchiveSettings.Io {
        final java.util.ArrayList<ArchiveSettings.LoadCallback> loads =
                new java.util.ArrayList<ArchiveSettings.LoadCallback>();
        final java.util.ArrayList<ArchiveSettings.SaveCallback> saves =
                new java.util.ArrayList<ArchiveSettings.SaveCallback>();
        int activeLoads;
        int maxConcurrentLoads;
        int totalLoads;
        int totalSaves;
        Boolean lastSaveEnabled;
        Integer lastSaveInterval;

        @Override public void load(String previousRevision, String previousMessageRevision,
                                   ArchiveSettings.LoadCallback callback) {
            totalLoads++;
            activeLoads++;
            if (activeLoads > maxConcurrentLoads) maxConcurrentLoads = activeLoads;
            loads.add(callback);
        }

        @Override public void saveOptions(Boolean enabled, Integer interval,
                                          ArchiveSettings.SaveCallback callback) {
            totalSaves++;
            lastSaveEnabled = enabled;
            lastSaveInterval = interval;
            saves.add(callback);
        }

        void deliverSuccess(ArchiveSettings.Snapshot snapshot) {
            ArchiveSettings.LoadCallback cb = loads.remove(0);
            activeLoads--;
            cb.onSuccess(snapshot);
        }

        void deliverSave(boolean ok, ArchiveOptions persisted) {
            ArchiveSettings.SaveCallback cb = saves.remove(0);
            cb.onDone(ok, persisted);
        }
    }

    private static void checkArchiveSettingsView(Context context) {
        boolean savedResign = Config.resign;
        try {
            Config.resign = true;
            android.widget.LinearLayout parent = new android.widget.LinearLayout(context);
            parent.setOrientation(android.widget.LinearLayout.VERTICAL);
            Ui.NavRow notifications = Ui.navRow(context, "后台消息存档", "正在读取…", Ui.ACCENT, null);
            FakeTimer timer = new FakeTimer();
            FakeArchiveIo io = new FakeArchiveIo();
            ArchiveSettings archive = new ArchiveSettings(context, parent, notifications, true, timer, io);

            check(io.totalLoads == 0 && timer.task == null && !archive.schedule.isEnabled(),
                    "ArchiveSettings stays idle before attach");

            // 进入记录页（同时收到 attach 与 window visible）只触发一次读取。
            archive.watcher.onAttachChanged(true, true);
            archive.watcher.onWindowVisibility(View.VISIBLE);
            check(io.totalLoads == 1, "entering records tab triggers exactly one load");

            ArchiveSettings.Snapshot snap1 = ArchiveSettings.Snapshot.withCounts(
                    new ArchiveOptions(true, 30),
                    "来源 com.ss.android.lark · 账号 1001 · 企业 t1",
                    "on:1", "已启用 · 5 条", "fp-1", 12, 4, 100, 40);
            io.deliverSuccess(snap1);
            check(archive.schedule.control.isChecked() && archive.schedule.isEnabled() && archive.frequency.isEnabled(),
                    "snapshot binds switch and enables archive options");
            check("30 分钟 · 默认 60 分钟".equals(archive.frequency.subtitle.getText().toString()),
                    "snapshot binds frequency subtitle");
            check("来源 com.ss.android.lark · 账号 1001 · 企业 t1".equals(archive.scope.subtitle.getText().toString()),
                    "snapshot binds scope label");
            check("已启用 · 5 条".equals(notifications.subtitle.getText().toString()),
                    "snapshot binds notification count");
            check("12 人（当前账号 4 人）".equals(archive.resigned.subtitle.getText().toString())
                    && "100 人（当前账号 40 人）".equals(archive.profiles.subtitle.getText().toString()),
                    "snapshot binds both archive counts consistently");
            check(timer.task != null && timer.lastDelayMs == 4000L, "visible records tab schedules fallback poll");

            // 切走页面（detach）立即停止定时任务。
            archive.watcher.onAttachChanged(false, false);
            check(timer.task == null && !archive.scheduler.isActive(), "detach stops fallback timer");

            // 返回记录页只刷新一次；期间回后台后过期结果不更新 UI。
            archive.watcher.onAttachChanged(true, true);
            archive.watcher.onWindowVisibility(View.VISIBLE);
            check(io.totalLoads == 2, "re-entering records tab refreshes once");
            archive.setHostForeground(false);
            check(timer.task == null && !archive.scheduler.isActive(), "background stops timer");
            ArchiveSettings.Snapshot staleSnap = ArchiveSettings.Snapshot.withCounts(
                    new ArchiveOptions(false, 90),
                    "来源 stale · 账号 9999 · 企业 bad",
                    "off", "未启用", "fp-stale", 999, 999, 999, 999);
            io.deliverSuccess(staleSnap);
            check(archive.schedule.control.isChecked()
                    && "来源 com.ss.android.lark · 账号 1001 · 企业 t1".equals(archive.scope.subtitle.getText().toString())
                    && "12 人（当前账号 4 人）".equals(archive.resigned.subtitle.getText().toString())
                    && timer.task == null,
                    "stale snapshot after background does not update UI or restart timer");

            // 回前台只刷新一次；View 不可见/失焦也停定时任务。
            archive.setHostForeground(true);
            check(io.totalLoads == 3, "returning foreground refreshes once");
            io.deliverSuccess(ArchiveSettings.Snapshot.withoutCounts(
                    new ArchiveOptions(true, 30),
                    "来源 com.ss.android.lark · 账号 1001 · 企业 t1", "on:1", null));
            check(timer.task != null, "foreground schedules fallback");

            parent.setVisibility(View.GONE);
            archive.watcher.onHierarchyVisibilityChanged();
            check(timer.task == null && !archive.scheduler.isActive(), "hidden container stops timer");
            parent.setVisibility(View.VISIBLE);
            archive.watcher.onHierarchyVisibilityChanged();
            check(io.totalLoads == 4, "restored visibility refreshes once");
            io.deliverSuccess(ArchiveSettings.Snapshot.withoutCounts(
                    new ArchiveOptions(true, 30),
                    "来源 com.ss.android.lark · 账号 1001 · 企业 t1", "on:1", null));

            archive.watcher.onWindowFocus(false);
            check(timer.task == null && !archive.scheduler.isActive(), "losing window focus stops timer");
            archive.watcher.onWindowFocus(true);
            check(io.totalLoads == 5, "regaining window focus refreshes once");
            io.deliverSuccess(ArchiveSettings.Snapshot.withoutCounts(
                    new ArchiveOptions(true, 30),
                    "来源 com.ss.android.lark · 账号 1001 · 企业 t1", "on:1", null));

            // 保存期间离开页面不会丢失写请求；保存失败回滚并恢复可点击以支持重试。
            archive.schedule.performClick();
            check(io.totalSaves == 1 && Boolean.FALSE.equals(io.lastSaveEnabled)
                    && !archive.schedule.isEnabled() && timer.task == null,
                    "toggle save disables rows and pauses polling");
            archive.watcher.onAttachChanged(false, false);
            check(io.saves.size() == 1, "leaving page does not cancel in-flight save");
            io.deliverSave(false, null);
            check(archive.schedule.control.isChecked() && archive.schedule.isEnabled()
                    && io.totalLoads == 5 && timer.task == null,
                    "failed save reverts value and re-enables control without polling offscreen");

            // 回到页面重试保存成功。
            archive.watcher.onAttachChanged(true, true);
            io.deliverSuccess(ArchiveSettings.Snapshot.withoutCounts(
                    new ArchiveOptions(true, 30),
                    "来源 com.ss.android.lark · 账号 1001 · 企业 t1", "on:1", null));
            archive.schedule.performClick();
            check(io.totalSaves == 2, "failed save can be retried");
            io.deliverSave(true, new ArchiveOptions(false, 30));
            check(!archive.schedule.control.isChecked() && archive.schedule.isEnabled()
                    && io.totalLoads == 7,
                    "successful save updates row and triggers immediate refresh");

            // 弹窗关闭后停止定时并丢弃后续结果。
            archive.close();
            check(timer.task == null && !archive.scheduler.isActive(), "close stops scheduler");
            io.deliverSuccess(staleSnap);
            check(!archive.schedule.control.isChecked()
                    && "来源 com.ss.android.lark · 账号 1001 · 企业 t1".equals(archive.scope.subtitle.getText().toString())
                    && timer.task == null,
                    "closed ArchiveSettings discards late results");
            archive.onConfigUpdated();
            archive.setHostForeground(true);
            check(io.totalLoads == 7 && io.maxConcurrentLoads == 1,
                    "closed ArchiveSettings ignores further wakes and kept single concurrency");
        } finally {
            Config.resign = savedResign;
        }
    }

    private static void checkTabsReloadLifecycle(Context context) {
        final java.util.ArrayList<Runnable> workerQueue = new java.util.ArrayList<Runnable>();
        final java.util.ArrayList<Runnable> mainQueue = new java.util.ArrayList<Runnable>();
        final int[] loadCalls = {0};
        SettingsPanel.Tabs.ReloadHost host = new SettingsPanel.Tabs.ReloadHost() {
            @Override public void execute(Runnable task) { workerQueue.add(task); }
            @Override public void load(Context app) { loadCalls[0]++; }
            @Override public void postMain(Runnable task) { mainQueue.add(task); }
        };
        SettingsPanel.Tabs tabs = new SettingsPanel.Tabs(null, host);
        final int[] bindingRuns = {0};
        tabs.bindings.add(new Runnable() {
            @Override public void run() { bindingRuns[0]++; }
        });

        // 连续多次 reload 合并排队，只投递 1 个后台任务，且仅发布最新结果。
        tabs.reload(context);
        tabs.reload(context);
        tabs.reload(context);
        tabs.reload(context);
        check(workerQueue.size() == 1, "duplicate Tabs.reload calls coalesce to single queued task");
        workerQueue.remove(0).run();
        check(loadCalls[0] == 1 && mainQueue.size() == 1,
                "requests before worker starts read and publish exactly once");
        mainQueue.remove(0).run();
        check(bindingRuns[0] == 1, "latest reload publishes bindings once");

        // 过期主线程回调（已被新一轮 reload 取代）不更新 UI。
        tabs.reload(context);
        workerQueue.remove(0).run();
        check(mainQueue.size() == 1, "first reload queued main callback");
        Runnable staleMain = mainQueue.remove(0);
        tabs.reload(context);
        staleMain.run();
        check(bindingRuns[0] == 1, "superseded reload main callback does not update UI");
        workerQueue.remove(0).run();
        mainQueue.remove(0).run();
        check(bindingRuns[0] == 2, "newer reload callback updates UI");

        // 回前台 resumeAndReload 与 ArchiveSettings 联动：先同步配置，再只刷新 ArchiveSettings 一次。
        android.widget.LinearLayout parent = new android.widget.LinearLayout(context);
        Ui.NavRow notifications = Ui.navRow(context, "后台消息存档", "正在读取…", Ui.ACCENT, null);
        FakeTimer timer = new FakeTimer();
        FakeArchiveIo io = new FakeArchiveIo();
        ArchiveSettings archive = new ArchiveSettings(context, parent, notifications, tabs.isArchiveForeground(), timer, io);
        tabs.attachArchive(archive);
        archive.watcher.onAttachChanged(true, true);
        check(io.totalLoads == 1, "attached archive runs initial load once");
        io.deliverSuccess(ArchiveSettings.Snapshot.withoutCounts(
                new ArchiveOptions(false, 60), "当前账号或企业尚未确认", "off", "未启用"));

        tabs.reload(context);
        workerQueue.remove(0).run();
        tabs.setForeground(false);
        mainQueue.remove(0).run();
        check(bindingRuns[0] == 2, "background suppresses queued UI refresh");
        int beforeBackground = loadCalls[0];
        tabs.reload(context);
        while (!workerQueue.isEmpty()) workerQueue.remove(0).run();
        check(loadCalls[0] == beforeBackground && mainQueue.isEmpty(), "background skips new reads");
        check(timer.task == null && !archive.scheduler.isActive(), "Tabs background stops ArchiveSettings");
        tabs.resumeAndReload(context);
        check(io.totalLoads == 1, "resumeAndReload defers ArchiveSettings until config reload finishes");
        workerQueue.remove(0).run();
        mainQueue.remove(0).run();
        check(io.totalLoads == 2, "resumeAndReload wakes ArchiveSettings exactly once");

        tabs.reload(context);
        tabs.setForeground(false);
        int queuedBeforePause = loadCalls[0];
        workerQueue.remove(0).run();
        check(loadCalls[0] == queuedBeforePause && mainQueue.isEmpty(), "pause discards queued reads");
        tabs.setForeground(true);

        // close 后拒绝排队并忽略迟到后台任务与主线程回调。
        tabs.reload(context);
        workerQueue.remove(0).run();
        check(mainQueue.size() == 1, "reload before close posted main callback");
        tabs.reload(context);
        int loadsBeforeClose = loadCalls[0];
        tabs.close();
        tabs.reload(context);
        while (!workerQueue.isEmpty()) workerQueue.remove(0).run();
        while (!mainQueue.isEmpty()) mainQueue.remove(0).run();
        check(loadCalls[0] == loadsBeforeClose && bindingRuns[0] == 3
                && !archive.scheduler.isActive() && timer.task == null,
                "closed Tabs ignores late worker/main reload callbacks and closes ArchiveSettings");
    }
}
