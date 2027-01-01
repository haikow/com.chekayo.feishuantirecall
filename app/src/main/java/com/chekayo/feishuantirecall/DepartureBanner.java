package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/** 前台顶部横幅汇总所有未读组织动态（离职/调岗/入职），点击直达动态页，不在通知或日志展示人员资料。 */
final class DepartureBanner {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final java.util.concurrent.ExecutorService IO = Executors.newSingleThreadExecutor(new ThreadFactory() {
        public Thread newThread(Runnable task) {
            Thread t = new Thread(task, "archive-departure-banner");
            t.setDaemon(true);
            return t;
        }
    });
    private static WeakReference<Activity> foreground = new WeakReference<Activity>(null);
    private static View shown;
    private static boolean installed, busy;
    private static String shownKey = "";
    private static final Runnable POLL = new Runnable() {
        public void run() {
            inspect();
            if (foreground.get() != null) MAIN.postDelayed(this, 2000);
        }
    };

    static synchronized void install(Application application) {
        if (installed) return;
        installed = true;
        application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            public void onActivityCreated(Activity a, Bundle b) { }
            public void onActivityStarted(Activity a) { }
            public void onActivityResumed(Activity a) {
                remove();
                foreground = new WeakReference<Activity>(a);
                MAIN.removeCallbacks(POLL);
                MAIN.post(POLL);
            }
            public void onActivityPaused(Activity a) {
                if (foreground.get() == a) {
                    foreground.clear();
                    remove();
                    MAIN.removeCallbacks(POLL);
                }
            }
            public void onActivityStopped(Activity a) { }
            public void onActivitySaveInstanceState(Activity a, Bundle b) { }
            public void onActivityDestroyed(Activity a) { }
        });
    }

    static void scopeChanged() {
        MAIN.post(new Runnable() {
            public void run() {
                remove();
                inspect();
            }
        });
    }

    private static void remove() {
        if (shown != null && shown.getParent() instanceof ViewGroup) {
            ((ViewGroup) shown.getParent()).removeView(shown);
        }
        shown = null;
        shownKey = "";
    }

    private static void inspect() {
        final Activity activity = foreground.get();
        if (activity == null || activity.isFinishing()) return;
        final ArchiveScope scope = ArchiveRuntime.current(activity);
        if (scope == null || !Config.resign) {
            remove();
            return;
        }
        if (shown != null && !shownKey.startsWith(scope.key() + ":")) remove();
        if (busy) return;
        busy = true;
        IO.execute(new Runnable() {
            public void run() {
                EmploymentEvents.PendingSummary pending;
                try {
                    synchronized (Config.PROFILES_LOCK) {
                        pending = EmploymentEvents.pendingSummary(scope.directory(activity.getFilesDir()));
                    }
                } catch (Exception ignored) {
                    pending = new EmploymentEvents.PendingSummary(
                            java.util.Collections.<Long>emptyList(), 0, 0, 0, 0);
                }
                final EmploymentEvents.PendingSummary summary = pending;
                MAIN.post(new Runnable() {
                    public void run() {
                        busy = false;
                        if (foreground.get() != activity || !scope.sameSession(ArchiveRuntime.current(activity))) return;
                        if (summary.isEmpty()) {
                            remove();
                            return;
                        }
                        String key = scope.key() + ":" + scope.revision + ":" + summary.ids.toString();
                        if (key.equals(shownKey)) return;
                        remove();
                        show(activity, scope, summary);
                        shownKey = key;
                    }
                });
            }
        });
    }

    private static void show(final Activity activity, final ArchiveScope scope,
                             final EmploymentEvents.PendingSummary summary) {
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (!(content instanceof FrameLayout)) return;
        LinearLayout row = buildRow(activity, summary.bannerText());
        TextView dismiss = (TextView) row.getChildAt(1);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (scope.sameSession(ArchiveRuntime.current(activity))) {
                    ArchiveListPage.showArchive(activity, ArchiveListPage.TAB_EVENTS);
                }
            }
        });
        dismiss.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                remove();
                IO.execute(new Runnable() {
                    public void run() {
                        if (!scope.sameSession(ArchiveRuntime.current(activity))) return;
                        try {
                            synchronized (Config.PROFILES_LOCK) {
                                EmploymentEvents.acknowledge(scope.directory(activity.getFilesDir()), summary.ids);
                            }
                        } catch (Exception ignored) { }
                    }
                });
            }
        });
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        params.setMargins(Ui.dp(activity, 12), Ui.dp(activity, 8), Ui.dp(activity, 12), 0);
        content.addView(row, params);
        shown = row;
    }

    static LinearLayout buildRow(android.content.Context context, String text) {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(context, 16), Ui.dp(context, 12), Ui.dp(context, 8), Ui.dp(context, 12));
        android.graphics.drawable.GradientDrawable background = new android.graphics.drawable.GradientDrawable();
        background.setColor(Ui.isNight(context) ? 0xFF273F56 : 0xFFE7F1FF);
        background.setCornerRadius(Ui.dp(context, 14));
        row.setBackground(background);
        row.setElevation(Ui.dp(context, 12));
        TextView message = new TextView(context);
        message.setText(text);
        message.setTextSize(14);
        message.setTextColor(Ui.titleColor(context));
        row.addView(message, new LinearLayout.LayoutParams(0, -2, 1));
        TextView dismiss = new TextView(context);
        dismiss.setText("×");
        dismiss.setTextSize(22);
        dismiss.setTextColor(Ui.subColor(context));
        dismiss.setPadding(Ui.dp(context, 14), 0, Ui.dp(context, 14), 0);
        dismiss.setContentDescription("关闭此次组织动态提醒");
        dismiss.setMinWidth(Ui.dp(context, 48));
        dismiss.setMinHeight(Ui.dp(context, 48));
        dismiss.setGravity(Gravity.CENTER);
        row.addView(dismiss);
        return row;
    }

    private DepartureBanner() { }
}
