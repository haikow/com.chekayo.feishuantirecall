package com.chekayo.feishuantirecall;

import static com.chekayo.feishuantirecall.DataViews.*;
import static com.chekayo.feishuantirecall.ArchiveAdapter.ProfileRow;
import static com.chekayo.feishuantirecall.ArchiveAdapter.ProfileListItem;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

final class ArchiveListPage {
    private ArchiveListPage() { }

    // ── 离职名单（异步加载 + ListView ViewHolder + 200ms 防抖） ──

    private interface ScopeSelectionListener {
        void onSelected(String scopeId);
    }

    private static TextView createScopeSelectorBar(Context ctx, String text) {
        TextView bar = new TextView(ctx);
        bar.setText(text);
        bar.setTextSize(13);
        bar.setTextColor(Ui.accent(ctx));
        bar.setTypeface(null, android.graphics.Typeface.BOLD);
        bar.setSingleLine(true);
        bar.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int hPad = Ui.dp(ctx, 12);
        int vPad = Ui.dp(ctx, 9);
        bar.setPadding(hPad, vPad, hPad, vPad);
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
                .setTitle(forResigned ? "切换离职名单查看范围" : "切换全员档案查看范围")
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

    private static final class ResignedLoadResult {
        final String revision;
        final String scopeId;
        final String shortLabel;
        final String title;
        final List<HistoricalArchiveScanner.ScopeOption> options;
        final List<ProfileRow> rows;
        ResignedLoadResult(String revision, String scopeId, String shortLabel, String title,
                           List<HistoricalArchiveScanner.ScopeOption> options, List<ProfileRow> rows) {
            this.revision = revision;
            this.scopeId = scopeId;
            this.shortLabel = shortLabel;
            this.title = title;
            this.options = options;
            this.rows = rows;
        }
    }

    private static ResignedLoadResult loadResignedInBackground(Context ctx, String requestedScopeId,
                                                               String previousRevision) throws Exception {
        HistoricalArchiveScanner.ScopedData scoped = HistoricalArchiveScanner.load(ctx, requestedScopeId);
        if (previousRevision != null && previousRevision.equals(scoped.revision)) {
            return null;
        }
        final JSONObject profiles = scoped.profiles;
        final JSONObject resigned = scoped.resigned;
        ProfileDepartmentPaths departments = new ProfileDepartmentPaths(scoped.departmentsByTenant);
        List<String> ids = new ArrayList<String>();
        Iterator<String> it = resigned.keys();
        while (it.hasNext()) ids.add(it.next());
        Collections.sort(ids, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                long ua = optLong(resigned.optJSONObject(a), "resigned_at",
                        optLong(resigned.optJSONObject(a), "update_time"));
                long ub = optLong(resigned.optJSONObject(b), "resigned_at",
                        optLong(resigned.optJSONObject(b), "update_time"));
                int cmp = Long.compare(normalizeEpochSec(ub), normalizeEpochSec(ua));
                return cmp != 0 ? cmp : a.compareTo(b);
            }
        });
        List<ProfileRow> rows = new ArrayList<ProfileRow>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            String uid = ids.get(i);
            JSONObject r = resigned.optJSONObject(uid);
            JSONObject pr = profiles.optJSONObject(uid);
            String name = firstNonEmptyField(r, pr, "name");
            if (name.isEmpty()) name = uid;
            String enName = firstNonEmptyField(r, pr, "en_us_name");
            String company = firstNonEmptyField(r, pr, "company");
            if (!ProfileBulk.isValidCompany(company)) company = "";
            String dept = firstNonEmptyField(r, pr, "department");
            String email = firstNonEmptyField(pr, r, "email");
            String empId = firstNonEmptyField(pr, r, "employee_id");
            String pos = firstNonEmptyField(pr, r, "position");
            String phone = firstNonEmptyField(pr, r, "phone");
            String leader = firstNonEmptyField(pr, r, "leader");
            String tenantId = firstNonEmptyField(pr, r, "tenant_id");

            StringBuilder hay = new StringBuilder(name).append(' ').append(uid)
                    .append(' ').append(enName)
                    .append(' ').append(company)
                    .append(' ').append(dept)
                    .append(' ').append(email)
                    .append(' ').append(empId)
                    .append(' ').append(pos)
                    .append(' ').append(phone)
                    .append(' ').append(leader)
                    .append(' ').append(tenantId);

            long rt = normalizeEpochSec(optLong(r, "resigned_at", optLong(r, "update_time")));
            StringBuilder sb = new StringBuilder();
            sb.append(name);
            if (rt > 0) sb.append("   · 离职时间 ").append(fmtDate(rt));
            if ((r != null && r.optBoolean("is_frozen", false))
                    || (pr != null && pr.optBoolean("is_frozen", false))) {
                sb.append(" · 已冻结");
            }
            add(sb, "公司", company);
            add(sb, "部门", dept);
            add(sb, "邮箱", email);
            add(sb, "工号", empId);
            add(sb, "职务", pos);
            add(sb, "手机", phone);
            add(sb, "上级", leader);
            if (dept.isEmpty() && email.isEmpty() && empId.isEmpty()
                    && pos.isEmpty() && phone.isEmpty() && leader.isEmpty()) {
                sb.append("\n  （仅保留历史离职名单，无详细通讯录资料）");
            }
            List<ProfileDepartmentPaths.Segment> department = departments.forResigned(pr, r);
            for (ProfileDepartmentPaths.Segment segment : department) hay.append(' ').append(segment.label);
            rows.add(new ProfileRow(uid, KIND_RESIGNED, sb.toString(),
                    hay.toString().toLowerCase(Locale.ROOT), pr, r, department));
        }
        return new ResignedLoadResult(scoped.revision, scoped.scopeId, scoped.shortLabel,
                scoped.title, scoped.options, rows);
    }

    /** 富列表: 离职名单 join 资料档案（默认展示全部账号及过往存档，可切换范围），异步加载 + 防抖搜索。 */
    static void showResignedList(final Context ctx) {
        try {
            ArchiveSync.requestRefresh(ctx);

            LinearLayout rootv = new LinearLayout(ctx);
            rootv.setOrientation(LinearLayout.VERTICAL);
            int p = Ui.dp(ctx, 12);
            rootv.setPadding(p, p, p, Ui.dp(ctx, 6));

            final ArchiveAdapter adapter = new ArchiveAdapter(ctx);
            final TextView scopeBar = createScopeSelectorBar(ctx, "查看范围：全部账号（含历史）  ▾ 切换");
            LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sblp.bottomMargin = Ui.dp(ctx, 8);
            rootv.addView(scopeBar, sblp);
            rootv.addView(createArchiveLayoutSelector(ctx, adapter, "resigned_grouped"));

            final EditText search = createSearchInput(ctx, "搜索 姓名/公司/部门/邮箱/工号/职务");
            rootv.addView(search, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            final TextView status = createStatusView(ctx, "正在读取…");
            rootv.addView(status, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            final ListView listView = createDialogListView(ctx, true);
            listView.setVisibility(View.GONE);
            rootv.addView(listView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dialogListHeight(ctx)));

            listView.setAdapter(adapter);

            final AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(ctx)
                    .setTitle("离职名单")
                    .setView(rootv)
                    .setNeutralButton("刷新", null)
                    .setPositiveButton("关闭", null));

            final List<ProfileRow> allRows = new ArrayList<ProfileRow>();
            final List<HistoricalArchiveScanner.ScopeOption> scopeOptions =
                    new ArrayList<HistoricalArchiveScanner.ScopeOption>();
            final String[] selectedScopeId = { HistoricalArchiveScanner.SCOPE_ALL };
            final boolean[] loaded = { false };
            final String[] revision = { null };
            final String[] visibleRuntimeScope = { ArchiveRuntime.key(ctx) };
            final AtomicBoolean busy = new AtomicBoolean(false);

            final Runnable applyFilter = new Runnable() {
                @Override public void run() {
                    if (!dialog.isShowing() || !loaded[0]) return;
                    String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
                    List<ProfileRow> filtered;
                    if (q.isEmpty()) {
                        filtered = allRows;
                    } else {
                        filtered = new ArrayList<ProfileRow>();
                        for (int i = 0; i < allRows.size(); i++) {
                            ProfileRow r = allRows.get(i);
                            if (r.haystack.indexOf(q) >= 0) filtered.add(r);
                        }
                    }
                    adapter.setItems(filtered, !q.isEmpty());
                    if (filtered.isEmpty()) {
                        status.setText(allRows.isEmpty() ? "当前所选范围暂无离职记录" : "无匹配结果");
                        status.setVisibility(View.VISIBLE);
                        listView.setVisibility(View.GONE);
                    } else {
                        status.setVisibility(View.GONE);
                        listView.setVisibility(View.VISIBLE);
                    }
                }
            };

            final Runnable triggerLoad = new Runnable() {
                @Override public void run() {
                    if (!dialog.isShowing()) return;
                    String activeRuntimeScope = ArchiveRuntime.key(ctx);
                    if (!activeRuntimeScope.equals(visibleRuntimeScope[0])) {
                        visibleRuntimeScope[0] = activeRuntimeScope;
                        revision[0] = null;
                        if (HistoricalArchiveScanner.SCOPE_CURRENT.equals(selectedScopeId[0])) {
                            loaded[0] = false;
                            allRows.clear();
                            adapter.reset();
                            listView.setVisibility(View.GONE);
                            status.setVisibility(View.VISIBLE);
                            status.setText("账号或企业已切换，正在读取当前档案…");
                        }
                    }
                    final String reqViewScope = selectedScopeId[0];
                    if (!busy.compareAndSet(false, true)) return;
                    final String prevRev = revision[0];
                    IO.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                final ResignedLoadResult res = loadResignedInBackground(ctx, reqViewScope, prevRev);
                                if (res != null) {
                                    MAIN.post(new Runnable() {
                                        @Override public void run() {
                                            if (!dialog.isShowing()) return;
                                            if (!reqViewScope.equals(selectedScopeId[0])) return;
                                            selectedScopeId[0] = res.scopeId;
                                            revision[0] = res.revision;
                                            scopeOptions.clear();
                                            scopeOptions.addAll(res.options);
                                            allRows.clear();
                                            allRows.addAll(res.rows);
                                            loaded[0] = true;
                                            dialog.setTitle("离职名单（" + allRows.size() + " 人）");
                                            scopeBar.setText("查看范围：" + res.shortLabel + "（" + allRows.size() + " 人）  ▾ 切换");
                                            applyFilter.run();
                                        }
                                    });
                                }
                            } catch (Throwable t) {
                                android.util.Log.w("fucklark", "离职名单加载失败", t);
                                MAIN.post(new Runnable() {
                                    @Override public void run() {
                                        if (!dialog.isShowing() || loaded[0]) return;
                                        status.setText("读取失败，请点击刷新重试");
                                    }
                                });
                            } finally {
                                busy.set(false);
                            }
                        }
                    });
                }
            };

            scopeBar.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showScopePickerDialog(ctx, selectedScopeId[0], scopeOptions, true,
                            new ScopeSelectionListener() {
                                @Override public void onSelected(String scopeId) {
                                    if (scopeId.equals(selectedScopeId[0])) return;
                                    selectedScopeId[0] = scopeId;
                                    revision[0] = null;
                                    loaded[0] = false;
                                    allRows.clear();
                                    adapter.reset();
                                    listView.setVisibility(View.GONE);
                                    status.setVisibility(View.VISIBLE);
                                    status.setText("正在切换查看范围…");
                                    triggerLoad.run();
                                }
                            });
                }
            });

            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable e) {
                    MAIN.removeCallbacks(applyFilter);
                    MAIN.postDelayed(applyFilter, SEARCH_DEBOUNCE_MS);
                }
            });

            listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    boolean strictCurrent = HistoricalArchiveScanner.SCOPE_CURRENT.equals(selectedScopeId[0]);
                    if (strictCurrent && !visibleRuntimeScope[0].equals(ArchiveRuntime.key(ctx))) {
                        triggerLoad.run();
                        return;
                    }
                    ProfileListItem item = adapter.getItem(position);
                    if (item.group != null) adapter.toggle(item);
                    else ProfileDetailPage.showProfileDetail(ctx, item.person.uid, item.person.profile, item.person.resignedEntry, strictCurrent);
                }
            });

            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (!Config.resign) {
                        Toast.makeText(ctx, "请先开启「组织档案」", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    ArchiveSync.requestRefresh(ctx);
                    revision[0] = null;
                    if (ArchiveRuntime.current(ctx) == null) {
                        Toast.makeText(ctx, "已重新扫描历史存档（当前未确认登录账号，无法在线刷新组织）", Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(ctx, "已请求刷新当前组织并重扫历史存档", Toast.LENGTH_SHORT).show();
                    }
                    triggerLoad.run();
                }
            });

            final Runnable poll = new Runnable() {
                @Override public void run() {
                    if (!dialog.isShowing()) return;
                    triggerLoad.run();
                    MAIN.postDelayed(this, 2000);
                }
            };

            dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                @Override public void onDismiss(DialogInterface d) {
                    MAIN.removeCallbacks(poll);
                    MAIN.removeCallbacks(applyFilter);
                }
            });

            triggerLoad.run();
            MAIN.postDelayed(poll, 2000);
        } catch (Throwable t) {
            android.util.Log.w("FeishuKit", "showResignedList err " + t);
        }
    }

    private static View createArchiveLayoutSelector(Context ctx, final ArchiveAdapter adapter, final String key) {
        final SharedPreferences preferences = ctx.getSharedPreferences("archive_display", Context.MODE_PRIVATE);
        RadioGroup selector = new RadioGroup(ctx);
        selector.setOrientation(LinearLayout.HORIZONTAL);
        RadioButton grouped = new RadioButton(ctx);
        final int groupedId = View.generateViewId();
        grouped.setId(groupedId);
        grouped.setText("按部门分组");
        grouped.setTextColor(Ui.titleColor(ctx));
        RadioButton flat = new RadioButton(ctx);
        flat.setId(View.generateViewId());
        flat.setText("平铺展示");
        flat.setTextColor(Ui.titleColor(ctx));
        selector.addView(grouped, new RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        selector.addView(flat, new RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        boolean showGrouped = preferences.getBoolean(key, true);
        adapter.setGrouped(showGrouped);
        selector.check(showGrouped ? groupedId : flat.getId());
        selector.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup group, int checkedId) {
                if (checkedId == View.NO_ID) return;
                boolean selected = checkedId == groupedId;
                adapter.setGrouped(selected);
                preferences.edit().putBoolean(key, selected).apply();
            }
        });
        return selector;
    }

    private static final class ProfilesLoadResult {
        final String revision;
        final String scopeId;
        final String shortLabel;
        final String title;
        final int rosterCount;
        final List<HistoricalArchiveScanner.ScopeOption> options;
        final List<ProfileRow> rows;
        final int nEmp, nRes;
        ProfilesLoadResult(String revision, String scopeId, String shortLabel, String title,
                           int rosterCount, List<HistoricalArchiveScanner.ScopeOption> options,
                           List<ProfileRow> rows, int nEmp, int nRes) {
            this.revision = revision;
            this.scopeId = scopeId;
            this.shortLabel = shortLabel;
            this.title = title;
            this.rosterCount = rosterCount;
            this.options = options;
            this.rows = rows;
            this.nEmp = nEmp;
            this.nRes = nRes;
        }
    }

    private static ProfilesLoadResult loadProfilesInBackground(Context ctx, String requestedScopeId,
                                                               String previousRevision) throws Exception {
        if (HistoricalArchiveScanner.SCOPE_CURRENT.equals(requestedScopeId)) {
            File pf = archiveFile("profiles.json");
            if (pf.isFile() && pf.length() > 0) {
                try {
                    synchronized (Config.PROFILES_LOCK) {
                        JSONObject disk = new JSONObject(Config.read(pf));
                        if (ProfileBulk.pruneCorruptedEntries(disk) > 0) {
                            ProfileBulk.writeAtomic(pf, disk.toString(1));
                        }
                    }
                } catch (Throwable ignored) { }
            }
        }
        HistoricalArchiveScanner.ScopedData scoped = HistoricalArchiveScanner.load(ctx, requestedScopeId);
        if (previousRevision != null && previousRevision.equals(scoped.revision)) {
            return null;
        }
        final JSONObject profiles = scoped.profiles;
        ProfileDepartmentPaths departments = new ProfileDepartmentPaths(scoped.departmentsByTenant);
        List<String> ids = new ArrayList<String>();
        Iterator<String> it = profiles.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (ProfileBulk.isValidStoredKey(k)) ids.add(k);
        }
        Collections.sort(ids, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                JSONObject pa = profiles.optJSONObject(a), pb = profiles.optJSONObject(b);
                int ra = kindRank(classifyProfile(pa)), rb = kindRank(classifyProfile(pb));
                if (ra != rb) return ra - rb;
                String ca = pa != null ? pa.optString("company", "") : "";
                String cb = pb != null ? pb.optString("company", "") : "";
                int cc = ca.compareTo(cb);
                if (cc != 0) return cc;
                String da = pa != null ? pa.optString("department", "") : "";
                String db = pb != null ? pb.optString("department", "") : "";
                int c = da.compareTo(db);
                if (c != 0) return c;
                String na = pa != null ? pa.optString("name", a) : a;
                String nb = pb != null ? pb.optString("name", b) : b;
                return na.compareTo(nb);
            }
        });
        int nEmp = 0, nRes = 0;
        List<ProfileRow> rows = new ArrayList<ProfileRow>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            String uid = ids.get(i);
            JSONObject pr = profiles.optJSONObject(uid);
            if (pr == null) continue;
            String kind = classifyProfile(pr);
            if (KIND_RESIGNED.equals(kind)) nRes++;
            else nEmp++;

            String name = pr.optString("name", uid);
            List<ProfileDepartmentPaths.Segment> department = departments.forProfile(pr);
            String company = pr.optString("company", "");
            if (!ProfileBulk.isValidCompany(company)) company = "";
            StringBuilder hay = new StringBuilder(name).append(' ').append(uid)
                    .append(' ').append(pr.optString("en_us_name", ""))
                    .append(' ').append(pr.optString("department", ""))
                    .append(' ').append(pr.optString("email", ""))
                    .append(' ').append(pr.optString("employee_id", ""))
                    .append(' ').append(pr.optString("position", ""))
                    .append(' ').append(pr.optString("leader", ""))
                    .append(' ').append(pr.optString("phone", ""))
                    .append(' ').append(company)
                    .append(' ').append(pr.optString("tenant_id", ""));
            for (ProfileDepartmentPaths.Segment segment : department) hay.append(' ').append(segment.label);

            StringBuilder sb = new StringBuilder();
            sb.append(kindIcon(kind)).append(' ').append(name);
            sb.append("  · ").append(kindLabel(kind));
            if (KIND_RESIGNED.equals(kind)) {
                if (pr.optBoolean("is_frozen", false)) sb.append(" · 已冻结");
                if (company.length() > 0) add(sb, "公司", company);
                add(sb, "部门", pr.optString("department", ""));
                add(sb, "职务", pr.optString("position", ""));
                add(sb, "邮箱", pr.optString("email", ""));
                add(sb, "工号", pr.optString("employee_id", ""));
                long ut = normalizeEpochSec(optLong(pr, "resigned_at", optLong(pr, "update_time")));
                if (ut > 0) sb.append("\n  离职时间 ").append(fmtDate(ut));
            } else {
                if (company.length() > 0) add(sb, "公司", company);
                add(sb, "部门", pr.optString("department", ""));
                add(sb, "职务", pr.optString("position", ""));
                add(sb, "工号", pr.optString("employee_id", ""));
                add(sb, "邮箱", pr.optString("email", ""));
                add(sb, "手机", pr.optString("phone", ""));
                add(sb, "上级", pr.optString("leader", ""));
                add(sb, "群昵称", pr.optString("nickname", ""));
            }
            rows.add(new ProfileRow(uid, kind, sb.toString(),
                    hay.toString().toLowerCase(Locale.ROOT), pr, null, department));
        }
        return new ProfilesLoadResult(scoped.revision, scoped.scopeId, scoped.shortLabel,
                scoped.title, scoped.rosterCount, scoped.options,
                rows, nEmp, nRes);
    }

    /** 全员档案：顶部页签 + 范围切换 + 异步加载 + ListView 复用 + 防抖搜索。 */
    static void showAllProfiles(final Context ctx) {
        try {
            final LinearLayout root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            int p = Ui.dp(ctx, 10);
            root.setPadding(p, p, p, p);

            final String[] tabKinds = {
                    KIND_EMPLOYEE, KIND_RESIGNED, ""
            };
            final String[] initialTitles = {
                    "同事", "离职", "全部"
            };
            final int[] tabIdx = { 0 };

            LinearLayout topBar = new LinearLayout(ctx);
            topBar.setOrientation(LinearLayout.HORIZONTAL);
            topBar.setGravity(Gravity.CENTER_VERTICAL);
            TextView prev = new TextView(ctx);
            prev.setText("‹");
            prev.setTextSize(22);
            prev.setTextColor(Ui.subColor(ctx));
            prev.setPadding(Ui.dp(ctx, 6), Ui.dp(ctx, 10), Ui.dp(ctx, 6), Ui.dp(ctx, 10));
            topBar.addView(prev);
            final android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(ctx);
            hs.setHorizontalScrollBarEnabled(false);
            final LinearLayout tabs = new LinearLayout(ctx);
            tabs.setOrientation(LinearLayout.HORIZONTAL);
            hs.addView(tabs);
            topBar.addView(hs, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView next = new TextView(ctx);
            next.setText("›");
            next.setTextSize(22);
            next.setTextColor(Ui.subColor(ctx));
            next.setPadding(Ui.dp(ctx, 6), Ui.dp(ctx, 10), Ui.dp(ctx, 6), Ui.dp(ctx, 10));
            topBar.addView(next);
            root.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

            final TextView scopeBar = createScopeSelectorBar(ctx, "查看范围：全部账号（含历史）  ▾ 切换");
            LinearLayout.LayoutParams sblp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sblp.topMargin = Ui.dp(ctx, 4);
            sblp.bottomMargin = Ui.dp(ctx, 4);
            root.addView(scopeBar, sblp);
            final ArchiveAdapter adapter = new ArchiveAdapter(ctx);
            root.addView(createArchiveLayoutSelector(ctx, adapter, "profiles_grouped"));

            final TextView hint = new TextView(ctx);
            hint.setText(AccountPaths.label(ctx)
                    + "\n默认聚合本机全部账号及历史存档；点击上方范围条可切换仅看当前账号或指定企业。");
            hint.setTextSize(11);
            hint.setTextColor(Ui.subColor(ctx));
            hint.setPadding(Ui.dp(ctx, 4), Ui.dp(ctx, 2), Ui.dp(ctx, 4), Ui.dp(ctx, 6));
            root.addView(hint);

            final EditText search = createSearchInput(ctx, "搜索 姓名/公司/部门/邮箱/工号/职务");
            root.addView(search, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));

            final TextView status = createStatusView(ctx, "正在读取…");
            root.addView(status, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));

            final ListView listView = createDialogListView(ctx, true);
            listView.setVisibility(View.GONE);
            root.addView(listView, new LinearLayout.LayoutParams(-1, dialogListHeight(ctx)));

            listView.setAdapter(adapter);

            final List<ProfileRow> allRows = new ArrayList<ProfileRow>();
            final List<HistoricalArchiveScanner.ScopeOption> scopeOptions =
                    new ArrayList<HistoricalArchiveScanner.ScopeOption>();
            final String[] selectedScopeId = { HistoricalArchiveScanner.SCOPE_ALL };
            final String[] revision = { null };
            final boolean[] loaded = { false };

            final AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(ctx)
                    .setTitle("全员档案")
                    .setView(root)
                    .setNeutralButton("刷新当前组织", null)
                    .setPositiveButton("关闭", null));

            final Runnable applyFilter = new Runnable() {
                @Override public void run() {
                    if (!dialog.isShowing() || !loaded[0]) return;
                    String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
                    String kindFilter = tabKinds[tabIdx[0]];
                    List<ProfileRow> filtered = new ArrayList<ProfileRow>();
                    for (int i = 0; i < allRows.size(); i++) {
                        ProfileRow row = allRows.get(i);
                        if (!kindFilter.isEmpty() && !kindFilter.equals(row.kind)) continue;
                        if (!q.isEmpty() && row.haystack.indexOf(q) < 0) continue;
                        filtered.add(row);
                    }
                    adapter.setItems(filtered, !q.isEmpty());
                    if (filtered.isEmpty()) {
                        status.setText(allRows.isEmpty() ? "当前所选范围暂无档案数据" : "无匹配结果");
                        status.setVisibility(View.VISIBLE);
                        listView.setVisibility(View.GONE);
                    } else {
                        status.setVisibility(View.GONE);
                        listView.setVisibility(View.VISIBLE);
                    }
                }
            };

            final TextView[] tabViews = new TextView[initialTitles.length];
            for (int i = 0; i < initialTitles.length; i++) {
                final int idx = i;
                TextView tab = new TextView(ctx);
                tabViews[i] = tab;
                tab.setText(initialTitles[i]);
                tab.setTextSize(13);
                tab.setGravity(Gravity.CENTER);
                tab.setPadding(Ui.dp(ctx, 12), Ui.dp(ctx, 8), Ui.dp(ctx, 12), Ui.dp(ctx, 8));
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tlp.leftMargin = Ui.dp(ctx, 4);
                tlp.rightMargin = Ui.dp(ctx, 4);
                tabs.addView(tab, tlp);
                tab.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        tabIdx[0] = idx;
                        refreshTabUi(ctx, tabViews, tabIdx[0], hs);
                        MAIN.removeCallbacks(applyFilter);
                        applyFilter.run();
                    }
                });
            }

            prev.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    int i = tabIdx[0] - 1;
                    if (i < 0) i = tabViews.length - 1;
                    tabIdx[0] = i;
                    refreshTabUi(ctx, tabViews, i, hs);
                    MAIN.removeCallbacks(applyFilter);
                    applyFilter.run();
                }
            });
            next.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    int i = (tabIdx[0] + 1) % tabViews.length;
                    tabIdx[0] = i;
                    refreshTabUi(ctx, tabViews, i, hs);
                    MAIN.removeCallbacks(applyFilter);
                    applyFilter.run();
                }
            });

            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void afterTextChanged(Editable e) {
                    MAIN.removeCallbacks(applyFilter);
                    MAIN.postDelayed(applyFilter, SEARCH_DEBOUNCE_MS);
                }
            });

            final String[] visibleRuntimeScope = { ArchiveRuntime.key(ctx) };
            listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                    boolean strictCurrent = HistoricalArchiveScanner.SCOPE_CURRENT.equals(selectedScopeId[0]);
                    if (strictCurrent && !visibleRuntimeScope[0].equals(ArchiveRuntime.key(ctx))) return;
                    ProfileListItem item = adapter.getItem(position);
                    if (item.group != null) adapter.toggle(item);
                    else ProfileDetailPage.showProfileDetail(ctx, item.person.uid, item.person.profile, null, strictCurrent);
                }
            });

            final AtomicBoolean loadBusy = new AtomicBoolean(false);
            final Runnable load = new Runnable() {
                @Override public void run() {
                    if (!dialog.isShowing()) return;
                    String active = ArchiveRuntime.key(ctx);
                    if (!active.equals(visibleRuntimeScope[0])) {
                        visibleRuntimeScope[0] = active;
                        revision[0] = null;
                        if (HistoricalArchiveScanner.SCOPE_CURRENT.equals(selectedScopeId[0])) {
                            loaded[0] = false;
                            allRows.clear();
                            adapter.reset();
                            listView.setVisibility(View.GONE);
                            status.setVisibility(View.VISIBLE);
                            status.setText("账号或企业已切换，正在读取当前档案…");
                        }
                    }
                    final String reqViewScope = selectedScopeId[0];
                    final String prevRev = revision[0];
                    if (!loadBusy.compareAndSet(false, true)) return;
                    IO.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                final ProfilesLoadResult res = loadProfilesInBackground(ctx, reqViewScope, prevRev);
                                if (res != null) {
                                    MAIN.post(new Runnable() {
                                        @Override public void run() {
                                            if (!dialog.isShowing() || !reqViewScope.equals(selectedScopeId[0])) return;
                                            selectedScopeId[0] = res.scopeId;
                                            revision[0] = res.revision;
                                            scopeOptions.clear();
                                            scopeOptions.addAll(res.options);
                                            allRows.clear();
                                            allRows.addAll(res.rows);
                                            loaded[0] = true;
                                            dialog.setTitle("全员档案（" + allRows.size() + "）");
                                            scopeBar.setText("查看范围：" + res.shortLabel + "（" + allRows.size() + " 人）  ▾ 切换");
                                            if (HistoricalArchiveScanner.SCOPE_CURRENT.equals(res.scopeId)) {
                                                hint.setText(AccountPaths.label(ctx) + (res.rosterCount >= 0
                                                        ? "\n当前组织通讯录 " + res.rosterCount + " 人（按 UID 去重），累计档案 " + allRows.size() + " 人。"
                                                        : "\n当前账号、企业独立采集保存，点击成员查看详情。"));
                                            } else {
                                                hint.setText(res.title + "\n当前登录采集仍按账号与企业严格隔离；此处仅做只读汇总展示。");
                                            }
                                            tabViews[0].setText("同事 " + res.nEmp);
                                            tabViews[1].setText("离职 " + res.nRes);
                                            tabViews[2].setText("全部 " + allRows.size());
                                            applyFilter.run();
                                        }
                                    });
                                }
                            } catch (Throwable ignored) {
                                MAIN.post(new Runnable() { public void run() {
                                    if (dialog.isShowing() && !loaded[0]) {
                                        allRows.clear();
                                        adapter.reset();
                                        status.setText("档案读取失败，请刷新重试");
                                        status.setVisibility(View.VISIBLE);
                                    }
                                } });
                            } finally { loadBusy.set(false); }
                        }
                    });
                }
            };

            scopeBar.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showScopePickerDialog(ctx, selectedScopeId[0], scopeOptions, false,
                            new ScopeSelectionListener() {
                                @Override public void onSelected(String scopeId) {
                                    if (scopeId.equals(selectedScopeId[0])) return;
                                    selectedScopeId[0] = scopeId;
                                    revision[0] = null;
                                    loaded[0] = false;
                                    allRows.clear();
                                    adapter.reset();
                                    listView.setVisibility(View.GONE);
                                    status.setVisibility(View.VISIBLE);
                                    status.setText("正在切换查看范围…");
                                    load.run();
                                }
                            });
                }
            });

            final Runnable poll = new Runnable() {
                public void run() { if (dialog.isShowing()) { load.run(); MAIN.postDelayed(this, 2000); } }
            };
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                public void onClick(View view) {
                    if (!Config.resign) {
                        Toast.makeText(ctx, "请先开启「组织档案」", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    ArchiveSync.requestRefresh(ctx);
                    revision[0] = null;
                    if (ArchiveRuntime.current(ctx) == null) {
                        Toast.makeText(ctx, "已重新扫描历史存档（当前未确认登录账号，无法在线刷新组织）", Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(ctx, "已请求刷新当前组织并重扫历史存档", Toast.LENGTH_SHORT).show();
                    }
                    load.run();
                }
            });
            dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                public void onDismiss(DialogInterface ignored) { MAIN.removeCallbacks(poll); MAIN.removeCallbacks(applyFilter); }
            });
            refreshTabUi(ctx, tabViews, 0, hs);
            ArchiveSync.requestPull(ctx); load.run(); MAIN.postDelayed(poll, 2000);
        } catch (Throwable t) {
            android.util.Log.w("FeishuKit", "showAllProfiles err " + t);
        }
    }

    /** 页签高亮 + 横向滚到可见。 */
    static void refreshTabUi(Context ctx, TextView[] tabViews, int active,
                             android.widget.HorizontalScrollView hs) {
        for (int j = 0; j < tabViews.length; j++) {
            boolean on = j == active;
            tabViews[j].setTextColor(on ? Ui.accent(ctx) : Ui.subColor(ctx));
            tabViews[j].setTypeface(null, on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
        final View cur = tabViews[active];
        hs.post(new Runnable() {
            @Override public void run() {
                int target = Math.max(0, cur.getLeft() - hs.getWidth() / 3);
                hs.scrollTo(target, 0);
            }
        });
    }
}
