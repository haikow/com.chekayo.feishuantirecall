package com.chekayo.feishuantirecall;

import android.os.Bundle;
import android.os.SystemClock;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.TextView;

public final class PerfActivity extends LauncherActivity {
    private static final StringBuilder samples = new StringBuilder();

    static synchronized void record(String sample) {
        samples.append(sample).append(' ');
    }

    @Override public void dump(String prefix, FileDescriptor fd, PrintWriter writer, String[] args) {
        synchronized (PerfActivity.class) {
            writer.println("PERF " + samples);
        }
    }
    private final String[] labels = {"记录", "设置", "功能"};
    private View root;
    private long start;
    private int step;

    @Override protected void onCreate(Bundle state) {
        start = SystemClock.uptimeMillis();
        super.onCreate(state);
        root = getWindow().getDecorView();
        root.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if (find(root, "记录") != null) {
                    root.getViewTreeObserver().removeOnPreDrawListener(this);
                    record("ready=" + (SystemClock.uptimeMillis() - start));
                    if (getIntent().getBooleanExtra("checks", false)) {
                        root.post(new Runnable() {
                            @Override public void run() {
                                try {
                                    int settings = SettingsLifecycleTest.run(PerfActivity.this);
                                    int peek = MessagePeekTest.run(PerfActivity.this);
                                    record("peek=" + peek + " passed=" + (settings + peek));
                                } catch (AssertionError | RuntimeException error) {
                                    record("failed=" + error + " at " + error.getStackTrace()[0]);
                                }
                            }
                        });
                    } else if (getIntent().getBooleanExtra("exercise", false)) {
                        root.postDelayed(switchTab, 800);
                    }
                }
                return true;
            }
        });
    }

    private View find(View view, String label) {
        if (!view.isShown()) return null;
        if (view instanceof TextView && label.contentEquals(((TextView) view).getText()) && view.isClickable())
            return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                View found = find(group.getChildAt(index), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private final Runnable switchTab = new Runnable() {
        @Override public void run() {
            if (!hasWindowFocus()) { record("interrupted"); return; }
            final View tab = find(root, labels[step % labels.length]);
            if (tab == null) { record("missing-tab"); return; }
            final long clicked = SystemClock.uptimeMillis();
            root.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    root.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (!tab.isSelected()) { record("wrong-tab"); return true; }
                    record("tab=" + (SystemClock.uptimeMillis() - clicked));
                    if (++step < 13) root.postDelayed(switchTab, 350);
                    else {
                        record("idle-start");
                        root.postDelayed(new Runnable() {
                            @Override public void run() {
                                if (!hasWindowFocus()) { record("interrupted"); return; }
                                record("idle-end");
                                moveTaskToBack(true);
                            }
                        }, 32000);
                    }
                    return true;
                }
            });
            tab.performClick();
        }
    };

    @Override protected void onStop() {
        super.onStop();
        record("stopped");
    }
}
