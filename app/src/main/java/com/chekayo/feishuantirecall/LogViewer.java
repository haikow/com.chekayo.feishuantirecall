package com.chekayo.feishuantirecall;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/** 日志只在后台读取，弹窗保留固定阅读区与独立操作按钮。 */
final class LogViewer {
    interface Reader { String read() throws Exception; }
    interface Cleaner { void clear() throws Exception; }
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(new ThreadFactory() {
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "feishukit-log-reader"); thread.setDaemon(true); return thread;
        }
    });

    static void show(Context context, String title, Reader reader, Cleaner cleaner, boolean newestAtEnd) {
        final Panel panel = new Panel(context, reader, cleaner, newestAtEnd);
        AlertDialog dialog = new AlertDialog.Builder(context).setTitle(title)
                .setView(panel.root).setPositiveButton("关闭", null).show();
        if (dialog.getWindow() != null) {
            android.graphics.drawable.GradientDrawable background = new android.graphics.drawable.GradientDrawable();
            background.setColor(Ui.isNight(context) ? 0xFF202939 : 0xFFFFFFFF);
            background.setCornerRadius(Ui.dp(context, 24));
            dialog.getWindow().setBackgroundDrawable(background);
            dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setDimAmount(0.35f);
        }
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            public void onDismiss(android.content.DialogInterface ignored) { panel.close(); }
        });
        panel.load(false);
    }

    static final class Panel {
        final LinearLayout root;
        final TextView status, text;
        final ScrollView scroll;
        final Button refresh, copy, clear;
        final LinearLayout cards;
        final TextView overviewTab, rawTab;
        final android.widget.Spinner filter;
        final boolean diagnostic;
        private boolean rawMode;
        private DiagLogSummary.Report report;
        private final Context context;
        private final Reader reader;
        private final Cleaner cleaner;
        private final boolean newestAtEnd;
        private final Handler main = new Handler(Looper.getMainLooper());
        private String snapshot;
        private int revision;
        private boolean closed;

        Panel(final Context context, Reader reader, Cleaner cleaner, boolean newestAtEnd) {
            this.context = context; this.reader = reader; this.cleaner = cleaner; this.newestAtEnd = newestAtEnd;
            diagnostic = cleaner != null;
            root = new LinearLayout(context); root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Ui.isNight(context) ? 0xFF202939 : 0xFFFFFFFF);
            int pad = Ui.dp(context, 16); root.setPadding(pad, Ui.dp(context, 8), pad, 0);
            status = new TextView(context); status.setTextSize(12); status.setTextColor(Ui.subColor(context));
            status.setText("正在读取日志…"); status.setPadding(0, 0, 0, Ui.dp(context, 8));
            root.addView(status);
            if (diagnostic) {
                LinearLayout tabs = new LinearLayout(context);
                tabs.setPadding(Ui.dp(context, 3), Ui.dp(context, 3), Ui.dp(context, 3), Ui.dp(context, 3));
                tabs.setBackground(round(context, Ui.isNight(context) ? 0xFF151C28 : 0xFFEDF2F9, 12));
                overviewTab = modeTab(context, tabs, "中文概览");
                rawTab = modeTab(context, tabs, "原始日志");
                root.addView(tabs);
                LinearLayout filterRow = new LinearLayout(context); filterRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
                TextView label = new TextView(context); label.setText("分类筛选"); label.setTextSize(12);
                label.setTextColor(Ui.subColor(context)); filterRow.addView(label);
                filter = new android.widget.Spinner(context);
                android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<String>(
                        context, android.R.layout.simple_spinner_item, DiagLogSummary.FILTERS) {
                    @Override public View getView(int position, View convertView, ViewGroup parent) {
                        TextView item = (TextView) super.getView(position, convertView, parent);
                        item.setTextColor(Ui.titleColor(context)); item.setTextSize(13); return item;
                    }
                    @Override public View getDropDownView(int position, View convertView, ViewGroup parent) {
                        TextView item = (TextView) super.getDropDownView(position, convertView, parent);
                        item.setTextColor(Ui.titleColor(context));
                        item.setBackgroundColor(Ui.isNight(context) ? 0xFF202939 : 0xFFFFFFFF); return item;
                    }
                };
                adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
                filter.setAdapter(adapter);
                filterRow.addView(filter, new LinearLayout.LayoutParams(0, Ui.dp(context, 44), 1f));
                root.addView(filterRow);
                overviewTab.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View view) { setRawMode(false); }
                });
                rawTab.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View view) { setRawMode(true); }
                });
                filter.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                    public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) { render(); }
                    public void onNothingSelected(android.widget.AdapterView<?> parent) { }
                });
            } else { overviewTab = rawTab = null; filter = null; }
            scroll = new ScrollView(context); scroll.setVerticalScrollBarEnabled(true);
            scroll.setScrollbarFadingEnabled(false); scroll.setScrollBarStyle(View.SCROLLBARS_INSIDE_INSET);
            scroll.setBackgroundColor(Ui.isNight(context) ? 0xFF151C28 : 0xFFF3F6FA);
            text = new TextView(context); text.setTextSize(12); text.setTextColor(Ui.titleColor(context));
            text.setTypeface(Typeface.MONOSPACE); text.setTextIsSelectable(true);
            text.setLineSpacing(Ui.dp(context, 3), 1f);
            int inset = Ui.dp(context, 12); text.setPadding(inset, inset, inset, inset);
            LinearLayout contents = new LinearLayout(context); contents.setOrientation(LinearLayout.VERTICAL);
            contents.addView(text);
            cards = new LinearLayout(context); cards.setOrientation(LinearLayout.VERTICAL);
            int gap = Ui.dp(context, 10); cards.setPadding(gap, gap, gap, gap); contents.addView(cards);
            scroll.addView(contents, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            // 360dp 为正常高度，横屏/大字体设备按可用屏高压缩，操作按钮始终可见。
            int height = Math.min(Ui.dp(context, 360), context.getResources().getDisplayMetrics().heightPixels * 42 / 100);
            root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, height)));
            LinearLayout actions = new LinearLayout(context); actions.setPadding(0, Ui.dp(context, 8), 0, 0);
            refresh = button(context, actions, "刷新"); copy = button(context, actions, "复制");
            clear = cleaner == null ? null : button(context, actions, "清空");
            root.addView(actions);
            copy.setEnabled(false);
            refresh.setOnClickListener(new View.OnClickListener() { public void onClick(View view) { load(false); } });
            copy.setOnClickListener(new View.OnClickListener() { public void onClick(View view) { copy(); } });
            if (clear != null) clear.setOnClickListener(new View.OnClickListener() {
                public void onClick(View view) { load(true); }
            });
            updateModes();
        }

        private static Button button(Context context, LinearLayout parent, String title) {
            Button button = new Button(context); button.setText(title); button.setTextSize(13);
            button.setAllCaps(false); button.setTextColor(Ui.accent(context));
            button.setStateListAnimator(null);
            button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                    Ui.isNight(context) ? 0xFF2D3B52 : 0xFFEAF1FC));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            params.setMargins(Ui.dp(context, 2), 0, Ui.dp(context, 2), 0);
            parent.addView(button, params);
            return button;
        }

        void load(final boolean erase) {
            if (closed) return;
            final int ticket = ++revision;
            status.setText(erase ? "正在清空日志…" : "正在读取日志…");
            refresh.setEnabled(false); copy.setEnabled(false); if (clear != null) clear.setEnabled(false);
            IO.execute(new Runnable() {
                public void run() {
                    String result = null; boolean failed = false;
                    try { if (erase && cleaner != null) cleaner.clear(); result = reader.read(); }
                    catch (Exception error) { failed = true; }
                    final String value = result == null || "(暂无日志)".equals(result.trim()) ? "" : result;
                    final boolean failure = failed;
                    final DiagLogSummary.Report parsed = diagnostic && !failure ? DiagLogSummary.parse(value) : null;
                    main.post(new Runnable() {
                        public void run() {
                            if (closed || ticket != revision) return;
                            refresh.setEnabled(true); if (clear != null) clear.setEnabled(true);
                            if (failure) {
                                snapshot = null; report = null; copy.setEnabled(false);
                                cards.removeAllViews(); text.setVisibility(View.VISIBLE);
                                status.setText("读取失败，点击刷新重试");
                                text.setText("当前日志暂不可用。"); return;
                            }
                            snapshot = value; report = parsed;
                            render();
                            scroll.post(new Runnable() { public void run() {
                                if (!closed && ticket == revision) scroll.fullScroll(rawMode && newestAtEnd ? View.FOCUS_DOWN : View.FOCUS_UP);
                            } });
                        }
                    });
                }
            });
        }

        private static android.graphics.drawable.GradientDrawable round(Context context, int color, int radius) {
            android.graphics.drawable.GradientDrawable background = new android.graphics.drawable.GradientDrawable();
            background.setColor(color); background.setCornerRadius(Ui.dp(context, radius)); return background;
        }

        private static TextView modeTab(Context context, LinearLayout parent, String label) {
            TextView tab = new TextView(context); tab.setText(label); tab.setTextSize(13);
            tab.setGravity(android.view.Gravity.CENTER); tab.setPadding(0, Ui.dp(context, 12), 0, Ui.dp(context, 12));
            parent.addView(tab, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            return tab;
        }

        void setRawMode(boolean raw) {
            rawMode = raw; updateModes(); render();
            scroll.post(new Runnable() { public void run() {
                if (!closed) scroll.fullScroll(rawMode && newestAtEnd ? View.FOCUS_DOWN : View.FOCUS_UP);
            } });
        }

        private void updateModes() {
            if (!diagnostic) return;
            overviewTab.setBackground(round(context, !rawMode ? (Ui.isNight(context) ? 0xFF2D3B52 : 0xFFFFFFFF)
                    : android.graphics.Color.TRANSPARENT, 10));
            rawTab.setBackground(round(context, rawMode ? (Ui.isNight(context) ? 0xFF2D3B52 : 0xFFFFFFFF)
                    : android.graphics.Color.TRANSPARENT, 10));
            overviewTab.setTextColor(!rawMode ? Ui.accent(context) : Ui.subColor(context));
            rawTab.setTextColor(rawMode ? Ui.accent(context) : Ui.subColor(context));
            overviewTab.setSelected(!rawMode); rawTab.setSelected(rawMode);
            filter.setEnabled(!rawMode);
        }

        private String selectedFilter() {
            return filter == null || filter.getSelectedItem() == null ? DiagLogSummary.ALL : filter.getSelectedItem().toString();
        }

        private void render() {
            if (snapshot == null || closed) return;
            updateModes();
            cards.removeAllViews();
            text.setVisibility(View.VISIBLE); cards.setVisibility(View.GONE);
            if (snapshot.isEmpty()) {
                copy.setEnabled(false); status.setText("暂无日志 · 0 条记录");
                if (Config.MODULE_PKG.equals(context.getPackageName())) {
                    text.setText("暂无当前应用的本地日志。\n\n飞书进程的诊断日志，请从飞书内的模块设置面板查看。");
                } else if (diagnostic && !Config.diaglog) {
                    text.setText("暂无日志\n\n诊断日志开关当前未开启，请先在「设置 → 诊断日志」打开后再复现。");
                } else {
                    text.setText("暂无日志");
                }
                return;
            }
            if (diagnostic && report != null) {
                status.setText("原始记录 " + report.records + " 条 · 合并重复 " + report.duplicates + " 条"
                        + "\n异常记录 " + report.errors + " 条 · 最近更新 "
                        + new java.text.SimpleDateFormat(MessageTimeFormat.DEFAULT, java.util.Locale.US).format(new java.util.Date()));
                java.util.List<DiagLogSummary.Entry> selected = report.select(selectedFilter());
                copy.setEnabled(rawMode || !selected.isEmpty());
                if (rawMode) {
                    text.setText(LogTextWindow.display(snapshot, newestAtEnd)); return;
                }
                text.setText(report.text(selectedFilter()));
                if (selected.isEmpty()) { text.setText("当前筛选下没有记录"); return; }
                text.setVisibility(View.GONE); cards.setVisibility(View.VISIBLE);
                for (DiagLogSummary.Entry entry : selected) addCard(entry);
                if (report.omitted > 0) {
                    TextView note = new TextView(context); note.setText("仅展示最近 " + report.entries.size()
                            + " 类事件；更早记录可在原始日志查看。"); note.setTextSize(12);
                    note.setTextColor(Ui.subColor(context)); cards.addView(note);
                }
            } else {
                copy.setEnabled(true); text.setText(LogTextWindow.display(snapshot, newestAtEnd));
                status.setText("最近记录在顶部 · 复制可获取本次完整快照");
            }
        }

        private void addCard(DiagLogSummary.Entry entry) {
            LinearLayout card = new LinearLayout(context); card.setOrientation(LinearLayout.VERTICAL);
            int padding = Ui.dp(context, 12); card.setPadding(padding, padding, padding, padding);
            card.setBackground(round(context, Ui.isNight(context) ? 0xFF252F40 : 0xFFFFFFFF, 12));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT); params.bottomMargin = Ui.dp(context, 8); cards.addView(card, params);
            TextView meta = new TextView(context);
            meta.setText(entry.category + "  ·  " + (entry.error ? "需关注" : "运行记录")
                    + (entry.count > 1 ? "  ·  共 " + entry.count + " 次" : ""));
            meta.setTextSize(11); meta.setTextColor(entry.error ? Ui.DANGER : Ui.accent(context)); card.addView(meta);
            TextView title = new TextView(context); title.setText(entry.title); title.setTextSize(15);
            title.setTypeface(Typeface.DEFAULT, Typeface.BOLD); title.setTextColor(Ui.titleColor(context));
            title.setPadding(0, Ui.dp(context, 6), 0, Ui.dp(context, 4)); card.addView(title);
            TextView body = new TextView(context); body.setText(entry.description); body.setTextSize(12);
            body.setTextColor(Ui.subColor(context)); body.setLineSpacing(Ui.dp(context, 2), 1f); card.addView(body);
            TextView stamp = new TextView(context); stamp.setText(entry.count > 1
                    ? "首次 " + (entry.firstTime.isEmpty() ? "未记录" : entry.firstTime) + "  ·  最近 " + entry.times()
                    : entry.times());
            stamp.setTextSize(10); stamp.setTextColor(Ui.subColor(context)); stamp.setPadding(0, Ui.dp(context, 8), 0, 0);
            card.addView(stamp);
        }

        String copyText() {
            return diagnostic && !rawMode && report != null ? report.text(selectedFilter()) : snapshot;
        }

        private void copy() {
            if (snapshot == null) return;
            try {
                ClipboardManager clipboard = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard == null) throw new IllegalStateException();
                clipboard.setPrimaryClip(ClipData.newPlainText("FeishuKit_log", copyText()));
                Toast.makeText(context, diagnostic && !rawMode ? "已复制当前分类的中文概览" : "已复制本次读取的完整原始日志", Toast.LENGTH_SHORT).show();
            } catch (Exception error) { Toast.makeText(context, "复制失败，请重试", Toast.LENGTH_SHORT).show(); }
        }

        void close() { closed = true; revision++; snapshot = null; report = null; cards.removeAllViews(); }
    }
    private LogViewer() { }
}
