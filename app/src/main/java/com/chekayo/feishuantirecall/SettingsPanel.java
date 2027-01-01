package com.chekayo.feishuantirecall;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 在飞书进程内经 FuckLarkSettings 弹出；在模块桌面入口经 LauncherActivity 全屏展示。
 * 视觉规范见 {@link Ui}。
 */
final class SettingsPanel {
    static final class Tabs {
        interface ReloadHost {
            void execute(Runnable task);
            void load(Context app);
            void postMain(Runnable task);
        }

        private static final ReloadHost DEFAULT_RELOAD_HOST = new ReloadHost() {
            @Override public void execute(Runnable task) { ConfigSync.execute(task); }

            @Override public void load(Context app) {
                Config.setFilesDir(app.getFilesDir());
                try { AccountPaths.bind(app, null); } catch (Exception ignored) { }
                Config.loadAndAnnounce();
            }

            @Override public void postMain(Runnable task) { DataViews.MAIN.post(task); }
        };

        private static final String[] NAMES = { "功能", "记录", "设置" };
        private final int[] offsets = new int[NAMES.length];
        private final ScrollView[] pages = new ScrollView[NAMES.length];
        final java.util.Map<String, Ui.ToggleRow> switches = new java.util.LinkedHashMap<String, Ui.ToggleRow>();
        final java.util.List<Runnable> bindings = new java.util.ArrayList<Runnable>();
        private final Object reloadLock = new Object();
        private final ReloadHost reloadHost;
        private int selected;
        private volatile boolean closed;
        private boolean reloadQueued;
        private int loadedGeneration;
        private int reloadGeneration;
        private int publishGeneration;
        private volatile boolean foreground = true;
        private boolean deferArchiveUntilReload;
        private ArchiveSettings archiveSettings;
        Runnable ready;

        void close() {
            ArchiveSettings archive;
            synchronized (reloadLock) {
                if (closed) return;
                closed = true;
                reloadGeneration++;
                publishGeneration++;
                deferArchiveUntilReload = false;
                archive = archiveSettings;
                archiveSettings = null;
            }
            ready = null;
            visible = null;
            switches.clear();
            bindings.clear();
            java.util.Arrays.fill(pages, null);
            if (archive != null) archive.close();
        }

        void setForeground(boolean active) {
            if (closed) return;
            foreground = active;
            if (!active) deferArchiveUntilReload = false;
            if (archiveSettings != null) {
                archiveSettings.setHostForeground(active && !deferArchiveUntilReload);
            }
        }

        void resumeAndReload(Context context) {
            if (closed || context == null) return;
            foreground = true;
            deferArchiveUntilReload = true;
            reload(context);
        }

        void attachArchive(ArchiveSettings archive) {
            if (archive == null) return;
            if (closed) {
                archive.close();
                return;
            }
            archiveSettings = archive;
            archive.setHostForeground(isArchiveForeground());
        }

        boolean isArchiveForeground() {
            return !closed && foreground && !deferArchiveUntilReload;
        }

        void reload(Context context) {
            if (closed || !foreground || context == null) return;
            Context resolved = context.getApplicationContext();
            final Context app = resolved != null ? resolved : context;
            synchronized (reloadLock) {
                if (closed) return;
                reloadGeneration++;
                if (reloadQueued) return;
                reloadQueued = true;
            }
            // 共享配置写入的串行队列。读取期间的新请求排在已有写入之后。
            reloadHost.execute(new Runnable() {
                @Override public void run() {
                    final int token;
                    synchronized (reloadLock) {
                        reloadQueued = false;
                        if (closed || !foreground) return;
                        token = reloadGeneration;
                    }
                    try {
                        reloadHost.load(app);
                    } catch (RuntimeException failure) {
                        android.util.Log.w("FeishuKit", "读取设置失败", failure);
                    }
                    publishInternal(null, null, token, true);
                }
            });
        }

        private void publish(final Ui.ToggleRow changed, final String message) {
            publishInternal(changed, message, -1, false);
        }

        private void publishInternal(final Ui.ToggleRow changed, final String message,
                                     final int expectedReloadGen, final boolean fromReload) {
            final int seq;
            synchronized (reloadLock) {
                if (closed) return;
                if (fromReload && (!foreground || expectedReloadGen != reloadGeneration)) return;
                seq = ++publishGeneration;
                if (fromReload) loadedGeneration = expectedReloadGen;
            }
            final org.json.JSONObject values = Config.values();
            reloadHost.postMain(new Runnable() {
                @Override public void run() {
                    if (closed || (fromReload && !foreground)) return;
                    if (changed != null) changed.saving(false);
                    boolean stale;
                    synchronized (reloadLock) {
                        stale = seq != publishGeneration
                                || (fromReload && expectedReloadGen != reloadGeneration);
                    }
                    if (!stale) {
                        boolean hadReady = ready != null;
                        if (ready != null) {
                            Runnable callback = ready;
                            ready = null;
                            callback.run();
                        }
                        for (java.util.Map.Entry<String, Ui.ToggleRow> entry : switches.entrySet()) {
                            if (values.has(entry.getKey())) entry.getValue().bind(values.optBoolean(entry.getKey()));
                        }
                        for (Runnable update : bindings) update.run();
                        if (deferArchiveUntilReload) {
                            boolean stillReloading;
                            synchronized (reloadLock) { stillReloading = loadedGeneration != reloadGeneration; }
                            if (!stillReloading) {
                                deferArchiveUntilReload = false;
                                if (archiveSettings != null && foreground) {
                                    archiveSettings.setHostForeground(true);
                                }
                            }
                        } else if (!hadReady && archiveSettings != null && foreground) {
                            archiveSettings.onConfigUpdated();
                        }
                    }
                    if (message != null) {
                        View source = changed != null ? changed : visible;
                        if (source != null) Toast.makeText(source.getContext(), message, Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        private View toggle(Context context, String title, String subtitle, boolean value, final String key) {
            Ui.ToggleRow row = Ui.switchRow(context, title, subtitle, value, new Ui.OnToggle() {
                @Override public void on(final boolean enabled) {
                    final Ui.ToggleRow control = switches.get(key);
                    if (control == null) return;
                    control.saving(true);
                    ConfigSync.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                boolean saved = Config.edit(key, enabled);
                                publish(control, saved ? null : "设置未保存，请重试");
                            } catch (RuntimeException failure) {
                                publish(control, "设置未保存，请重试");
                            }
                        }
                    });
                }
            });
            switches.put(key, row);
            return row;
        }

        private ScrollView visible;

        Tabs(android.os.Bundle saved) {
            this(saved, DEFAULT_RELOAD_HOST);
        }

        Tabs(android.os.Bundle saved, ReloadHost reloadHost) {
            this.reloadHost = reloadHost != null ? reloadHost : DEFAULT_RELOAD_HOST;
            if (saved == null) return;
            selected = saved.getInt("active_tab", 0);
            if (selected < 0 || selected >= NAMES.length) selected = 0;
            int[] positions = saved.getIntArray("tab_offsets");
            if (positions != null && positions.length == offsets.length)
                System.arraycopy(positions, 0, offsets, 0, offsets.length);
        }

        void remember() {
            if (visible != null) offsets[selected] = visible.getScrollY();
        }

        void save(android.os.Bundle out) {
            remember();
            out.putInt("active_tab", selected);
            out.putIntArray("tab_offsets", offsets);
        }
    }

    private SettingsPanel() { }

    /** 在飞书进程内以 AlertDialog 弹出完整面板（打开前刷新当前账号，保证档案/消息路径正确）。 */
    static void show(final Context ctx) {
        final Tabs state = new Tabs(null);
        LinearLayout root = buildRoot(ctx, false, readTampered(), state);
        root.setBackgroundColor(Color.TRANSPARENT);
        AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle("模块设置")
                .setView(root)
                .setPositiveButton("完成", null));
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface ignored) { state.close(); }
        });
    }

    static View buildStandalonePage(Context ctx, Tabs state) {
        return buildRoot(ctx, true, false, state);
    }

    private static LinearLayout buildRoot(final Context ctx, final boolean standalone,
                                          final boolean tampered, final Tabs state) {
        final LinearLayout root = Ui.page(ctx);
        root.setPadding(0, 0, 0, 0);

        if (standalone) root.addView(buildHeader(ctx));

        final LinearLayout page = new LinearLayout(ctx);
        page.setOrientation(LinearLayout.VERTICAL);
        root.addView(page, new LinearLayout.LayoutParams(-1, 0, 1f));

        final TextView[] tabs = new TextView[Tabs.NAMES.length];
        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(Ui.cardBg(ctx));

        for (int index = 0; index < tabs.length; index++) {
            final int target = index;
            TextView tab = new TextView(ctx);
            tabs[index] = tab;
            tab.setText(Tabs.NAMES[index]);
            tab.setGravity(Gravity.CENTER);
            tab.setTextSize(15);
            tab.setMinimumHeight(Ui.dp(ctx, 56));
            tab.setFocusable(true);
            bar.addView(tab, new LinearLayout.LayoutParams(0, -2, 1f));
            tab.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (state.selected == target) return;
                    state.remember();
                    state.selected = target;
                    switchTab(ctx, page, standalone, tampered, tabs, state);
                }
            });
        }
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        final View loading = DataViews.createStatusView(ctx, "正在读取设置…");
        page.addView(loading);
        bar.setVisibility(View.GONE);
        state.ready = new Runnable() {
            @Override public void run() {
                if (state.closed) return;
                page.removeView(loading);
                bar.setVisibility(View.VISIBLE);
                switchTab(ctx, page, standalone, tampered, tabs, state);
                if (!standalone && !UpdateChecker.updateCheckedThisSession) {
                    UpdateChecker.updateCheckedThisSession = true;
                    UpdateChecker.checkUpdate(ctx, true);
                }
            }
        };
        state.reload(ctx);
        final Context app = ctx.getApplicationContext();
        DataMigration.IO.execute(new Runnable() {
            @Override public void run() { LocalDataStore.enforceRetention(app.getFilesDir()); }
        });
        return root;
    }

    private static void switchTab(Context ctx, LinearLayout page, boolean standalone, boolean tampered,
                                  TextView[] tabs, Tabs state) {
        final int index = state.selected;
        ScrollView cached = state.pages[index];
        if (cached == null) {
            cached = new ScrollView(ctx);
            cached.setFillViewport(true);
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 4), Ui.dp(ctx, 16), Ui.dp(ctx, 16));
            if (index == 0) buildCore(ctx, box, tampered, state);
            else if (index == 1) buildRecords(ctx, box, standalone, state);
            else buildSettings(ctx, box, tampered, state);
            cached.addView(box);
            state.pages[index] = cached;
        }
        final ScrollView scroll = cached;
        if (state.visible != null) page.removeView(state.visible);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        state.visible = scroll;
        final int offset = state.offsets[index];
        if (offset > 0) scroll.post(new Runnable() {
            @Override public void run() {
                if (!state.closed && state.visible == scroll) scroll.scrollTo(0, offset);
            }
        });
        for (int position = 0; position < tabs.length; position++) {
            boolean selected = position == index;
            tabs[position].setSelected(selected);
            tabs[position].setTextColor(selected ? Ui.accent(ctx) : Ui.subColor(ctx));
            tabs[position].setTypeface(null, selected
                    ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
    }

    private static void buildCore(final Context ctx, LinearLayout box, boolean tampered, final Tabs state) {
        if (tampered) {
            TextView warn = new TextView(ctx);
            warn.setText("ℹ 当前为非官方签名构建（自编译或重打包），核心功能仍可正常使用，赞赏入口已隐藏。如需官方版本请从 GitHub Release 下载。");
            warn.setTextSize(13);
            warn.setTextColor(Ui.titleColor(ctx));
            int p = Ui.dp(ctx, 14);
            warn.setPadding(p, p, p, p);
            LinearLayout card = Ui.card(ctx);
            card.addView(warn);
            box.addView(card);
        }

        // ── 消息与隐私 ──
        box.addView(Ui.section(ctx, "消息与隐私"));
        LinearLayout c1 = Ui.card(ctx);

        final Runnable[] syncRecallHolder = new Runnable[1];

        c1.addView(state.toggle(ctx, "防撤回", "保留他人撤回的原文；自己的消息正常撤回",
                Config.antirecall, "antirecall"));
        // ── 防撤回展示选项 ──
        c1.addView(Ui.dividerRow(ctx));
        final View recallHintRow = state.toggle(ctx, "撤回标识", "保留原消息，按所选模式显示撤回提示或颜色标识",
                Config.showRecallHint, "showRecallHint");
        c1.addView(recallHintRow);
        c1.addView(Ui.dividerRow(ctx));
        final View recallModeRow = Ui.navRow(ctx, "撤回显示模式",
                Config.recallDisplayMode == Config.RECALL_MODE_HINT ? "保留原文，仅显示撤回提示" : "保留原文并用气泡颜色标识",
                Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View v) {
                showRecallDisplayMode(ctx, syncRecallHolder[0]);
            }
        });
        c1.addView(recallModeRow);
        c1.addView(Ui.dividerRow(ctx));
        final View recallColorRow = recallBorderColorRow(ctx, state);
        c1.addView(recallColorRow);
        c1.addView(Ui.dividerRow(ctx));
        final Ui.NavRow recallHintTextRow = Ui.navRow(ctx,
                Config.recallDisplayMode == Config.RECALL_MODE_COLOR
                        ? "原文不可用时的提示" : "撤回提示文案",
                "当前：" + Config.recallHintText, Ui.ACCENT, null);
        final TextView recallHintTextTitle = recallHintTextRow.title;
        final TextView recallHintTextSub = recallHintTextRow.subtitle;
        recallHintTextRow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showRecallHintTextEditor(ctx, recallHintTextSub);
            }
        });
        recallHintTextRow.setClickable(true);
        c1.addView(recallHintTextRow);

        syncRecallHolder[0] = new Runnable() {
            @Override public void run() {
                boolean antiOn = Config.antirecall;
                boolean hintOn = antiOn && Config.showRecallHint;
                boolean colorOn = hintOn && Config.recallDisplayMode == Config.RECALL_MODE_COLOR;
                Ui.setRowEnabled(recallHintRow, antiOn);
                Ui.setRowEnabled(recallModeRow, hintOn);
                Ui.setRowEnabled(recallColorRow, colorOn);
                Ui.setRowEnabled(recallHintTextRow, hintOn);
                Ui.textIfChanged(recallHintTextTitle, Config.recallDisplayMode == Config.RECALL_MODE_COLOR
                        ? "原文不可用时的提示" : "撤回提示文案");
                Ui.textIfChanged(recallHintTextSub, "当前：" + Config.recallHintText);
                Ui.textIfChanged(((Ui.NavRow) recallModeRow).subtitle, Config.recallDisplayMode == Config.RECALL_MODE_HINT
                        ? "保留原文，仅显示撤回提示" : "保留原文并用气泡颜色标识");
            }
        };
        state.bindings.add(syncRecallHolder[0]);
        syncRecallHolder[0].run();

        c1.addView(Ui.dividerRow(ctx));
        c1.addView(state.toggle(ctx, "防对方已读", "只看不回＝未读，回复后才标记已读",
                Config.antiread, "antiread"));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(state.toggle(ctx, "后台消息存档",
                "从系统通知留底后台被撤回的消息，可在「记录」查看（需开消息预览）",
                Config.notifarchive, "notifarchive"));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(peekModeRow(ctx, state));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(state.toggle(ctx, "屏蔽 AI 额度用完提示",
                "隐藏聊天侧 AI 额度用完后的升级提示弹窗",
                Config.suppressAiQuotaToast, "suppressAiQuotaToast"));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(state.toggle(ctx, "消息时间常驻", "始终显示发送时间，点击可切换当前格式与完整日期时间",
                Config.messageTimeAlways, "messageTimeAlways"));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(state.toggle(ctx, "时间格式化", "独立于常驻开关，点击显示时间时也使用自定义格式",
                Config.messageTimeFormatting, "messageTimeFormatting"));
        c1.addView(Ui.dividerRow(ctx));
        final Ui.NavRow timeFormatRow = Ui.navRow(ctx, "消息时间格式", Config.messageTimePattern, Ui.ACCENT, null);
        final TextView timeFormatSub = timeFormatRow.subtitle;
        timeFormatRow.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showMessageTimeFormat(ctx, timeFormatSub); }
        });
        timeFormatRow.setClickable(true);
        state.bindings.add(new Runnable() {
            @Override public void run() {
                Ui.setRowEnabled(timeFormatRow, Config.messageTimeFormatting);
                Ui.textIfChanged(timeFormatSub, Config.messageTimePattern);
            }
        });
        Ui.setRowEnabled(timeFormatRow, Config.messageTimeFormatting);
        c1.addView(timeFormatRow);
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(state.toggle(ctx, "移除聊天水印", "去掉外部联系人聊天里的平铺水印，改后重进聊天生效",
                Config.dewatermark, "dewatermark"));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(state.toggle(ctx, "主页更新提示", "有新版时在消息页顶部显示更新横幅",
                Config.updatebanner, "updatebanner"));
        box.addView(c1);

        // ── 解除限制（入口，内容在二级）──
        box.addView(Ui.section(ctx, "解除限制"));
        LinearLayout c2 = Ui.card(ctx);
        c2.addView(Ui.navRow(ctx, "下载 / 保密模式 / 截图 / 审计",
                "进入解除限制与审计无痕设置", Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View v) { showUnlockPanel(ctx); }
        }));
        box.addView(c2);

        // ── 群组 ──
        box.addView(Ui.section(ctx, "群组"));
        LinearLayout c3 = Ui.card(ctx);
        c3.addView(state.toggle(ctx, "保留被踢群记录", "被移出群时本地记录不清除并自动导出",
                Config.keepkicked, "keepkicked"));
        c3.addView(Ui.dividerRow(ctx));
        c3.addView(state.toggle(ctx, "退群 / 被移出提醒", "有成员退出时提醒并记录",
                Config.leavenotify, "leavenotify"));
        box.addView(c3);

        // ── 同事 / 组织 ──
        box.addView(Ui.section(ctx, "同事与组织"));
        LinearLayout c4 = Ui.card(ctx);
        c4.addView(state.toggle(ctx, "组织档案", "在本机保存成员资料和离职记录，仅在获授权时开启",
                Config.resign, "resign"));
        box.addView(c4);
    }

    private static void saveOption(final Context context, final String key, final Object value,
                                   final Runnable onSaved) {
        ConfigSync.execute(new Runnable() {
            @Override public void run() {
                final boolean saved = Config.edit(key, value);
                DataViews.MAIN.post(new Runnable() {
                    @Override public void run() {
                        android.app.Activity activity = DataMigration.activityOf(context);
                        if (activity != null && DataMigration.isActivityGone(activity)) return;
                        if (saved) onSaved.run();
                        else Toast.makeText(context, "设置未保存，请重试", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    private static void showMessageTimeFormat(final Context ctx, final TextView subtitleView) {
        final EditText input = new EditText(ctx);
        input.setSingleLine(true);
        input.setText(Config.messageTimePattern);
        input.setTextColor(Ui.titleColor(ctx));
        input.setHintTextColor(Ui.muteColor(ctx));
        int pad = Ui.dp(ctx, 16);
        input.setPadding(pad, pad, pad, pad);
        final TextView preview = new TextView(ctx);
        preview.setTextColor(Ui.subColor(ctx));
        preview.setPadding(pad, 0, pad, pad);
        final Runnable update = new Runnable() {
            @Override public void run() {
                String pattern = input.getText().toString();
                preview.setText(MessageTimeFormat.valid(pattern)
                        ? "预览：" + MessageTimeFormat.format(System.currentTimeMillis() / 1000, pattern)
                            + "\n相对日期：{relative} HH:mm:ss（今天、昨天、前天、周一、上周一）\n常用：HH:mm:ss / MM-dd HH:mm / yyyy-MM-dd HH:mm:ss"
                        : "格式无效，请检查字母或引号。示例：yyyy-MM-dd HH:mm:ss");
            }
        };
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { update.run(); }
            @Override public void afterTextChanged(android.text.Editable e) {}
        });
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(input);
        box.addView(preview);
        box.addView(Ui.navRow(ctx, "选择常用格式", "相对日期、完整日期、仅时间", Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View v) {
                final String[] patterns = { "{relative} HH:mm:ss", "{relative} HH:mm", "yyyy-MM-dd HH:mm:ss", "MM-dd HH:mm", "HH:mm:ss" };
                Ui.showDialog(new AlertDialog.Builder(ctx).setTitle("常用时间格式")
                        .setItems(patterns, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int which) { input.setText(patterns[which]); }
                }));
            }
        }));
        update.run();
        final AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(ctx).setTitle("消息时间格式")
                .setView(box).setPositiveButton("保存", null).setNegativeButton("取消", null)
                .setNeutralButton("恢复默认", null));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String pattern = input.getText().toString().trim();
                if (!MessageTimeFormat.valid(pattern)) { input.setError("时间格式无效"); return; }
                saveOption(ctx, "messageTimePattern", pattern, new Runnable() {
                    @Override public void run() {
                        if (subtitleView != null) subtitleView.setText(Config.messageTimePattern);
                        dialog.dismiss();
                    }
                });
            }
        });
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { input.setText(MessageTimeFormat.DEFAULT); }
        });
    }

    // ── 记录页 ──────────────────────────────────────────────────────
    private static void buildRecords(final Context ctx, LinearLayout box, boolean standalone, Tabs state) {
        ConfigSync.execute(new Runnable() {
            @Override public void run() { ArchiveSync.requestPull(ctx.getApplicationContext()); }
        });
        box.addView(Ui.section(ctx, "消息记录"));
        LinearLayout c1 = Ui.card(ctx);
        final Ui.NavRow notifications = Ui.navRow(ctx, "后台消息存档", "正在读取…",
                Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View v) { RecordDialogs.showNotifArchive(ctx); }
        });
        c1.addView(notifications);
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(Ui.navRow(ctx, "被踢群聊天记录", "自动导出的群聊存档", Ui.ACCENT,
                new View.OnClickListener() {
            @Override public void onClick(View v) { RecordDialogs.showKickedExports(ctx); }
        }));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(Ui.navRow(ctx, "退群 / 移除记录", "开启退群提醒后的事件日志", Ui.ACCENT,
                new View.OnClickListener() {
            @Override public void onClick(View v) { RecordDialogs.showLeaveLog(ctx); }
        }));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(Ui.navRow(ctx, "屏蔽日志", "最近 200 条 · 消息速览 / 相关知识", Ui.ACCENT,
                new View.OnClickListener() {
            @Override public void onClick(View v) { BlockLog.show(ctx); }
        }));
        box.addView(c1);

        box.addView(Ui.section(ctx, "同事档案"));
        LinearLayout c2 = Ui.card(ctx);
        state.attachArchive(ArchiveSettings.add(ctx, c2, notifications, state.isArchiveForeground()));
        box.addView(c2);
        if (standalone) {
            box.addView(Ui.footer(ctx, "记录与档案按账号隔离，在飞书内打开模块设置可查看宿主记录。"));
        }
        box.addView(Ui.footer(ctx, "记录仅存本地，不上传"));
    }

    private static void buildSettings(final Context ctx, LinearLayout box, final boolean tampered,
                                      final Tabs state) {
        box.addView(Ui.section(ctx, "数据"));
        LinearLayout c1 = Ui.card(ctx);
        c1.addView(Ui.navRow(ctx, "数据管理", "存储占用、备份恢复与清理", Ui.ACCENT,
                new View.OnClickListener() {
            @Override public void onClick(View view) {
                DataManagementPage.show(ctx, new Runnable() {
                    @Override public void run() { if (!state.closed) state.reload(ctx); }
                });
            }
        }));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(Ui.navRow(ctx, "复制配置", "复制到剪贴板", Ui.ACCENT,
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                ConfigSync.execute(new Runnable() {
                    @Override public void run() {
                        final String value = Config.snapshot();
                        DataViews.MAIN.post(new Runnable() {
                            @Override public void run() {
                                if (state.closed) return;
                                try {
                                    android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                                            ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("FeishuKit", value));
                                    Toast.makeText(ctx, "配置 JSON 已复制", Toast.LENGTH_SHORT).show();
                                } catch (RuntimeException failure) {
                                    Toast.makeText(ctx, "复制失败", Toast.LENGTH_SHORT).show();
                                }
                            }
                        });
                    }
                });
            }
        }));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(Ui.navRow(ctx, "从剪贴板导入配置", "仅修改剪贴板中包含的选项", Ui.ACCENT,
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                    android.content.ClipData clip = cm == null ? null : cm.getPrimaryClip();
                    CharSequence text = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).getText();
                    if (text == null) {
                        Toast.makeText(ctx, "剪贴板中没有配置文本", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    final String json = text.toString();
                    ConfigSync.execute(new Runnable() {
                        @Override public void run() {
                            boolean ok = Config.applyImportedSnapshot(json);
                            state.publish(null, ok ? "配置已导入" : "未导入，请检查配置内容和存储空间");
                        }
                    });
                } catch (Throwable t) {
                    Toast.makeText(ctx, "导入失败：剪贴板无有效 JSON", Toast.LENGTH_SHORT).show();
                }
            }
        }));
        box.addView(c1);

        // 系统
        box.addView(Ui.section(ctx, "系统"));
        LinearLayout c2 = Ui.card(ctx);
        c2.addView(Ui.navRow(ctx, "运行状态", "版本与配置同步", Ui.ACCENT,
                new View.OnClickListener() {
            @Override public void onClick(View v) { RuntimeStatus.show(ctx); }
        }));
        c2.addView(Ui.dividerRow(ctx));
        c2.addView(Ui.navRow(ctx, "检查更新", "当前 v" + DataViews.moduleVersion(), Ui.ACCENT,
                new View.OnClickListener() {
            @Override public void onClick(View v) { UpdateChecker.checkUpdate(ctx, false); }
        }));
        c2.addView(Ui.dividerRow(ctx));
        c2.addView(state.toggle(ctx, "诊断日志", "记录运行信息，便于排查问题",
                Config.diaglog, "diaglog"));
        c2.addView(Ui.dividerRow(ctx));
        c2.addView(Ui.navRow(ctx, "查看诊断日志", "分享前请检查个人信息", Ui.ACCENT,
                new View.OnClickListener() {
            @Override public void onClick(View v) { RecordDialogs.showDiagLog(ctx); }
        }));
        c2.addView(Ui.dividerRow(ctx));
        c2.addView(Ui.navRow(ctx, "关于 FeishuKit", null, Ui.ACCENT, new View.OnClickListener() {
            @Override public void onClick(View view) {
                LinearLayout content = Ui.page(ctx);
                AboutPage.build(ctx, content, tampered);
                ScrollView scroll = new ScrollView(ctx);
                scroll.addView(content);
                Ui.showDialog(new AlertDialog.Builder(ctx).setView(scroll).setPositiveButton("关闭", null));
            }
        }));
        box.addView(c2);
    }

    // ── 解除限制二级面板 ────────────────────────────────────────────
    static void showUnlockPanel(final Context ctx) {
        final Tabs state = new Tabs(null);
        final LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(ctx, 12);
        box.setPadding(p, Ui.dp(ctx, 4), p, Ui.dp(ctx, 4));

        box.addView(Ui.section(ctx, "解除限制"));
        LinearLayout c1 = Ui.card(ctx);
        c1.addView(state.toggle(ctx, "解除下载限制", "加密聊天禁止另存时强制放行",
                Config.downloadunlock, "downloadunlock"));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(state.toggle(ctx, "解除保密模式限制", "恢复保密群的复制 / 转发，改后重进聊天生效",
                Config.restrictunlock, "restrictunlock"));
        c1.addView(Ui.dividerRow(ctx));
        c1.addView(state.toggle(ctx, "强制截图", "剥离 FLAG_SECURE，仅影响飞书进程",
                Config.forcescreenshot, "forcescreenshot"));
        View dfs = Ui.navRow(ctx, "个别界面仍截不了？",
                "可选装系统级 DisableFlagSecure", Ui.muteColor(ctx), new View.OnClickListener() {
            @Override public void onClick(View v) {
                DataViews.openUrl(ctx, "https://github.com/LSPosed/DisableFlagSecure");
            }
        });
        Ui.indent(dfs, ctx);
        c1.addView(dfs);
        box.addView(c1);

        box.addView(Ui.section(ctx, "审计无痕"));
        LinearLayout c2 = Ui.card(ctx);
        c2.addView(state.toggle(ctx, "全部操作不上报审计", "总闸：一处掐掉所有企业审计上报",
                Config.noauditall, "noauditall"));
        c2.addView(Ui.dividerRow(ctx));
        c2.addView(state.toggle(ctx, "连截图动作都不检测", "更彻底：截图检测器不启动，改后重启飞书生效",
                Config.screenshotnoaudit, "screenshotnoaudit"));
        box.addView(c2);

        box.addView(Ui.section(ctx, "下载另存"));
        LinearLayout c3 = Ui.card(ctx);
        c3.addView(state.toggle(ctx, "另存到系统「下载」", "复制一份到公共 Download 目录",
                Config.pubdownload, "pubdownload"));
        c3.addView(Ui.dividerRow(ctx));
        final Ui.NavRow sub = Ui.navRow(ctx, "保存子目录", subdirDisplay(), Ui.ACCENT, null);
        final TextView subSubtitle = sub.subtitle;
        sub.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                final EditText et = new EditText(ctx);
                et.setHint("留空 = Download 根目录；如：Lark");
                et.setText(Config.pubdownloadSubdir);
                et.setTextColor(Ui.titleColor(ctx));
                et.setHintTextColor(Ui.muteColor(ctx));
                int pad = Ui.dp(ctx, 16);
                et.setPadding(pad, pad, pad, pad);
                Ui.showDialog(new AlertDialog.Builder(ctx)
                        .setTitle("保存子目录名")
                        .setView(et)
                        .setPositiveButton("确定", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface d, int w) {
                                saveOption(ctx, "pubdownloadSubdir", et.getText().toString(), new Runnable() {
                                    @Override public void run() {
                                        if (subSubtitle != null) subSubtitle.setText(subdirDisplay());
                                        Toast.makeText(ctx, "已设为 " + subdirDisplay(), Toast.LENGTH_SHORT).show();
                                    }
                                });
                            }
                        })
                        .setNegativeButton("取消", null));
            }
        });
        sub.setClickable(true);
        state.bindings.add(new Runnable() {
            @Override public void run() { Ui.setRowEnabled(sub, Config.pubdownload); }
        });
        Ui.setRowEnabled(sub, Config.pubdownload);
        c3.addView(sub);
        box.addView(c3);

        box.addView(Ui.footer(ctx, "解除限制均为纯本地行为，不影响对方"));

        ScrollView sv = new ScrollView(ctx);
        sv.addView(box);
        AlertDialog panel = Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle("解除限制")
                .setView(sv)
                .setPositiveButton("返回", null));
        panel.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface dialog) { state.close(); }
        });
    }

    private static String subdirDisplay() {
        String s = Config.pubdownloadSubdir;
        return (s == null || s.isEmpty()) ? "Download/（根目录）" : "Download/" + s;
    }

    /** 撤回提示文案编辑：支持 {name} 占位发送人。 */
    private static final String[] RECALL_COLOR_NAMES = {"红色", "蓝色", "绿色", "橙色", "灰色"};
    private static final String[] RECALL_COLORS = {"#E5484D", "#3B82F6", "#2CA36B", "#E88732", "#8A9199"};

    private static View recallBorderColorRow(final Context ctx, Tabs state) {
        final Ui.NavRow row = Ui.navRow(ctx, "撤回边框颜色", "当前：" + recallColorName(),
                Ui.ACCENT, null);
        final TextView subtitle = row.subtitle;
        final View swatch = new View(ctx);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(Ui.dp(ctx, 18), Ui.dp(ctx, 18));
        size.rightMargin = Ui.dp(ctx, 12);
        swatch.setLayoutParams(size);
        row.addView(swatch, 0);
        updateRecallColorSwatch(swatch);
        state.bindings.add(new Runnable() {
            String color = Config.recallBorderColor;
            @Override public void run() {
                if (color.equals(Config.recallBorderColor)) return;
                color = Config.recallBorderColor;
                Ui.textIfChanged(subtitle, "当前：" + recallColorName());
                updateRecallColorSwatch(swatch);
            }
        });
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showRecallColors(ctx, subtitle, swatch); }
        });
        row.setClickable(true);
        return row;
    }

    private static View peekModeRow(final Context ctx, final Tabs state) {
        final String[] modes = {"原生显示", "原地展开收起", "完全隐藏"};
        final Ui.NavRow row = Ui.navRow(ctx, "AI 预览与速览", modes[Config.aiPeekMode], Ui.ACCENT, null);
        final Runnable update = new Runnable() {
            @Override public void run() {
                if (!state.closed) Ui.textIfChanged(row.subtitle, modes[Config.aiPeekMode]);
            }
        };
        state.bindings.add(update);
        final android.content.DialogInterface.OnClickListener choose = new android.content.DialogInterface.OnClickListener() {
            @Override public void onClick(android.content.DialogInterface dialog, int which) {
                dialog.dismiss();
                if (which != Config.aiPeekMode) saveOption(ctx, "aiPeekMode", which, update);
            }
        };
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                Ui.showDialog(new AlertDialog.Builder(ctx).setTitle("AI 预览与速览")
                        .setSingleChoiceItems(modes, Config.aiPeekMode, choose)
                        .setNegativeButton("取消", null));
            }
        });
        return row;
    }

    private static void showRecallDisplayMode(final Context ctx,
                                              final Runnable onChanged) {
        final String[] labels = {"仅撤回提示", "消息颜色标识"};
        int checked = Config.recallDisplayMode == Config.RECALL_MODE_HINT ? 0 : 1;
        Ui.showDialog(new AlertDialog.Builder(ctx).setTitle("撤回显示模式")
                .setSingleChoiceItems(labels, checked, new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface dialog, int which) {
                        saveOption(ctx, "recallDisplayMode", which == 0 ? Config.RECALL_MODE_HINT : Config.RECALL_MODE_COLOR,
                                new Runnable() {
                            @Override public void run() {
                                if (onChanged != null) onChanged.run();
                                dialog.dismiss();
                            }
                        });
                    }
                }).setNegativeButton("取消", null));
    }

    private static String recallColorName() {
        for (int i = 0; i < RECALL_COLORS.length; i++)
            if (RECALL_COLORS[i].equals(Config.recallBorderColor)) return RECALL_COLOR_NAMES[i];
        return Config.recallBorderColor;
    }

    private static void updateRecallColorSwatch(View swatch) {
        android.graphics.drawable.GradientDrawable fill = new android.graphics.drawable.GradientDrawable();
        fill.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        fill.setColor(Color.parseColor(Config.sanitizeRecallBorderColor(Config.recallBorderColor)));
        swatch.setBackground(fill);
    }

    private static void showRecallColors(final Context ctx, final TextView subtitle, final View selected) {
        LinearLayout options = new LinearLayout(ctx);
        options.setOrientation(LinearLayout.VERTICAL);
        final AlertDialog dialog = new AlertDialog.Builder(ctx).setTitle("撤回边框颜色")
                .setView(options).setNegativeButton("关闭", null).create();
        for (int i = 0; i < RECALL_COLORS.length; i++) {
            final String color = RECALL_COLORS[i];
            LinearLayout option = new LinearLayout(ctx);
            option.setGravity(Gravity.CENTER_VERTICAL);
            option.setPadding(Ui.dp(ctx, 20), Ui.dp(ctx, 12), Ui.dp(ctx, 20), Ui.dp(ctx, 12));
            View swatch = new View(ctx);
            android.graphics.drawable.GradientDrawable fill = new android.graphics.drawable.GradientDrawable();
            fill.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            fill.setColor(Color.parseColor(color));
            swatch.setBackground(fill);
            LinearLayout.LayoutParams circle = new LinearLayout.LayoutParams(Ui.dp(ctx, 24), Ui.dp(ctx, 24));
            circle.rightMargin = Ui.dp(ctx, 16);
            option.addView(swatch, circle);
            TextView label = new TextView(ctx);
            label.setText(RECALL_COLOR_NAMES[i] + (color.equals(Config.recallBorderColor) ? "  ✓" : ""));
            label.setTextSize(16);
            label.setTextColor(Ui.titleColor(ctx));
            option.addView(label);
            option.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    saveOption(ctx, "recallBorderColor", color, new Runnable() {
                        @Override public void run() {
                            if (subtitle != null) subtitle.setText("当前：" + recallColorName());
                            updateRecallColorSwatch(selected);
                            dialog.dismiss();
                        }
                    });
                }
            });
            options.addView(option);
        }
        Ui.showDialog(dialog);
    }

    static void showRecallHintTextEditor(final Context ctx) {
        showRecallHintTextEditor(ctx, null);
    }

    static void showRecallHintTextEditor(final Context ctx, final TextView subtitleView) {
        final EditText et = new EditText(ctx);
        et.setHint("例如：撤回了一条消息；或 {name} 撤回了消息");
        et.setText(Config.recallHintText);
        et.setTextColor(Ui.titleColor(ctx));
        et.setHintTextColor(Ui.muteColor(ctx));
        int p = Ui.dp(ctx, 16);
        et.setPadding(p, p, p, p);
        TextView tip = new TextView(ctx);
        tip.setText("{name} 仅在系统撤回通知替换时生效；原气泡提示模式会自动忽略占位符。");
        tip.setTextSize(12);
        tip.setTextColor(Ui.subColor(ctx));
        tip.setPadding(p, 0, p, p / 2);
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(et);
        wrap.addView(tip);
        Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle("撤回提示文案")
                .setView(wrap)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        saveOption(ctx, "recallHintText", et.getText().toString(), new Runnable() {
                            @Override public void run() {
                                if (subtitleView != null) subtitleView.setText("当前：" + Config.recallHintText);
                                Toast.makeText(ctx, "提示文案: " + Config.recallHintText, Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                })
                .setNeutralButton("恢复默认", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        saveOption(ctx, "recallHintText", "撤回了一条消息", new Runnable() {
                            @Override public void run() {
                                if (subtitleView != null) subtitleView.setText("当前：" + Config.recallHintText);
                                Toast.makeText(ctx, "已恢复默认提示文案", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                })
                .setNegativeButton("取消", null));
    }

    /** 飞书进程内读 AntiRecall.TAMPER；桌面进程加载失败时视为未篡改。 */
    private static boolean readTampered() {
        try {
            Class<?> c = Class.forName("com.chekayo.feishuantirecall.AntiRecall");
            return c.getField("TAMPER").getInt(null) == 2;
        } catch (Throwable t) { return false; }
    }

    private static View buildHeader(Context ctx) {
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(Color.TRANSPARENT);

        LinearLayout h = new LinearLayout(ctx);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        int px = Ui.dp(ctx, 16), py = Ui.dp(ctx, 14);
        h.setPadding(px, py, px, py);

        try {
            int logoId = ctx.getResources().getIdentifier("module_logo", "drawable", ctx.getPackageName());
            if (logoId != 0) {
                android.widget.ImageView logo = new android.widget.ImageView(ctx);
                logo.setImageResource(logoId);
                logo.setAdjustViewBounds(true);
                logo.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
                int sz = Ui.dp(ctx, 36);
                h.addView(logo, new LinearLayout.LayoutParams(sz, sz));
                View gap = new View(ctx);
                h.addView(gap, new LinearLayout.LayoutParams(Ui.dp(ctx, 12), 1));
            }
        } catch (Throwable ignored) { }

        TextView title = new TextView(ctx);
        title.setText("FeishuKit");
        title.setTextSize(22);
        title.setTextColor(Ui.titleColor(ctx));
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        h.addView(title);

        wrap.addView(h, new LinearLayout.LayoutParams(-1, -2));
        View line = new View(ctx);
        line.setBackgroundColor(Ui.divider(ctx));
        wrap.addView(line, new LinearLayout.LayoutParams(-1, 1));
        return wrap;
    }
}
