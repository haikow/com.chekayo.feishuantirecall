package com.chekayo.feishuantirecall;

import static com.chekayo.feishuantirecall.ArchiveAdapter.ProfileListItem;
import static com.chekayo.feishuantirecall.ArchiveAdapter.ProfileRow;
import static com.chekayo.feishuantirecall.DataViews.*;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 统一的「同事档案」近全屏四标签视图：动态 / 同事 / 离职 / 全部。
 * 支持多账号与历史范围切换、组织动态类型筛选与一键已读、离职时间倒序、部门树/平铺切换与防抖搜索。
 */
final class ArchiveListPage {
    static final int TAB_EVENTS = 0;
    static final int TAB_ACTIVE = 1;
    static final int TAB_RESIGNED = 2;
    static final int TAB_ALL = 3;

    private static final String FILTER_ALL = "all";
    private static final String FILTER_RESIGNED = "resigned";
    private static final String FILTER_JOINED = "joined";
    private static final String FILTER_CHANGE = "change";

    private ArchiveListPage() { }

    static void showResignedList(final Context ctx) {
        showArchive(ctx, TAB_RESIGNED);
    }

    static void showAllProfiles(final Context ctx) {
        showArchive(ctx, TAB_ACTIVE);
    }

    private interface ScopeSelectionListener {
        void onSelected(String scopeId);
    }

    private static final class EventRow {
        final long eventId;
        final String type;
        final String memberId;
        final String memberName;
        final String before;
        final String after;
        final long at;
        boolean acknowledged;
        final File scopeDir;
        final JSONObject raw;

        EventRow(long eventId, String type, String memberId, String memberName,
                 String before, String after, long at, boolean acknowledged,
                 File scopeDir, JSONObject raw) {
            this.eventId = eventId;
            this.type = type;
            this.memberId = memberId;
            this.memberName = memberName;
            this.before = before;
            this.after = after;
            this.at = at;
            this.acknowledged = acknowledged;
            this.scopeDir = scopeDir;
            this.raw = raw;
        }
    }

    private static final class ArchiveSnapshot {
        final String revision;
        final String scopeId;
        final String shortLabel;
        final List<HistoricalArchiveScanner.ScopeOption> options;
        final List<ProfileRow> activeRows;
        final List<ProfileRow> resignedRows;
        final List<ProfileRow> allRows;
        final Map<String, ProfileRow> rowByUid;
        final List<EventRow> events;
        final Map<String, List<JSONObject>> eventsByMember;
        final int unreadEvents;
        final boolean baselineComplete;
        final String syncHint;
        final ProfileDepartmentPaths departments;

        ArchiveSnapshot(String revision, String scopeId, String shortLabel,
                        List<HistoricalArchiveScanner.ScopeOption> options,
                        List<ProfileRow> activeRows, List<ProfileRow> resignedRows,
                        List<ProfileRow> allRows, Map<String, ProfileRow> rowByUid,
                        List<EventRow> events, Map<String, List<JSONObject>> eventsByMember,
                        int unreadEvents, boolean baselineComplete, String syncHint,
                        ProfileDepartmentPaths departments) {
            this.revision = revision;
            this.scopeId = scopeId;
            this.shortLabel = shortLabel;
            this.options = options;
            this.activeRows = activeRows;
            this.resignedRows = resignedRows;
            this.allRows = allRows;
            this.rowByUid = rowByUid;
            this.events = events;
            this.eventsByMember = eventsByMember;
            this.unreadEvents = unreadEvents;
            this.baselineComplete = baselineComplete;
            this.syncHint = syncHint;
            this.departments = departments;
        }
    }

    private static final class EventListAdapter extends BaseAdapter {
        private final Context ctx;
        private List<EventRow> items = Collections.emptyList();

        EventListAdapter(Context ctx) { this.ctx = ctx; }

        void setItems(List<EventRow> next) {
            items = next != null ? next : Collections.<EventRow>emptyList();
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public EventRow getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            EventHolder h;
            if (convertView == null) {
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(Ui.dp(ctx, 10), Ui.dp(ctx, 10), Ui.dp(ctx, 10), Ui.dp(ctx, 10));

                LinearLayout top = new LinearLayout(ctx);
                top.setOrientation(LinearLayout.HORIZONTAL);
                top.setGravity(Gravity.CENTER_VERTICAL);

                TextView badge = new TextView(ctx);
                badge.setTextSize(11);
                badge.setTypeface(null, Typeface.BOLD);
                badge.setPadding(Ui.dp(ctx, 6), Ui.dp(ctx, 2), Ui.dp(ctx, 6), Ui.dp(ctx, 2));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, -2);
                blp.rightMargin = Ui.dp(ctx, 8);
                top.addView(badge, blp);

                TextView name = new TextView(ctx);
                name.setTextSize(14);
                name.setTypeface(null, Typeface.BOLD);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                name.setTextColor(Ui.titleColor(ctx));
                top.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));

                TextView dot = new TextView(ctx);
                dot.setText("●");
                dot.setTextSize(9);
                dot.setTextColor(Ui.accent(ctx));
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-2, -2);
                dlp.rightMargin = Ui.dp(ctx, 6);
                top.addView(dot, dlp);

                TextView time = new TextView(ctx);
                time.setTextSize(11);
                time.setTextColor(Ui.muteColor(ctx));
                top.addView(time, new LinearLayout.LayoutParams(-2, -2));

                row.addView(top, new LinearLayout.LayoutParams(-1, -2));

                TextView detail = new TextView(ctx);
                detail.setTextSize(13);
                detail.setTextColor(Ui.subColor(ctx));
                LinearLayout.LayoutParams dtlp = new LinearLayout.LayoutParams(-1, -2);
                dtlp.topMargin = Ui.dp(ctx, 4);
                row.addView(detail, dtlp);

                h = new EventHolder(badge, name, dot, time, detail);
                row.setTag(h);
                convertView = row;
            } else {
                h = (EventHolder) convertView.getTag();
            }

            EventRow ev = items.get(position);
            bindBadge(ctx, h.badge, ev.type);
            h.name.setText(!ev.memberName.isEmpty() ? ev.memberName : ev.memberId);
            h.dot.setVisibility(ev.acknowledged ? View.GONE : View.VISIBLE);
            h.time.setText(formatEventTime(ev.at));

            String desc = formatEventDetail(ev);
            if (desc.isEmpty()) {
                h.detail.setVisibility(View.GONE);
            } else {
                h.detail.setVisibility(View.VISIBLE);
                h.detail.setText(desc);
            }
            return convertView;
        }
    }

    private static final class EventHolder {
        final TextView badge, name, dot, time, detail;
        EventHolder(TextView badge, TextView name, TextView dot, TextView time, TextView detail) {
            this.badge = badge;
            this.name = name;
            this.dot = dot;
            this.time = time;
            this.detail = detail;
        }
    }

    private static void bindBadge(Context ctx, TextView tv, String type) {
        String norm = EmploymentEvents.normalizeEventType(type);
        boolean night = Ui.isNight(ctx);
        int bgColor;
        int textColor;
        if (EmploymentEvents.TYPE_JOINED.equals(norm)) {
            bgColor = night ? 0xFF1A3A2A : 0xFFE6F7EE;
            textColor = night ? 0xFF6EE7B7 : 0xFF0F7A4A;
        } else if (EmploymentEvents.TYPE_DEPT_CHANGED.equals(norm)) {
            bgColor = night ? 0xFF1E3250 : 0xFFE8F1FF;
            textColor = night ? 0xFF93C5FD : 0xFF1D62D6;
        } else if (EmploymentEvents.TYPE_POSITION_CHANGED.equals(norm)) {
            bgColor = night ? 0xFF423117 : 0xFFFFF4E0;
            textColor = night ? 0xFFFCD34D : 0xFFB45309;
        } else {
            bgColor = night ? 0xFF442024 : 0xFFFDECEC;
            textColor = night ? 0xFFFCA5A5 : 0xFFC83333;
        }
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Ui.dp(ctx, 6));
        bg.setColor(bgColor);
        tv.setBackground(bg);
        tv.setTextColor(textColor);
        tv.setText(EmploymentEvents.eventTypeLabel(norm));
    }

    private static String formatEventTime(long millis) {
        if (millis <= 0) return "";
        try {
            return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(millis));
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String formatEventDetail(EventRow ev) {
        if (EmploymentEvents.TYPE_RESIGNED.equals(ev.type)) {
            return ev.before.isEmpty() ? "已离职" : ("原归属：" + ev.before);
        }
        if (EmploymentEvents.TYPE_JOINED.equals(ev.type)) {
            return ev.after.isEmpty() ? "加入当前组织" : ("加入：" + ev.after);
        }
        if (!ev.before.isEmpty() && !ev.after.isEmpty() && !ev.before.equals(ev.after)) {
            return ev.before + "  →  " + ev.after;
        }
        return !ev.after.isEmpty() ? ev.after : ev.before;
    }

    static void showArchive(final Context ctx, final int initialTab) {
        try {
            if (initialTab == TAB_RESIGNED || initialTab == TAB_EVENTS) {
                ArchiveSync.requestPull(ctx);
            }

            final int[] activeTab = { Math.max(TAB_EVENTS, Math.min(TAB_ALL, initialTab)) };
            final String[] eventFilter = { FILTER_ALL };
            final String[] selectedScopeId = { HistoricalArchiveScanner.SCOPE_ALL };

            final LinearLayout root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(Ui.cardBg(ctx));
            int pad = Ui.dp(ctx, 12);
            root.setPadding(pad, Ui.dp(ctx, 10), pad, Ui.dp(ctx, 8));

            // 1) 顶部栏：标题 + 范围切换 + 关闭
            LinearLayout header = new LinearLayout(ctx);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);

            TextView title = new TextView(ctx);
            title.setText("同事档案");
            title.setTextSize(17);
            title.setTypeface(null, Typeface.BOLD);
            title.setTextColor(Ui.titleColor(ctx));
            header.addView(title, new LinearLayout.LayoutParams(-2, -2));

            final TextView scopeChip = createScopeChip(ctx, "全部账号 ▾");
            LinearLayout.LayoutParams sclp = new LinearLayout.LayoutParams(0, -2, 1f);
            sclp.leftMargin = Ui.dp(ctx, 10);
            sclp.rightMargin = Ui.dp(ctx, 8);
            header.addView(scopeChip, sclp);

            final TextView closeBtn = new TextView(ctx);
            closeBtn.setText("×");
            closeBtn.setTextSize(22);
            closeBtn.setTextColor(Ui.subColor(ctx));
            closeBtn.setGravity(Gravity.CENTER);
            closeBtn.setMinWidth(Ui.dp(ctx, 36));
            closeBtn.setMinHeight(Ui.dp(ctx, 36));
            header.addView(closeBtn, new LinearLayout.LayoutParams(-2, -2));
            root.addView(header, new LinearLayout.LayoutParams(-1, -2));

            // 2) 四标签栏：动态 / 同事 / 离职 / 全部
            final LinearLayout tabBar = new LinearLayout(ctx);
            tabBar.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(-1, -2);
            tblp.topMargin = Ui.dp(ctx, 8);
            tblp.bottomMargin = Ui.dp(ctx, 6);
            root.addView(tabBar, tblp);

            final String[] baseTitles = { "动态", "同事", "离职", "全部" };
            final TextView[] tabViews = new TextView[4];
            for (int i = 0; i < 4; i++) {
                TextView tv = new TextView(ctx);
                tv.setText(baseTitles[i]);
                tv.setTextSize(13);
                tv.setGravity(Gravity.CENTER);
                tv.setSingleLine(true);
                tv.setPadding(Ui.dp(ctx, 4), Ui.dp(ctx, 8), Ui.dp(ctx, 4), Ui.dp(ctx, 8));
                tabViews[i] = tv;
                tabBar.addView(tv, new LinearLayout.LayoutParams(0, -2, 1f));
            }

            // 3) 动态筛选条（仅在「动态」Tab 显示）
            final LinearLayout eventControls = new LinearLayout(ctx);
            eventControls.setOrientation(LinearLayout.HORIZONTAL);
            eventControls.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams eclp = new LinearLayout.LayoutParams(-1, -2);
            eclp.bottomMargin = Ui.dp(ctx, 6);

            final String[] filterKeys = { FILTER_ALL, FILTER_RESIGNED, FILTER_JOINED, FILTER_CHANGE };
            final String[] filterLabels = { "全部", "离职", "入职", "调岗" };
            final TextView[] filterChips = new TextView[filterKeys.length];
            LinearLayout chipGroup = new LinearLayout(ctx);
            chipGroup.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < filterKeys.length; i++) {
                TextView chip = new TextView(ctx);
                chip.setText(filterLabels[i]);
                chip.setTextSize(12);
                chip.setPadding(Ui.dp(ctx, 10), Ui.dp(ctx, 5), Ui.dp(ctx, 10), Ui.dp(ctx, 5));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                clp.rightMargin = Ui.dp(ctx, 6);
                chipGroup.addView(chip, clp);
                filterChips[i] = chip;
            }
            eventControls.addView(chipGroup, new LinearLayout.LayoutParams(0, -2, 1f));

            final TextView markAllRead = new TextView(ctx);
            markAllRead.setText("全部已读");
            markAllRead.setTextSize(12);
            markAllRead.setTextColor(Ui.accent(ctx));
            markAllRead.setPadding(Ui.dp(ctx, 8), Ui.dp(ctx, 5), Ui.dp(ctx, 4), Ui.dp(ctx, 5));
            markAllRead.setVisibility(View.GONE);
            eventControls.addView(markAllRead, new LinearLayout.LayoutParams(-2, -2));
            root.addView(eventControls, eclp);

            // 4) 名单工具区（仅在 同事 / 离职 / 全部 Tab 显示）
            final LinearLayout memberControls = new LinearLayout(ctx);
            memberControls.setOrientation(LinearLayout.VERTICAL);
            final ArchiveAdapter memberAdapter = new ArchiveAdapter(ctx);
            memberControls.addView(createArchiveLayoutSelector(ctx, memberAdapter, "profiles_grouped"));
            final EditText search = createSearchInput(ctx, "搜索 姓名/公司/部门/邮箱/工号/职务");
            memberControls.addView(search, new LinearLayout.LayoutParams(-1, -2));
            root.addView(memberControls, new LinearLayout.LayoutParams(-1, -2));

            // 5) 状态提示 + 双 ListView（按 weight 占满剩余空间）
            final TextView status = createStatusView(ctx, "正在读取…");
            root.addView(status, new LinearLayout.LayoutParams(-1, 0, 1f));

            final ListView eventListView = createDialogListView(ctx, true);
            final EventListAdapter eventAdapter = new EventListAdapter(ctx);
            eventListView.setAdapter(eventAdapter);
            eventListView.setVisibility(View.GONE);
            root.addView(eventListView, new LinearLayout.LayoutParams(-1, 0, 1f));

            final ListView memberListView = createDialogListView(ctx, true);
            memberListView.setAdapter(memberAdapter);
            memberListView.setVisibility(View.GONE);
            root.addView(memberListView, new LinearLayout.LayoutParams(-1, 0, 1f));

            // 6) 底部轻量同步提示
            final TextView footer = new TextView(ctx);
            footer.setTextSize(11);
            footer.setTextColor(Ui.muteColor(ctx));
            footer.setSingleLine(true);
            footer.setEllipsize(TextUtils.TruncateAt.END);
            footer.setPadding(Ui.dp(ctx, 2), Ui.dp(ctx, 6), Ui.dp(ctx, 2), 0);
            root.addView(footer, new LinearLayout.LayoutParams(-1, -2));

            final ArchiveSnapshot[] currentSnap = { null };
            final String[] lastRevision = { null };
            final String[] currentQuery = { "" };
            final AtomicBoolean dismissed = new AtomicBoolean(false);
            final AtomicBoolean loading = new AtomicBoolean(false);
            final String[] lastAccountKey = { ArchiveRuntime.key(ctx) };

            final Runnable updateStylesAndList = new Runnable() {
                @Override public void run() {
                    if (dismissed.get()) return;
                    ArchiveSnapshot snap = currentSnap[0];

                    // 更新四个 Tab 标题与选中态
                    int unread = snap == null ? 0 : snap.unreadEvents;
                    int cActive = snap == null ? 0 : snap.activeRows.size();
                    int cRes = snap == null ? 0 : snap.resignedRows.size();
                    int cAll = snap == null ? 0 : snap.allRows.size();
                    String[] titles = {
                            unread > 0 ? ("动态 (" + unread + ")") : "动态",
                            snap == null ? "同事" : ("同事 (" + cActive + ")"),
                            snap == null ? "离职" : ("离职 (" + cRes + ")"),
                            snap == null ? "全部" : ("全部 (" + cAll + ")")
                    };
                    for (int i = 0; i < 4; i++) {
                        boolean sel = activeTab[0] == i;
                        tabViews[i].setText(titles[i]);
                        tabViews[i].setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
                        tabViews[i].setTextColor(sel ? Ui.accent(ctx) : Ui.subColor(ctx));
                        GradientDrawable bg = new GradientDrawable();
                        bg.setCornerRadius(Ui.dp(ctx, 8));
                        bg.setColor(sel ? (Ui.isNight(ctx) ? 0xFF1F2E46 : 0xFFEAF2FF) : Color.TRANSPARENT);
                        tabViews[i].setBackground(bg);
                    }

                    // 更新动态筛选芯片样式
                    for (int i = 0; i < filterKeys.length; i++) {
                        boolean sel = filterKeys[i].equals(eventFilter[0]);
                        filterChips[i].setTextColor(sel ? Color.WHITE : Ui.subColor(ctx));
                        filterChips[i].setTypeface(null, sel ? Typeface.BOLD : Typeface.NORMAL);
                        GradientDrawable bg = new GradientDrawable();
                        bg.setCornerRadius(Ui.dp(ctx, 12));
                        bg.setColor(sel ? Ui.accent(ctx) : (Ui.isNight(ctx) ? 0xFF242B38 : 0xFFF1F3F6));
                        filterChips[i].setBackground(bg);
                    }

                    boolean onEvents = activeTab[0] == TAB_EVENTS;
                    eventControls.setVisibility(onEvents ? View.VISIBLE : View.GONE);
                    memberControls.setVisibility(onEvents ? View.GONE : View.VISIBLE);
                    markAllRead.setVisibility(onEvents && unread > 0 ? View.VISIBLE : View.GONE);

                    if (snap == null) {
                        status.setVisibility(View.VISIBLE);
                        eventListView.setVisibility(View.GONE);
                        memberListView.setVisibility(View.GONE);
                        return;
                    }

                    scopeChip.setText(snap.shortLabel + " ▾");
                    footer.setText(snap.syncHint);

                    if (onEvents) {
                        memberListView.setVisibility(View.GONE);
                        List<EventRow> filtered = filterEvents(snap.events, eventFilter[0]);
                        eventAdapter.setItems(filtered);
                        if (filtered.isEmpty()) {
                            eventListView.setVisibility(View.GONE);
                            status.setVisibility(View.VISIBLE);
                            if (!snap.baselineComplete && snap.events.isEmpty()) {
                                status.setText("首次快路径同步完成后将自动追踪组织动态\n（含离职、新入职、调岗与职务变动）");
                            } else if (FILTER_ALL.equals(eventFilter[0])) {
                                status.setText("暂无组织动态\n后续刷新检测到离职、入职或调岗后会记录在这里");
                            } else {
                                status.setText("该分类下暂无动态记录");
                            }
                        } else {
                            status.setVisibility(View.GONE);
                            eventListView.setVisibility(View.VISIBLE);
                        }
                    } else {
                        eventListView.setVisibility(View.GONE);
                        List<ProfileRow> source = activeTab[0] == TAB_ACTIVE ? snap.activeRows
                                : (activeTab[0] == TAB_RESIGNED ? snap.resignedRows : snap.allRows);
                        String q = currentQuery[0].trim().toLowerCase(Locale.ROOT);
                        List<ProfileRow> filtered;
                        if (q.isEmpty()) {
                            filtered = source;
                        } else {
                            filtered = new ArrayList<ProfileRow>();
                            for (ProfileRow r : source) {
                                if (r.haystack.contains(q)) filtered.add(r);
                            }
                        }
                        memberAdapter.setItems(filtered, !q.isEmpty());
                        if (filtered.isEmpty()) {
                            memberListView.setVisibility(View.GONE);
                            status.setVisibility(View.VISIBLE);
                            status.setText(q.isEmpty()
                                    ? (activeTab[0] == TAB_RESIGNED ? "当前范围暂无离职记录" : "当前范围暂无档案数据")
                                    : "无匹配结果");
                        } else {
                            status.setVisibility(View.GONE);
                            memberListView.setVisibility(View.VISIBLE);
                        }
                    }
                }
            };

            final Runnable reload = new Runnable() {
                @Override public void run() {
                    if (dismissed.get() || !loading.compareAndSet(false, true)) return;
                    final String reqScope = selectedScopeId[0];
                    final String prevRev = lastRevision[0];
                    IO.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                final ArchiveSnapshot res = loadArchiveInBackground(ctx, reqScope, prevRev);
                                MAIN.post(new Runnable() {
                                    @Override public void run() {
                                        loading.set(false);
                                        if (dismissed.get()) return;
                                        if (res != null) {
                                            currentSnap[0] = res;
                                            lastRevision[0] = res.revision;
                                            selectedScopeId[0] = res.scopeId;
                                        }
                                        updateStylesAndList.run();
                                    }
                                });
                            } catch (final Throwable t) {
                                MAIN.post(new Runnable() {
                                    @Override public void run() {
                                        loading.set(false);
                                        if (dismissed.get()) return;
                                        if (currentSnap[0] == null) {
                                            status.setText("读取失败: " + t.getClass().getSimpleName());
                                            status.setVisibility(View.VISIBLE);
                                        }
                                    }
                                });
                            }
                        }
                    });
                }
            };

            // 绑定 Tab 点击
            for (int i = 0; i < 4; i++) {
                final int idx = i;
                tabViews[i].setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (activeTab[0] == idx) return;
                        activeTab[0] = idx;
                        updateStylesAndList.run();
                    }
                });
            }

            // 绑定动态筛选芯片
            for (int i = 0; i < filterKeys.length; i++) {
                final String key = filterKeys[i];
                filterChips[i].setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (key.equals(eventFilter[0])) return;
                        eventFilter[0] = key;
                        updateStylesAndList.run();
                    }
                });
            }

            // 绑定全部已读
            markAllRead.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    final ArchiveSnapshot snap = currentSnap[0];
                    if (snap == null || snap.unreadEvents == 0) return;
                    IO.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                java.util.Set<File> dirs = new java.util.HashSet<File>();
                                for (EventRow ev : snap.events) {
                                    if (!ev.acknowledged && ev.scopeDir != null) dirs.add(ev.scopeDir);
                                }
                                synchronized (Config.PROFILES_LOCK) {
                                    for (File dir : dirs) EmploymentEvents.acknowledgeAll(dir);
                                }
                                MAIN.post(new Runnable() {
                                    @Override public void run() {
                                        lastRevision[0] = null;
                                        reload.run();
                                    }
                                });
                            } catch (Throwable ignored) { }
                        }
                    });
                }
            });

            // 绑定范围选择
            scopeChip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    ArchiveSnapshot snap = currentSnap[0];
                    if (snap == null || snap.options == null || snap.options.isEmpty()) return;
                    showScopePickerDialog(ctx, selectedScopeId[0], snap.options,
                            activeTab[0] == TAB_RESIGNED, new ScopeSelectionListener() {
                        @Override public void onSelected(String nextScopeId) {
                            if (nextScopeId == null || nextScopeId.equals(selectedScopeId[0])) return;
                            selectedScopeId[0] = nextScopeId;
                            lastRevision[0] = null;
                            currentSnap[0] = null;
                            memberAdapter.reset();
                            status.setText("正在切换范围…");
                            updateStylesAndList.run();
                            reload.run();
                        }
                    });
                }
            });

            // 绑定搜索防抖
            final Runnable searchTask = new Runnable() {
                @Override public void run() { updateStylesAndList.run(); }
            };
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                    currentQuery[0] = s == null ? "" : s.toString();
                    MAIN.removeCallbacks(searchTask);
                    MAIN.postDelayed(searchTask, SEARCH_DEBOUNCE_MS);
                }
                @Override public void afterTextChanged(Editable s) { }
            });

            // 绑定动态行点击：标已读并进入详情
            eventListView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    final EventRow ev = eventAdapter.getItem(position);
                    if (ev == null) return;
                    if (!ev.acknowledged && ev.scopeDir != null) {
                        ev.acknowledged = true;
                        eventAdapter.notifyDataSetChanged();
                        IO.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    synchronized (Config.PROFILES_LOCK) {
                                        EmploymentEvents.acknowledge(ev.scopeDir,
                                                Collections.singletonList(Long.valueOf(ev.eventId)));
                                    }
                                } catch (Throwable ignored) { }
                                MAIN.post(new Runnable() {
                                    @Override public void run() {
                                        lastRevision[0] = null;
                                        reload.run();
                                    }
                                });
                            }
                        });
                    }
                    ArchiveSnapshot snap = currentSnap[0];
                    ProfileRow matched = snap == null ? null : snap.rowByUid.get(ev.memberId);
                    List<JSONObject> memberHistory = snap == null ? null : snap.eventsByMember.get(ev.memberId);
                    JSONObject pr = matched != null ? matched.profile : null;
                    JSONObject resEntry = matched != null ? matched.resignedEntry : null;
                    if (pr == null && resEntry == null) {
                        try {
                            pr = new JSONObject().put("id", ev.memberId).put("name", ev.memberName);
                        } catch (Exception ignored) { }
                    }
                    boolean watchCurrent = HistoricalArchiveScanner.SCOPE_CURRENT.equals(selectedScopeId[0]);
                    String resolvedDept = snap != null && snap.departments != null
                            ? snap.departments.resolveDisplayDepartment(firstNonEmptyField(resEntry, pr, "department"),
                                    firstNonEmptyField(resEntry, pr, "tenant_id"))
                            : null;
                    ProfileDetailPage.showProfileDetail(ctx, ev.memberId, pr, resEntry, watchCurrent, memberHistory, resolvedDept);
                }
            });

            // 绑定名单行点击
            memberListView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    ProfileListItem item = memberAdapter.getItem(position);
                    if (item == null) return;
                    if (item.group != null) {
                        memberAdapter.toggle(item);
                    } else if (item.person != null) {
                        ArchiveSnapshot snap = currentSnap[0];
                        String uid = item.person.uid;
                        String cardUid = ProfileDetailPage.resolveProfileCardUid(uid, item.person.profile, item.person.resignedEntry);
                        List<JSONObject> memberHistory = snap == null ? null
                                : snap.eventsByMember.get(cardUid.isEmpty() ? uid : cardUid);
                        boolean watchCurrent = HistoricalArchiveScanner.SCOPE_CURRENT.equals(selectedScopeId[0]);
                        String resolvedDept = snap != null && snap.departments != null
                                ? snap.departments.resolveDisplayDepartment(
                                        firstNonEmptyField(item.person.resignedEntry, item.person.profile, "department"),
                                        firstNonEmptyField(item.person.resignedEntry, item.person.profile, "tenant_id"))
                                : null;
                        ProfileDetailPage.showProfileDetail(ctx, uid, item.person.profile,
                                item.person.resignedEntry, watchCurrent, memberHistory, resolvedDept);
                    }
                }
            });

            final AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(ctx).setView(root));
            applyNearFullscreen(ctx, dialog);
            closeBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { dialog.dismiss(); }
            });

            final Runnable poll = new Runnable() {
                @Override public void run() {
                    if (dismissed.get() || !dialog.isShowing()) return;
                    String key = ArchiveRuntime.key(ctx);
                    if (!key.equals(lastAccountKey[0])) {
                        lastAccountKey[0] = key;
                        lastRevision[0] = null;
                        if (HistoricalArchiveScanner.SCOPE_CURRENT.equals(selectedScopeId[0])) {
                            currentSnap[0] = null;
                            memberAdapter.reset();
                            status.setText("正在切换账号…");
                            updateStylesAndList.run();
                        }
                    }
                    reload.run();
                    MAIN.postDelayed(this, 2000L);
                }
            };
            dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                @Override public void onDismiss(DialogInterface ignored) {
                    dismissed.set(true);
                    MAIN.removeCallbacks(searchTask);
                    MAIN.removeCallbacks(poll);
                }
            });

            updateStylesAndList.run();
            reload.run();
            MAIN.postDelayed(poll, 2000L);
        } catch (Throwable t) {
            android.util.Log.w("FeishuKit", "showArchive err " + t);
            Toast.makeText(ctx, "打开同事档案失败: " + t.getClass().getSimpleName(), Toast.LENGTH_SHORT).show();
        }
    }

    private static void applyNearFullscreen(Context ctx, AlertDialog dialog) {
        if (dialog == null) return;
        Window window = dialog.getWindow();
        if (window == null) return;
        try {
            int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
            int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
            int targetW = (int) (screenW * 0.96f);
            int targetH = (int) (screenH * 0.88f);
            window.setLayout(targetW, targetH);
            window.setGravity(Gravity.CENTER);
        } catch (Throwable ignored) { }
    }

    private static TextView createScopeChip(Context ctx, String text) {
        TextView bar = new TextView(ctx);
        bar.setText(text);
        bar.setTextSize(12);
        bar.setTextColor(Ui.accent(ctx));
        bar.setTypeface(null, Typeface.BOLD);
        bar.setSingleLine(true);
        bar.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(Ui.dp(ctx, 10), Ui.dp(ctx, 5), Ui.dp(ctx, 10), Ui.dp(ctx, 5));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Ui.dp(ctx, 10));
        bg.setColor(Ui.isNight(ctx) ? 0xFF1F2B40 : 0xFFEFF5FF);
        bg.setStroke(Math.max(1, Ui.dp(ctx, 1)), Ui.isNight(ctx) ? 0x553B82F6 : 0x333B82F6);
        bar.setBackground(bg);
        return bar;
    }

    private static void showScopePickerDialog(final Context ctx,
                                              final String currentScopeId,
                                              final List<HistoricalArchiveScanner.ScopeOption> options,
                                              final boolean forResigned,
                                              final ScopeSelectionListener listener) {
        if (options == null || options.isEmpty()) return;
        final String[] labels = new String[options.size()];
        int checked = 0;
        for (int i = 0; i < options.size(); i++) {
            HistoricalArchiveScanner.ScopeOption opt = options.get(i);
            int cnt = forResigned ? opt.resignedCount : opt.profileCount;
            labels[i] = opt.title + "（" + cnt + " 人）";
            if (opt.id.equals(currentScopeId)) checked = i;
        }
        Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle("切换查看范围")
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        d.dismiss();
                        if (which >= 0 && which < options.size() && listener != null) {
                            listener.onSelected(options.get(which).id);
                        }
                    }
                })
                .setNegativeButton("取消", null));
    }

    private static List<EventRow> filterEvents(List<EventRow> all, String filter) {
        if (all == null || all.isEmpty() || FILTER_ALL.equals(filter)) {
            return all != null ? all : Collections.<EventRow>emptyList();
        }
        List<EventRow> out = new ArrayList<EventRow>();
        for (EventRow ev : all) {
            if (FILTER_RESIGNED.equals(filter) && EmploymentEvents.TYPE_RESIGNED.equals(ev.type)) {
                out.add(ev);
            } else if (FILTER_JOINED.equals(filter) && EmploymentEvents.TYPE_JOINED.equals(ev.type)) {
                out.add(ev);
            } else if (FILTER_CHANGE.equals(filter)
                    && (EmploymentEvents.TYPE_DEPT_CHANGED.equals(ev.type)
                    || EmploymentEvents.TYPE_POSITION_CHANGED.equals(ev.type))) {
                out.add(ev);
            }
        }
        return out;
    }

    private static ArchiveSnapshot loadArchiveInBackground(Context ctx, String requestedScopeId,
                                                           String previousRevision) throws Exception {
        File filesDir = HistoricalArchiveScanner.resolveFilesDir(ctx);
        ArchiveScope currentScope = ArchiveRuntime.current(ctx != null ? ctx : Config.appContextForSync());
        HistoricalArchiveScanner.ScopedData scoped = HistoricalArchiveScanner.load(filesDir, currentScope, requestedScopeId);

        List<File> eventDirs = resolveEventDirectories(filesDir, currentScope, scoped.scopeId);
        StringBuilder revBuilder = new StringBuilder(scoped.revision);
        for (File dir : eventDirs) {
            File ef = new File(dir, "employment_events.json");
            File mf = new File(dir, "archive_sync_meta.json");
            revBuilder.append('|').append(dir.getName()).append(':')
                    .append(ef.lastModified()).append(':').append(ef.length()).append(':')
                    .append(mf.lastModified()).append(':').append(mf.length());
        }
        String fullRev = revBuilder.toString();
        if (previousRevision != null && previousRevision.equals(fullRev)) return null;

        final JSONObject profiles = scoped.profiles;
        final JSONObject resigned = scoped.resigned;
        ProfileDepartmentPaths departments = new ProfileDepartmentPaths(scoped.departmentsByTenant);

        List<ProfileRow> activeRows = new ArrayList<ProfileRow>();
        List<ProfileRow> resignedRows = new ArrayList<ProfileRow>();
        List<ProfileRow> allRows = new ArrayList<ProfileRow>();
        Map<String, ProfileRow> rowByUid = new HashMap<String, ProfileRow>();

        // 1) 构建离职名单（按离职时间倒序）
        List<String> resIds = new ArrayList<String>();
        Iterator<String> rit = resigned.keys();
        while (rit.hasNext()) resIds.add(rit.next());
        Collections.sort(resIds, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                long ua = optLong(resigned.optJSONObject(a), "resigned_at",
                        optLong(resigned.optJSONObject(a), "update_time"));
                long ub = optLong(resigned.optJSONObject(b), "resigned_at",
                        optLong(resigned.optJSONObject(b), "update_time"));
                int cmp = Long.compare(normalizeEpochSec(ub), normalizeEpochSec(ua));
                return cmp != 0 ? cmp : a.compareTo(b);
            }
        });
        for (String uid : resIds) {
            JSONObject r = resigned.optJSONObject(uid);
            JSONObject pr = profiles.optJSONObject(uid);
            ProfileRow row = buildResignedRow(uid, r, pr, departments);
            resignedRows.add(row);
            rowByUid.put(uid, row);
            String cardUid = ProfileDetailPage.resolveProfileCardUid(uid, pr, r);
            if (!cardUid.isEmpty()) rowByUid.put(cardUid, row);
        }

        // 2) 构建在职同事列表（按姓名排序）
        List<String> activeIds = new ArrayList<String>();
        Iterator<String> pit = profiles.keys();
        while (pit.hasNext()) {
            String uid = pit.next();
            if (resigned.has(uid)) continue;
            JSONObject pr = profiles.optJSONObject(uid);
            if (pr == null) continue;
            String kind = classifyProfile(pr);
            if (KIND_BOT.equals(kind) || KIND_EXTERNAL.equals(kind)) continue;
            if (KIND_RESIGNED.equals(kind)) {
                ProfileRow row = buildResignedRow(uid, null, pr, departments);
                resignedRows.add(row);
                rowByUid.put(uid, row);
                continue;
            }
            activeIds.add(uid);
        }
        Collections.sort(activeIds, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                String na = profiles.optJSONObject(a).optString("name", a);
                String nb = profiles.optJSONObject(b).optString("name", b);
                int cmp = na.compareTo(nb);
                return cmp != 0 ? cmp : a.compareTo(b);
            }
        });
        for (String uid : activeIds) {
            JSONObject pr = profiles.optJSONObject(uid);
            ProfileRow row = buildActiveRow(uid, pr, departments);
            activeRows.add(row);
            rowByUid.put(uid, row);
            String cardUid = ProfileDetailPage.resolveProfileCardUid(uid, pr, null);
            if (!cardUid.isEmpty()) rowByUid.put(cardUid, row);
        }

        allRows.addAll(activeRows);
        allRows.addAll(resignedRows);

        // 3) 聚合组织动态事件（按时间倒序）
        List<EventRow> events = new ArrayList<EventRow>();
        Map<String, List<JSONObject>> eventsByMember = new HashMap<String, List<JSONObject>>();
        int unread = 0;
        boolean baselineComplete = false;
        JSONObject currentMeta = null;

        for (File dir : eventDirs) {
            File metaFile = new File(dir, "archive_sync_meta.json");
            if (metaFile.isFile()) {
                try {
                    JSONObject meta = ArchiveScopeStore.read(metaFile);
                    if (meta.optBoolean("baselineComplete", false)) baselineComplete = true;
                    if (currentScope != null && dir.equals(currentScope.directory(filesDir))) {
                        currentMeta = meta;
                    } else if (currentMeta == null) {
                        currentMeta = meta;
                    }
                } catch (Exception ignored) { }
            }
            List<JSONObject> dirEvents;
            synchronized (Config.PROFILES_LOCK) {
                dirEvents = EmploymentEvents.loadEvents(dir);
            }
            for (JSONObject ev : dirEvents) {
                long eventId = ev.optLong("event_id", 0);
                String type = EmploymentEvents.normalizeEventType(ev.optString("type", EmploymentEvents.TYPE_RESIGNED));
                String mid = ev.optString("member_id", "").trim();
                String mname = ev.optString("member_name", "").trim();
                if (mname.isEmpty()) {
                    ProfileRow matched = rowByUid.get(mid);
                    if (matched != null) mname = firstNonEmptyField(matched.profile, matched.resignedEntry, "name");
                }
                String before = ev.optString("before", "").trim();
                String after = ev.optString("after", "").trim();
                long at = ev.optLong("at", 0);
                boolean ack = ev.optBoolean("acknowledged", false);
                if (!ack) unread++;
                events.add(new EventRow(eventId, type, mid, mname, before, after, at, ack, dir, ev));
                if (!mid.isEmpty()) {
                    List<JSONObject> mList = eventsByMember.get(mid);
                    if (mList == null) {
                        mList = new ArrayList<JSONObject>();
                        eventsByMember.put(mid, mList);
                    }
                    mList.add(ev);
                }
            }
        }
        Collections.sort(events, new Comparator<EventRow>() {
            @Override public int compare(EventRow a, EventRow b) {
                int cmp = Long.compare(b.at, a.at);
                return cmp != 0 ? cmp : Long.compare(b.eventId, a.eventId);
            }
        });

        boolean isModule = Config.MODULE_PKG.equals(ctx.getPackageName());
        String syncHint = ArchiveSettings.formatSyncSubtitle(currentScope, currentMeta, isModule, Config.resign);

        return new ArchiveSnapshot(fullRev, scoped.scopeId, scoped.shortLabel, scoped.options,
                activeRows, resignedRows, allRows, rowByUid, events, eventsByMember,
                unread, baselineComplete, syncHint, departments);
    }

    private static List<File> resolveEventDirectories(File filesDir, ArchiveScope currentScope, String scopeId) {
        List<File> dirs = new ArrayList<File>();
        if (HistoricalArchiveScanner.SCOPE_CURRENT.equals(scopeId)) {
            if (currentScope != null) {
                File d = currentScope.directory(filesDir);
                if (d.isDirectory()) dirs.add(d);
            }
            return dirs;
        }
        File v2 = new File(filesDir, "archive_v2");
        if (!v2.isDirectory()) return dirs;
        File[] sources = v2.listFiles();
        if (sources == null) return dirs;
        for (File sourceDir : sources) {
            File accountsDir = new File(sourceDir, "accounts");
            File[] accounts = accountsDir.listFiles();
            if (accounts == null) continue;
            for (File accDir : accounts) {
                File tenantsDir = new File(accDir, "tenants");
                File[] tenants = tenantsDir.listFiles();
                if (tenants == null) continue;
                for (File tenantDir : tenants) {
                    if (!tenantDir.isDirectory()) continue;
                    String key = sourceDir.getName() + ":" + accDir.getName() + ":" + tenantDir.getName();
                    if (scopeId.startsWith(HistoricalArchiveScanner.PREFIX_V2)) {
                        if (scopeId.substring(HistoricalArchiveScanner.PREFIX_V2.length()).equals(key)) {
                            dirs.add(tenantDir);
                        }
                    } else if (scopeId.startsWith(HistoricalArchiveScanner.PREFIX_TENANT)) {
                        if (scopeId.substring(HistoricalArchiveScanner.PREFIX_TENANT.length()).equals(tenantDir.getName())) {
                            dirs.add(tenantDir);
                        }
                    } else if (HistoricalArchiveScanner.SCOPE_OTHER_TENANTS.equals(scopeId)) {
                        if (currentScope == null || !currentScope.tenant.equals(tenantDir.getName())) {
                            dirs.add(tenantDir);
                        }
                    } else {
                        dirs.add(tenantDir);
                    }
                }
            }
        }
        return dirs;
    }

    private static ProfileRow buildResignedRow(String uid, JSONObject r, JSONObject pr,
                                               ProfileDepartmentPaths departments) {
        String name = firstNonEmptyField(r, pr, "name");
        if (name.isEmpty()) name = uid;
        String enName = firstNonEmptyField(r, pr, "en_us_name");
        String company = firstNonEmptyField(r, pr, "company");
        if (!ProfileBulk.isValidCompany(company)) company = "";
        String tenantId = firstNonEmptyField(pr, r, "tenant_id");
        String dept = departments.resolveDisplayDepartment(firstNonEmptyField(r, pr, "department"), tenantId);
        String email = firstNonEmptyField(pr, r, "email");
        String empId = firstNonEmptyField(pr, r, "employee_id");
        String pos = firstNonEmptyField(pr, r, "position");
        String phone = firstNonEmptyField(pr, r, "phone");
        String leader = firstNonEmptyField(pr, r, "leader");
        String city = firstNonEmptyField(pr, r, "city");
        String station = firstNonEmptyField(pr, r, "station");

        StringBuilder hay = new StringBuilder(name).append(' ').append(uid)
                .append(' ').append(enName).append(' ').append(company)
                .append(' ').append(dept).append(' ').append(email)
                .append(' ').append(empId).append(' ').append(pos)
                .append(' ').append(phone).append(' ').append(leader)
                .append(' ').append(city).append(' ').append(station)
                .append(' ').append(tenantId);

        long rt = normalizeEpochSec(optLong(r, "resigned_at",
                optLong(r, "update_time", optLong(pr, "resigned_at", optLong(pr, "update_time")))));
        StringBuilder sb = new StringBuilder();
        sb.append(name);
        if (rt > 0) sb.append(" · 离职 ").append(fmtDate(rt));
        if ((r != null && r.optBoolean("is_frozen", false))
                || (pr != null && pr.optBoolean("is_frozen", false))) {
            sb.append(" · 已冻结");
        }
        add(sb, "公司", company);
        add(sb, "部门", dept);
        add(sb, "职务", pos);
        add(sb, "工号", empId);
        add(sb, "邮箱", email);
        add(sb, "手机", phone);
        add(sb, "上级", leader);
        add(sb, "城市", city);
        add(sb, "工位", station);
        if (dept.isEmpty() && email.isEmpty() && empId.isEmpty()
                && pos.isEmpty() && phone.isEmpty() && leader.isEmpty()) {
            sb.append("\n  （仅保留历史离职名单，无详细通讯录资料）");
        }
        List<ProfileDepartmentPaths.Segment> department = departments.forResigned(pr, r);
        for (ProfileDepartmentPaths.Segment segment : department) hay.append(' ').append(segment.label);
        return new ProfileRow(uid, KIND_RESIGNED, sb.toString(),
                hay.toString().toLowerCase(Locale.ROOT), pr, r, department);
    }

    private static ProfileRow buildActiveRow(String uid, JSONObject pr,
                                             ProfileDepartmentPaths departments) {
        String name = pr.optString("name", uid);
        String enName = pr.optString("en_us_name", "");
        String company = pr.optString("company", "");
        if (!ProfileBulk.isValidCompany(company)) company = "";
        String tenantId = pr.optString("tenant_id", "");
        String dept = departments.resolveDisplayDepartment(pr.optString("department", ""), tenantId);
        String pos = pr.optString("position", "");
        String empId = pr.optString("employee_id", "");
        String email = pr.optString("email", "");
        String phone = pr.optString("phone", "");
        String leader = pr.optString("leader", "");
        String city = pr.optString("city", "");
        String station = pr.optString("station", "");
        String nick = pr.optString("nickname", "");

        StringBuilder hay = new StringBuilder(name).append(' ').append(uid)
                .append(' ').append(enName).append(' ').append(company)
                .append(' ').append(dept).append(' ').append(pos)
                .append(' ').append(empId).append(' ').append(email)
                .append(' ').append(phone).append(' ').append(leader)
                .append(' ').append(city).append(' ').append(station)
                .append(' ').append(nick).append(' ').append(tenantId);

        List<ProfileDepartmentPaths.Segment> department = departments.forProfile(pr);
        for (ProfileDepartmentPaths.Segment segment : department) hay.append(' ').append(segment.label);

        StringBuilder sb = new StringBuilder(name);
        if (!enName.isEmpty() && !enName.equals(name)) sb.append(" (").append(enName).append(')');
        if (!pos.isEmpty()) sb.append(" · ").append(pos);
        add(sb, "部门", dept);
        add(sb, "工号", empId);
        add(sb, "邮箱", email);
        add(sb, "手机", phone);
        add(sb, "上级", leader);
        add(sb, "城市", city);
        add(sb, "工位", station);
        return new ProfileRow(uid, KIND_EMPLOYEE, sb.toString(),
                hay.toString().toLowerCase(Locale.ROOT), pr, null, department);
    }

    private static View createArchiveLayoutSelector(Context ctx, final ArchiveAdapter adapter, final String prefKey) {
        final SharedPreferences prefs = ctx.getSharedPreferences("feishukit_archive_ui", Context.MODE_PRIVATE);
        boolean grouped = prefs.getBoolean(prefKey, true);
        adapter.setGrouped(grouped);
        RadioGroup group = new RadioGroup(ctx);
        group.setOrientation(RadioGroup.HORIZONTAL);
        group.setGravity(Gravity.CENTER_VERTICAL);
        group.setPadding(Ui.dp(ctx, 2), Ui.dp(ctx, 2), Ui.dp(ctx, 2), Ui.dp(ctx, 4));
        final RadioButton byDepartment = createLayoutOption(ctx, "按部门分组", grouped);
        final RadioButton flat = createLayoutOption(ctx, "平铺展示", !grouped);
        group.addView(byDepartment);
        group.addView(flat);
        group.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup radioGroup, int checkedId) {
                boolean next = checkedId == byDepartment.getId();
                prefs.edit().putBoolean(prefKey, next).apply();
                adapter.setGrouped(next);
            }
        });
        return group;
    }

    private static RadioButton createLayoutOption(Context ctx, String label, boolean checked) {
        RadioButton button = new RadioButton(ctx);
        button.setId(View.generateViewId());
        button.setText(label);
        button.setTextSize(12);
        button.setTextColor(Ui.titleColor(ctx));
        button.setChecked(checked);
        button.setPadding(0, 0, Ui.dp(ctx, 12), 0);
        return button;
    }
}
