package com.chekayo.feishuantirecall;

import android.content.Context;
import android.content.Intent;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class ConfigSync {
    private static final ScheduledExecutorService WORKER =
            Executors.newSingleThreadScheduledExecutor(new java.util.concurrent.ThreadFactory() {
                @Override public Thread newThread(Runnable task) {
                    Thread thread = new Thread(task, "FeishuKit-settings");
                    thread.setDaemon(true);
                    return thread;
                }
            });
    private static final AtomicBoolean broadcastPending = new AtomicBoolean();
    private static final AtomicBoolean syncQueued = new AtomicBoolean();
    private static boolean polling;

    private ConfigSync() { }

    static void execute(Runnable action) {
        WORKER.execute(action);
    }

    static void broadcast(Context context) {
        if (context == null || !broadcastPending.compareAndSet(false, true)) return;
        WORKER.schedule(new Runnable() {
            @Override public void run() {
                broadcastPending.set(false);
                for (String pkg : Config.knownHostPackages()) {
                    if (!pkg.equals(context.getPackageName())) sendTo(context, pkg);
                }
            }
        }, 100, TimeUnit.MILLISECONDS);
    }

    static void sendTo(Context c, String pkg) {
        try {
            Intent i = new Intent(Config.ACTION_SYNC);
            i.setPackage(pkg);
            c.sendBroadcast(i);
        } catch (Throwable ignored) {}
    }

    static void requestSync() {
        if (!syncQueued.compareAndSet(false, true)) return;
        WORKER.execute(new Runnable() {
            @Override public void run() {
                try { Config.syncWithProvider(); }
                finally { syncQueued.set(false); }
            }
        });
    }

    static synchronized void startPolling(Context context) {
        if (polling || context == null || Config.MODULE_PKG.equals(context.getPackageName())) return;
        polling = true;
        WORKER.scheduleWithFixedDelay(new Runnable() {
            @Override public void run() { Config.syncWithProvider(); }
        }, 2, 10, TimeUnit.SECONDS);
    }
}
