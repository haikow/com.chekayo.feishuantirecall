package com.chekayo.feishuantirecall;

/**
 * 可见期间按需刷新与空闲退避调度器（主线程单线程驱动）：
 * 1) 后台同一时刻最多一次读取；
 * 2) 进行中或暂停期间收到的多次刷新请求合并为最多一次后续读取；
 * 3) 停止、暂停或强制失效时递增代数，过期结果不会更新 UI；
 * 4) 页面不可见时立即取消定时兜底，恢复可见时仅触发一次刷新。
 */
final class ArchiveRefreshScheduler {
    private static final long[] DELAYS_MS = { 4000L, 8000L, 15000L, 30000L };

    interface Timer {
        void schedule(Runnable task, long delayMs);
        void cancel(Runnable task);
    }

    interface Loader {
        void load(int token);
    }

    static final Timer MAIN_TIMER = new Timer() {
        @Override public void schedule(Runnable task, long delayMs) {
            DataViews.MAIN.removeCallbacks(task);
            DataViews.MAIN.postDelayed(task, delayMs);
        }

        @Override public void cancel(Runnable task) {
            DataViews.MAIN.removeCallbacks(task);
        }
    };

    private final Timer timer;
    private final Loader loader;
    private final Runnable pollTask = new Runnable() {
        @Override public void run() {
            scheduled = false;
            if (active && !paused && !inFlight) startLoad();
        }
    };
    private boolean active;
    private boolean paused;
    private boolean inFlight;
    private boolean pending;
    private boolean scheduled;
    private int generation;
    private int activeToken;
    private int nextDelayIndex;

    ArchiveRefreshScheduler(Timer timer, Loader loader) {
        this.timer = timer;
        this.loader = loader;
    }

    void setActive(boolean value) {
        if (active == value) return;
        active = value;
        updateVisibility();
    }

    void setPaused(boolean value) {
        if (paused == value) return;
        paused = value;
        updateVisibility();
    }

    private void updateVisibility() {
        if (active && !paused) {
            requestRefresh(true);
        } else {
            cancelTimer();
            pending = false;
            generation++;
        }
    }

    void requestRefresh(boolean invalidateInFlight) {
        if (!active || paused) return;
        cancelTimer();
        nextDelayIndex = 0;
        if (inFlight) {
            pending = true;
            if (invalidateInFlight) generation++;
        } else {
            startLoad();
        }
    }

    boolean canApply(int token) {
        return active && !paused && inFlight && token == activeToken && token == generation;
    }

    void finish(int token, boolean changed) {
        if (!inFlight || token != activeToken) return;
        inFlight = false;
        if (!active || paused) return;
        if (pending) {
            pending = false;
            startLoad();
            return;
        }
        if (changed) nextDelayIndex = 0;
        scheduled = true;
        timer.schedule(pollTask, DELAYS_MS[nextDelayIndex]);
        if (nextDelayIndex + 1 < DELAYS_MS.length) nextDelayIndex++;
    }

    boolean isActive() { return active; }
    boolean isInFlight() { return inFlight; }
    boolean isScheduled() { return scheduled; }

    private void startLoad() {
        inFlight = true;
        activeToken = ++generation;
        loader.load(activeToken);
    }

    private void cancelTimer() {
        if (scheduled) timer.cancel(pollTask);
        scheduled = false;
    }
}
