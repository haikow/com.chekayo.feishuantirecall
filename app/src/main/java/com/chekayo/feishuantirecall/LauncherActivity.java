package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;

/**
 * 模块桌面入口：全屏设置页（非对话框）。
 * 核心逻辑在飞书进程内运行；此处提供配置开关、数据迁移与系统入口。
 * 配置经 Config 与飞书对齐；同事档案副本见 ConfigProvider.putFile / ArchiveSync。
 */
public class LauncherActivity extends Activity {
    private SettingsPanel.Tabs tabs;

    private android.content.BroadcastReceiver configReceiver;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile boolean resumed;
    private volatile int lifecycleEpoch;
    private boolean skipNextResumeRefresh;
    private final java.util.concurrent.atomic.AtomicBoolean pullInFlight =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!isLifecycleActive()) return;
            refreshPage();
        }
    };

    private int archivePullAttempt;
    private int archivePullEpoch;
    private final Runnable pullArchives = new Runnable() {
        @Override public void run() {
            if (!isLifecycleActive() || archivePullEpoch != lifecycleEpoch) return;
            final int epoch = lifecycleEpoch;
            final android.content.Context app = getApplicationContext();
            if (pullInFlight.compareAndSet(false, true)) {
                ConfigSync.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            if (!resumed || epoch != lifecycleEpoch) return;
                            ArchiveSync.requestPull(app);
                        } finally {
                            pullInFlight.set(false);
                        }
                    }
                });
            }
            archivePullAttempt++;
            if (archivePullAttempt < 3) ui.postDelayed(this, archivePullAttempt == 1 ? 2000 : 5000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        tabs = new SettingsPanel.Tabs(savedInstanceState);
        getWindow().setStatusBarColor(Ui.bg(this));
        getWindow().setNavigationBarColor(Ui.bg(this));
        if (Build.VERSION.SDK_INT >= 23) getWindow().getDecorView().setSystemUiVisibility(
                Ui.isNight(this) ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0));
        Config.setContext(this);
        configReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, Intent i) {
                if (i == null || !Config.ACTION_SYNC.equals(i.getAction())) return;
                if (!isLifecycleActive()) return;
                ui.removeCallbacks(refresh);
                ui.postDelayed(refresh, 250);
            }
        };
        android.content.IntentFilter configFilter = new android.content.IntentFilter(Config.ACTION_SYNC);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(configReceiver, configFilter, android.content.Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(configReceiver, configFilter);
        }
        DepartureBanner.install(getApplication());

        FrameLayout host = new FrameLayout(this);
        host.setBackgroundColor(Ui.bg(this));
        if (Build.VERSION.SDK_INT >= 20) {
            host.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int left;
                    int top;
                    int right;
                    int bottom;
                    if (Build.VERSION.SDK_INT >= 30) {
                        android.graphics.Insets bars = insets.getInsets(
                                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                        left = bars.left;
                        top = bars.top;
                        right = bars.right;
                        bottom = bars.bottom;
                    } else {
                        left = insets.getSystemWindowInsetLeft();
                        top = insets.getSystemWindowInsetTop();
                        right = insets.getSystemWindowInsetRight();
                        bottom = insets.getSystemWindowInsetBottom();
                    }
                    v.setPadding(left, top, right, bottom);
                    return insets;
                }
            });
        }
        host.addView(SettingsPanel.buildStandalonePage(this, tabs),
                new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(host);
        if (Build.VERSION.SDK_INT >= 20) {
            host.requestApplyInsets();
        }
        skipNextResumeRefresh = true;
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        tabs.save(outState);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        DataMigration.handleActivityResult(this, requestCode, resultCode, data);
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        lifecycleEpoch++;
        cancelScheduledWork();
        if (skipNextResumeRefresh) {
            skipNextResumeRefresh = false;
            tabs.setForeground(true);
        } else {
            tabs.resumeAndReload(this);
        }
        // 前台已具备接收条件；启动阶段被系统拦截的推送在这里重新拉取。
        archivePullAttempt = 0;
        archivePullEpoch = lifecycleEpoch;
        ui.post(pullArchives);
    }

    @Override protected void onPause() {
        resumed = false;
        lifecycleEpoch++;
        cancelScheduledWork();
        tabs.setForeground(false);
        super.onPause();
    }

    private boolean isLifecycleActive() {
        return resumed && !isFinishing() && !isDestroyed();
    }

    private void cancelScheduledWork() {
        ui.removeCallbacks(refresh);
        ui.removeCallbacks(pullArchives);
    }

    private void refreshPage() {
        if (!isLifecycleActive()) return;
        tabs.reload(this);
    }

    @Override
    protected void onDestroy() {
        resumed = false;
        lifecycleEpoch++;
        cancelScheduledWork();
        tabs.close();
        if (configReceiver != null) {
            try { unregisterReceiver(configReceiver); } catch (Throwable ignored) { }
            configReceiver = null;
        }
        super.onDestroy();
    }
}
