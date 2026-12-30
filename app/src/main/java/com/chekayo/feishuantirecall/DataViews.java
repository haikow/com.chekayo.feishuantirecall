package com.chekayo.feishuantirecall;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 数据查看器与工具方法：不依赖 Xposed / 飞书类，桌面入口与飞书进程共用。
 * 档案读取：飞书路径优先，桌面回落模块 resign_tracker 副本（ArchiveSync 推送）。
 */
final class DataViews {
    private DataViews() { }

    private static final long SEARCH_DEBOUNCE_MS = 200L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newFixedThreadPool(2, new ThreadFactory() {
        private int seq = 0;
        @Override public synchronized Thread newThread(Runnable r) {
            Thread t = new Thread(r, "FeishuKit-io-" + (++seq));
            t.setDaemon(true);
            return t;
        }
    });

    /** 目标飞书包名（飞书进程由入口锁定）。 */
    static volatile String PKG = "com.ss.android.lark";

    static volatile boolean updateCheckedThisSession = false;

    private static final String VERSION_JSON_NAME =
            ModuleBuild.VERSION.endsWith("-api102") ? "version-api102.json" : "version.json";

    static final String[] UPDATE_MIRRORS = {
        "https://ghproxy.net/https://raw.githubusercontent.com/haikow/com.chekayo.feishuantirecall/main/" + VERSION_JSON_NAME,
        "https://gh-proxy.com/raw.githubusercontent.com/haikow/com.chekayo.feishuantirecall/main/" + VERSION_JSON_NAME,
        "https://cdn.jsdelivr.net/gh/haikow/com.chekayo.feishuantirecall@main/" + VERSION_JSON_NAME,
        "https://fastly.jsdelivr.net/gh/haikow/com.chekayo.feishuantirecall@main/" + VERSION_JSON_NAME,
        "https://raw.githubusercontent.com/haikow/com.chekayo.feishuantirecall/main/" + VERSION_JSON_NAME
    };

    private static int dialogListHeight(Context ctx) {
        int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        int target = (int) (screenH * 0.55f);
        int min = Ui.dp(ctx, 300);
        int max = Ui.dp(ctx, 520);
        if (target < min) target = min;
        if (target > max) target = max;
        return target;
    }

    private static EditText createSearchInput(Context ctx, String hint) {
        EditText search = new EditText(ctx);
        search.setHint(hint);
        search.setTextSize(14);
        search.setSingleLine(true);
        search.setTextColor(Ui.titleColor(ctx));
        search.setHintTextColor(Ui.muteColor(ctx));
        search.setPadding(Ui.dp(ctx, 10), Ui.dp(ctx, 8), Ui.dp(ctx, 10), Ui.dp(ctx, 8));
        return search;
    }

    private static TextView createStatusView(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTextColor(Ui.subColor(ctx));
        tv.setGravity(Gravity.CENTER);
        int p = Ui.dp(ctx, 20);
        tv.setPadding(p, p, p, p);
        return tv;
    }

    private static ListView createDialogListView(Context ctx, boolean withDivider) {
        ListView lv = new ListView(ctx);
        lv.setCacheColorHint(0);
        if (withDivider) {
            lv.setDivider(new ColorDrawable(Ui.divider(ctx)));
            lv.setDividerHeight(1);
        } else {
            lv.setDivider(null);
            lv.setDividerHeight(0);
            lv.setSelector(android.R.color.transparent);
        }
        return lv;
    }

    /**
     * 解析档案文件：按登录账号隔离。
     * 优先飞书 files/accounts/&lt;uid&gt;/resign_tracker/，再回落模块副本与旧全局路径。
     */
    static File archiveFile(String name) {
        return AccountPaths.resolveArchive(Config.appContextForSync(), PKG, null, name);
    }

    /** 应用内更新检查(多镜像只读拉 version.json; 不采集、不上传)。silent=true 仅在有新版/公告时弹。 */
    static void checkUpdate(final Context ctx, final boolean silent) {
        if (!silent) Toast.makeText(ctx, "检查更新中…", Toast.LENGTH_SHORT).show();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                String json = null;
                for (String u : UPDATE_MIRRORS) {
                    try {
                        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
                        c.setConnectTimeout(5000); c.setReadTimeout(8000);
                        c.setRequestProperty("User-Agent", "FeishuKit");
                        if (c.getResponseCode() != 200) { c.disconnect(); continue; }
                        InputStream is = c.getInputStream();
                        ByteArrayOutputStream bo = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192]; int n;
                        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
                        is.close(); c.disconnect();
                        json = new String(bo.toByteArray(), "UTF-8");
                        break;
                    } catch (Throwable ignore) { }
                }
                final String result = json;
                MAIN.post(new Runnable() {
                    @Override public void run() { showUpdateResult(ctx, result, silent); }
                });
            }
        }, "FeishuKit-update");
        t.setDaemon(true); t.start();
    }

    /** 解析 version.json 并弹更新/公告对话框。 */
    static void showUpdateResult(final Context ctx, String json, boolean silent) {
        try {
            if (json == null) {
                if (!silent) Toast.makeText(ctx, "检查更新失败（网络不可达）", Toast.LENGTH_LONG).show();
                return;
            }
            JSONObject o = new JSONObject(json);
            int vc = o.optInt("versionCode", 0);
            String vn = o.optString("versionName", "");
            String notice = o.optString("notice", "").trim();
            String changelog = o.optString("changelog", "").trim();
            String channel = o.optString("channel", "").trim();
            String dl = "";
            org.json.JSONArray da = o.optJSONArray("downloads");
            if (da != null && da.length() > 0) dl = da.optString(0, "");
            if (dl.isEmpty()) dl = o.optString("download", "");
            boolean newer = vc > moduleVersionCode();
            boolean hasNotice = !notice.isEmpty();
            if (!newer && !hasNotice) {
                if (!silent) Toast.makeText(ctx, "已是最新（v" + moduleVersion() + "）", Toast.LENGTH_SHORT).show();
                return;
            }
            StringBuilder msg = new StringBuilder();
            if (hasNotice) msg.append("📢 ").append(notice).append("\n\n");
            if (newer) {
                msg.append("发现新版 v").append(vn).append("（当前 v").append(moduleVersion()).append("）");
                if (!changelog.isEmpty()) msg.append("\n\n").append(changelog);
            }
            AlertDialog.Builder b = new AlertDialog.Builder(ctx)
                    .setTitle(newer ? "有新版本" : "公告")
                    .setMessage(msg.toString());
            final String durl = dl, churl = channel;
            if (newer && !dl.isEmpty())
                b.setPositiveButton("去下载", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { openUrl(ctx, durl); }
                });
            if (!channel.isEmpty())
                b.setNeutralButton("讨论群", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { openUrl(ctx, churl); }
                });
            b.setNegativeButton("关闭", null);
            Ui.showDialog(b);
        } catch (Throwable t) {
            if (!silent) Toast.makeText(ctx, "更新信息解析失败", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 诊断日志弹窗: 显示 fucklark_log.txt 尾部 + 复制到剪贴板 + 清空。
     * 终端用户反馈「防撤回不生效」时, 点开→复制→发作者, 一看便知(版本/安装/拦截)。
     */
    static void showDiagLog(final Context ctx) {
        LogViewer.show(ctx, "诊断日志", new LogViewer.Reader() {
            @Override public String read() { return Diag.read(); }
        }, new LogViewer.Cleaner() {
            @Override public void clear() { Diag.clear(); }
        }, true);
    }

    /**
     * 后台消息存档: 读 notif_archive.txt(每行 "时间\\t发送人\\t正文"), 倒序显示 + 复制 + 清空。
     * 救「后台/离线被撤回」的消息 —— 撤回后服务器不下发原文, 但原文弹过通知, 在这里能翻到。
     */
    static void showNotifArchive(final Context ctx) {
        final File archive = NotifArchive.resolveArchiveFile();
        final String content = NotifArchive.read();
        if (content.trim().isEmpty()) {
            Ui.showDialog(new AlertDialog.Builder(ctx).setTitle("后台消息存档")
                    .setMessage("暂无记录。\n\n开启「后台消息存档」后，后台/离线时被撤回的消息会在这里留底。\n前提：飞书通知开启「消息预览」。")
                    .setPositiveButton("关闭", null));
            return;
        }
        String[] lines = content.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = lines.length - 1; i >= 0; i--) {
            String ln = lines[i].trim();
            if (ln.isEmpty()) continue;
            String[] c = ln.split("\t", 3);
            if (c.length >= 3) sb.append(c[0]).append("  ·  ").append(c[1]).append("\n").append(c[2]).append("\n\n");
            else sb.append(ln.replace("\t", "  ·  ")).append("\n\n");
        }
        final TextView tv = new TextView(ctx);
        tv.setText(sb.toString());
        tv.setTextSize(13);
        tv.setTextColor(Ui.titleColor(ctx));
        int p = Ui.dp(ctx, 12);
        tv.setPadding(p, p, p, p);
        tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(ctx);
        sv.addView(tv);
        Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle("后台消息存档")
                .setView(sv)
                .setPositiveButton("复制全部", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            android.content.ClipboardManager cm =
                                    (android.content.ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("notif_archive", content));
                            Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show();
                        } catch (Throwable t) { }
                    }
                })
                .setNeutralButton("清空", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        confirmClear(ctx, "后台消息存档", archive);
                    }
                })
                .setNegativeButton("关闭", null));
    }

    /** 退群/被移除记录: 读 leave_log.txt(每行 "时间\\t文案"), 倒序显示 + 复制 + 清空。 */
    static void showLeaveLog(final Context ctx) {
        final File f = AccountPaths.resolveMessageFile(ctx, PKG, AccountPaths.currentUid, "leave_log.txt");
        String content = "";
        try { if (f.exists()) content = new String(Diag.readBytes(f), "UTF-8"); } catch (Throwable ignored) {}
        if (content.trim().isEmpty()) {
            Ui.showDialog(new AlertDialog.Builder(ctx).setTitle("退群/移除记录")
                    .setMessage("暂无记录。开启「退群提醒」后会记到这里。")
                    .setPositiveButton("关闭", null));
            return;
        }
        String[] lines = content.split("\n");
        StringBuilder sb = new StringBuilder();
        int cnt = 0;
        for (int i = lines.length - 1; i >= 0; i--) {
            String ln = lines[i].trim();
            if (ln.isEmpty()) continue;
            sb.append(ln.replace("\t", "  ·  ")).append("\n");
            cnt++;
        }
        final String full = content;
        final TextView tv = new TextView(ctx);
        tv.setText(sb.toString());
        tv.setTextSize(13);
        tv.setTextColor(Ui.titleColor(ctx));
        int p = Ui.dp(ctx, 12);
        tv.setPadding(p, p, p, p);
        tv.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(ctx);
        sv.addView(tv);
        Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle("退群/移除记录（" + cnt + "）")
                .setView(sv)
                .setPositiveButton("复制", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            android.content.ClipboardManager cm =
                                    (android.content.ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("FeishuKit_leave", full));
                            Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show();
                        } catch (Throwable t) { }
                    }
                })
                .setNeutralButton("清空", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        confirmClear(ctx, "退群和移除记录", f);
                    }
                })
                .setNegativeButton("关闭", null));
    }

    private static void confirmClear(final Context context, String label, final File file) {
        Ui.showDialog(new AlertDialog.Builder(context)
                .setTitle("清空" + label + "？")
                .setMessage("将删除当前账号的本地记录，此操作无法撤销。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        boolean cleared = false;
                        try {
                            cleared = file != null && (!file.exists() || (file.isFile() && file.delete()));
                        } catch (SecurityException denied) {
                            android.util.Log.w("FeishuKit", "记录清除失败", denied);
                        }
                        Toast.makeText(context, cleared ? "已清空" : "清空失败，请重试",
                                Toast.LENGTH_SHORT).show();
                    }
                }));
    }

    // ── 被踢群聊天记录（异步加载 + ListView ViewHolder + 200ms 防抖） ──

    private static final class KickedExportItem {
        final File file;
        final String display;
        final String haystack;
        KickedExportItem(File file, String display, String haystack) {
            this.file = file;
            this.display = display;
            this.haystack = haystack;
        }
    }

    private static final class KickedExportsAdapter extends BaseAdapter {
        private final Context ctx;
        private List<KickedExportItem> items = Collections.emptyList();

        KickedExportsAdapter(Context ctx) { this.ctx = ctx; }

        void setItems(List<KickedExportItem> next) {
            this.items = next != null ? next : Collections.<KickedExportItem>emptyList();
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public KickedExportItem getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        private static final class Holder {
            final TextView title;
            Holder(TextView title) { this.title = title; }
        }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                TextView row = new TextView(ctx);
                row.setTextSize(15);
                row.setTextColor(Ui.accent(ctx));
                row.setPadding(Ui.dp(ctx, 4), Ui.dp(ctx, 12), Ui.dp(ctx, 4), Ui.dp(ctx, 12));
                h = new Holder(row);
                row.setTag(h);
                convertView = row;
            } else {
                h = (Holder) convertView.getTag();
            }
            h.title.setText(items.get(position).display);
            return convertView;
        }
    }

    private static File[] findKickedFiles(Context ctx) {
        java.io.FilenameFilter filter = new java.io.FilenameFilter() {
            @Override public boolean accept(File d, String n) {
                return n.startsWith("kicked_") && n.endsWith(".txt");
            }
        };
        File dir = AccountPaths.accountRoot(ctx, PKG, AccountPaths.currentUid);
        File[] found = dir.listFiles(filter);
        if (found == null || found.length == 0) {
            found = new File("/data/data/" + PKG + "/files").listFiles(filter);
        }
        if ((found == null || found.length == 0) && ctx != null) {
            File local = ctx.getFilesDir();
            if (local != null) found = local.listFiles(filter);
        }
        return found;
    }

    /** 被踢群聊天记录: 列出 files/kicked_*.txt, 异步加载 + ListView 复用 + 防抖搜索。 */
    static void showKickedExports(final Context ctx) {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(ctx, 14);
        root.setPadding(p, p, p, Ui.dp(ctx, 6));

        final EditText search = createSearchInput(ctx, "搜索群名 / 消息内容");
        root.addView(search, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView status = createStatusView(ctx, "正在读取…");
        root.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final ListView listView = createDialogListView(ctx, true);
        listView.setVisibility(View.GONE);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dialogListHeight(ctx)));

        final KickedExportsAdapter adapter = new KickedExportsAdapter(ctx);
        listView.setAdapter(adapter);

        final AlertDialog dlg = Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle("被踢群聊天记录")
                .setView(root)
                .setNegativeButton("关闭", null));

        final List<KickedExportItem> allItems = new ArrayList<KickedExportItem>();
        final boolean[] loaded = { false };

        final Runnable applyFilter = new Runnable() {
            @Override public void run() {
                if (!dlg.isShowing() || !loaded[0]) return;
                if (allItems.isEmpty()) {
                    status.setText("暂无记录。开启「保留被踢群聊天记录」后会自动导出。");
                    status.setVisibility(View.VISIBLE);
                    listView.setVisibility(View.GONE);
                    return;
                }
                String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
                List<KickedExportItem> filtered;
                if (q.isEmpty()) {
                    filtered = allItems;
                } else {
                    filtered = new ArrayList<KickedExportItem>();
                    for (int i = 0; i < allItems.size(); i++) {
                        KickedExportItem item = allItems.get(i);
                        if (item.haystack.indexOf(q) >= 0) filtered.add(item);
                    }
                }
                adapter.setItems(filtered);
                if (filtered.isEmpty()) {
                    status.setText("无匹配");
                    status.setVisibility(View.VISIBLE);
                    listView.setVisibility(View.GONE);
                } else {
                    status.setVisibility(View.GONE);
                    listView.setVisibility(View.VISIBLE);
                }
            }
        };

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                MAIN.removeCallbacks(applyFilter);
                MAIN.postDelayed(applyFilter, SEARCH_DEBOUNCE_MS);
            }
        });

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                KickedExportItem item = adapter.getItem(position);
                if (item != null) {
                    dlg.dismiss();
                    showKickedFile(ctx, item.file);
                }
            }
        });

        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface d) {
                MAIN.removeCallbacks(applyFilter);
            }
        });

        IO.execute(new Runnable() {
            @Override public void run() {
                final List<KickedExportItem> built = new ArrayList<KickedExportItem>();
                try {
                    File[] files = findKickedFiles(ctx);
                    if (files != null && files.length > 0) {
                        java.util.Arrays.sort(files, new Comparator<File>() {
                            @Override public int compare(File a, File b) {
                                return Long.compare(b.lastModified(), a.lastModified());
                            }
                        });
                        for (int i = 0; i < files.length; i++) {
                            File f = files[i];
                            String label = f.getName();
                            String content = "";
                            try {
                                content = new String(Diag.readBytes(f), "UTF-8");
                                int nl = content.indexOf('\n');
                                String first = nl > 0 ? content.substring(0, nl) : content;
                                if (first.startsWith("群: ")) label = first.substring(3).trim();
                            } catch (Throwable ignored) { }
                            String display = label + "   (" + (f.length() / 1024 + 1) + "KB)";
                            String haystack = (label + " " + content).toLowerCase(Locale.ROOT);
                            built.add(new KickedExportItem(f, display, haystack));
                        }
                    }
                } catch (Throwable t) {
                    android.util.Log.w("FeishuKit", "showKickedExports load err " + t);
                }
                MAIN.post(new Runnable() {
                    @Override public void run() {
                        if (!dlg.isShowing()) return;
                        allItems.clear();
                        allItems.addAll(built);
                        loaded[0] = true;
                        dlg.setTitle("被踢群聊天记录（" + allItems.size() + "）");
                        applyFilter.run();
                    }
                });
            }
        });
    }

    // ── 单个被踢群导出文件（异步加载 + ListView 双类型 ViewHolder） ──

    private static final class KickedMsgItem {
        final boolean isSystem;
        final String header;
        final String body;
        KickedMsgItem(boolean isSystem, String header, String body) {
            this.isSystem = isSystem;
            this.header = header;
            this.body = body;
        }
    }

    private static final class KickedMsgAdapter extends BaseAdapter {
        private static final int TYPE_SYSTEM = 0;
        private static final int TYPE_BUBBLE = 1;

        private final Context ctx;
        private List<KickedMsgItem> items = Collections.emptyList();

        KickedMsgAdapter(Context ctx) { this.ctx = ctx; }

        void setItems(List<KickedMsgItem> next) {
            this.items = next != null ? next : Collections.<KickedMsgItem>emptyList();
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public KickedMsgItem getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) {
            return items.get(position).isSystem ? TYPE_SYSTEM : TYPE_BUBBLE;
        }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return false; }

        private static final class SystemHolder {
            final TextView text;
            SystemHolder(TextView text) { this.text = text; }
        }

        private static final class BubbleHolder {
            final TextView header;
            final TextView body;
            BubbleHolder(TextView header, TextView body) {
                this.header = header;
                this.body = body;
            }
        }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            KickedMsgItem item = items.get(position);
            if (item.isSystem) {
                SystemHolder sh;
                if (convertView == null) {
                    TextView sv = new TextView(ctx);
                    sv.setTextSize(10);
                    sv.setTextColor(Ui.subColor(ctx));
                    sv.setGravity(Gravity.CENTER);
                    sv.setPadding(Ui.dp(ctx, 8), Ui.dp(ctx, 4), Ui.dp(ctx, 8), Ui.dp(ctx, 4));
                    sh = new SystemHolder(sv);
                    sv.setTag(sh);
                    convertView = sv;
                } else {
                    sh = (SystemHolder) convertView.getTag();
                }
                sh.text.setText(item.body);
                return convertView;
            }
            BubbleHolder bh;
            if (convertView == null) {
                LinearLayout wrap = new LinearLayout(ctx);
                wrap.setOrientation(LinearLayout.VERTICAL);
                wrap.setPadding(Ui.dp(ctx, 10), Ui.dp(ctx, 4), Ui.dp(ctx, 10), Ui.dp(ctx, 4));

                TextView h = new TextView(ctx);
                h.setTextSize(11);
                h.setTextColor(Ui.subColor(ctx));
                h.setPadding(Ui.dp(ctx, 4), Ui.dp(ctx, 4), 0, Ui.dp(ctx, 2));
                wrap.addView(h);

                TextView bub = new TextView(ctx);
                bub.setTextSize(15);
                bub.setTextColor(Ui.titleColor(ctx));
                bub.setTextIsSelectable(true);
                bub.setPadding(Ui.dp(ctx, 12), Ui.dp(ctx, 8), Ui.dp(ctx, 12), Ui.dp(ctx, 8));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(Ui.isNight(ctx) ? 0xFF2B3A55 : 0xFFE8F0FE);
                bg.setCornerRadius(Ui.dp(ctx, 14));
                bub.setBackground(bg);

                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.addView(bub);
                wrap.addView(row);

                bh = new BubbleHolder(h, bub);
                wrap.setTag(bh);
                convertView = wrap;
            } else {
                bh = (BubbleHolder) convertView.getTag();
            }
            bh.header.setText(item.header);
            bh.body.setText(item.body);
            return convertView;
        }
    }

    /** 单个被踢群导出文件：异步解析 + ListView 气泡渲染 + 复制/分享全文。 */
    static void showKickedFile(final Context ctx, final File file) {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);

        final TextView status = createStatusView(ctx, "正在读取…");
        root.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final ListView listView = createDialogListView(ctx, false);
        listView.setVisibility(View.GONE);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dialogListHeight(ctx)));

        final KickedMsgAdapter adapter = new KickedMsgAdapter(ctx);
        listView.setAdapter(adapter);

        final String[] shareHolder = { null };
        final AlertDialog dlg = Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle(file.getName())
                .setView(root)
                .setPositiveButton("复制", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (shareHolder[0] == null) {
                            Toast.makeText(ctx, "正在读取中…", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        try {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                    ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("kicked", shareHolder[0]));
                            Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show();
                        } catch (Throwable t) { }
                    }
                })
                .setNeutralButton("分享", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        if (shareHolder[0] == null) {
                            Toast.makeText(ctx, "正在读取中…", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        try {
                            Intent s = new Intent(Intent.ACTION_SEND);
                            s.setType("text/plain");
                            s.putExtra(Intent.EXTRA_TEXT, shareHolder[0]);
                            ctx.startActivity(Intent.createChooser(s, "分享被踢群记录")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        } catch (Throwable t) { }
                    }
                })
                .setNegativeButton("关闭", null));

        IO.execute(new Runnable() {
            @Override public void run() {
                String content;
                try { content = new String(Diag.readBytes(file), "UTF-8"); }
                catch (Throwable t) { content = "读取失败: " + t; }
                String title = file.getName();
                StringBuilder share = new StringBuilder();
                final List<KickedMsgItem> items = new ArrayList<KickedMsgItem>();
                for (String line : content.split("\n")) {
                    if (line.startsWith("群: ")) { title = line.substring(3).trim(); continue; }
                    String[] p = line.split("\t", 3);
                    if (p.length < 3) continue;
                    String time = p[0], name = p[1], text = p[2];
                    share.append(name).append(" (").append(time).append("): ").append(text).append("\n");
                    if ("系统".equals(name)) {
                        String st = text.replace("{from_user}", "某人").replace("{to_chatters}", "某成员");
                        if (st.length() > 80) st = st.substring(0, 80);
                        items.add(new KickedMsgItem(true, "", "— " + st + " —"));
                    } else {
                        items.add(new KickedMsgItem(false, name + "  ·  " + time, text));
                    }
                }
                final String finalTitle = title;
                final String finalShare = "群: " + title + "\n" + share.toString();
                MAIN.post(new Runnable() {
                    @Override public void run() {
                        if (!dlg.isShowing()) return;
                        dlg.setTitle(finalTitle);
                        shareHolder[0] = finalShare;
                        if (items.isEmpty()) {
                            status.setText("(无可显示的消息)");
                            status.setVisibility(View.VISIBLE);
                            listView.setVisibility(View.GONE);
                        } else {
                            adapter.setItems(items);
                            status.setVisibility(View.GONE);
                            listView.setVisibility(View.VISIBLE);
                        }
                    }
                });
            }
        });
    }

    private static volatile Bitmap rewardCache;

    /**
     * 加载 assets/reward.png：
     * - 模块进程：直接读本 APK assets（不依赖 MODULE_PATH）；
     * - 飞书进程：从 MODULE_PATH / 模块包 sourceDir 的 APK zip 内读 entry。
     */
    static Bitmap loadReward(Context ctx) {
        Bitmap hit = rewardCache;
        if (hit != null && !hit.isRecycled()) return hit;
        try {
            if (ctx != null && "com.chekayo.feishuantirecall".equals(ctx.getPackageName())) {
                InputStream is = ctx.getAssets().open("reward.png");
                try {
                    Bitmap bm = decodeRewardStream(is);
                    if (bm != null) { rewardCache = bm; return bm; }
                } finally { is.close(); }
            }
            String mp = moduleApkPath();
            if (mp == null && ctx != null) {
                try {
                    mp = ctx.getPackageManager().getApplicationInfo("com.chekayo.feishuantirecall", 0).sourceDir;
                } catch (Throwable ignored) { }
            }
            if (mp != null) {
                ZipFile zf = new ZipFile(mp);
                try {
                    ZipEntry e = zf.getEntry("assets/reward.png");
                    if (e == null) e = zf.getEntry("reward.png");
                    if (e != null) {
                        InputStream is = zf.getInputStream(e);
                        try {
                            Bitmap bm = decodeRewardStream(is);
                            if (bm != null) { rewardCache = bm; return bm; }
                        } finally { is.close(); }
                    }
                } finally { zf.close(); }
            }
        } catch (Throwable t) {
            android.util.Log.w("FeishuKit", "reward load err " + t);
        }
        return null;
    }

    private static Bitmap decodeRewardStream(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int r;
        while ((r = is.read(buf)) != -1) bo.write(buf, 0, r);
        byte[] b = bo.toByteArray();
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.RGB_565;
        o.inSampleSize = 2;
        return BitmapFactory.decodeByteArray(b, 0, b.length, o);
    }

    static void showReward(final Context ctx) {
        Bitmap bmp = loadReward(ctx);
        if (bmp == null) {
            Ui.showDialog(new AlertDialog.Builder(ctx).setTitle("赞赏 FeishuKit")
                    .setMessage("赞赏码资源缺失。可打开讨论群或项目主页支持作者。\n\n赞助纯属鼓励，与功能无关，所有功能开源免费。")
                    .setPositiveButton("关闭", null));
            return;
        }
        showReward(ctx, bmp);
    }

    /** 放大赞赏码(便于扫码/长按识别)。 */
    static void showReward(final Context ctx, Bitmap bmp) {
        ImageView iv = new ImageView(ctx);
        int sz = Ui.dp(ctx, 300);
        iv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        iv.setImageBitmap(bmp);
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(Gravity.CENTER);
        int p = Ui.dp(ctx, 16);
        wrap.setPadding(p, p, p, p);
        wrap.addView(iv);
        Ui.showDialog(new AlertDialog.Builder(ctx)
                .setTitle("赞赏 FeishuKit")
                .setMessage("感谢支持维护与版本适配。\n微信「扫一扫 → 相册」或长按识别二维码。\n赞助纯属鼓励，与功能解锁无关。")
                .setView(wrap)
                .setPositiveButton("关闭", null));
    }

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

    private static String firstNonEmptyField(JSONObject a, JSONObject b, String key) {
        if (a != null) {
            String va = a.optString(key, "");
            if (!va.isEmpty()) return va;
        }
        if (b != null) {
            String vb = b.optString(key, "");
            if (!vb.isEmpty()) return vb;
        }
        return "";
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

            final ProfileAdapter adapter = new ProfileAdapter(ctx);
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
                    else showProfileDetail(ctx, item.person.uid, item.person.profile, item.person.resignedEntry, strictCurrent);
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

    private static String archiveRevision(File file) {
        return file.getAbsolutePath() + ":" + file.lastModified() + ":" + file.length();
    }

    static void add(StringBuilder sb, String label, String v) {
        if (v != null && !v.isEmpty()) sb.append("\n  ").append(label).append("：").append(v);
    }

    static long optLong(JSONObject o, String k) {
        if (o == null) return 0;
        try { return Long.parseLong(o.optString(k, "0")); } catch (Throwable t) { return o.optLong(k, 0); }
    }

    static long optLong(JSONObject o, String k, long fallback) {
        long value = optLong(o, k);
        return value > 0 ? value : fallback;
    }

    private static long normalizeEpochSec(long t) {
        return t > 100000000000L ? t / 1000L : t;
    }

    static String fmtDate(long sec) {
        if (sec <= 0 || sec > Long.MAX_VALUE / 1000L) return "?";
        try {
            return new java.text.SimpleDateFormat(MessageTimeFormat.DEFAULT, Locale.US)
                    .format(new java.util.Date(sec * 1000L));
        } catch (Throwable t) { return "?"; }
    }

    /** 同事详情弹窗：展示所有已归档字段 + 复制全部；飞书进程内额外提供「打开飞书资料页」。 */
    static void showProfileDetail(final Context ctx, final String uid,
                                  JSONObject pr, JSONObject resignedEntry) {
        showProfileDetail(ctx, uid, pr, resignedEntry, false);
    }

    static void showProfileDetail(final Context ctx, final String uid,
                                  JSONObject pr, JSONObject resignedEntry,
                                  final boolean watchCurrentScopeOnly) {
        final String detailScope = ArchiveRuntime.key(ctx);
        String name = firstNonEmptyField(pr, resignedEntry, "name");
        if (isEmpty(name)) name = uid != null ? uid : "";

        String enName = firstNonEmptyField(pr, resignedEntry, "en_us_name");

        boolean isResigned = resignedEntry != null
                || (pr != null && (pr.optBoolean("is_resigned", false) || pr.optBoolean("legacy_was_resigned", false)));
        boolean isFrozen = (resignedEntry != null && resignedEntry.optBoolean("is_frozen", false))
                || (pr != null && pr.optBoolean("is_frozen", false));
        String status;
        if (isResigned) {
            status = isFrozen ? "已离职 · 已冻结" : "已离职";
        } else if (pr != null) {
            status = kindLabel(classifyProfile(pr));
        } else {
            status = "未知";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("姓名：").append(name);
        if (!isEmpty(enName) && !enName.equals(name)) sb.append(" (").append(enName).append(")");
        sb.append("\n状态：").append(status);
        if (pr != null && pr.optLong("legacy_imported_at") > 0) {
            sb.append("\n资料来源：旧版档案迁入");
            sb.append(pr.optLong("basic_verified_at") > 0 ? "（基础信息已接口核验）" : "（保留历史记录）");
        }

        String detailCompany = firstNonEmptyField(pr, resignedEntry, "company");
        appendDetailField(sb, "公司", ProfileBulk.isValidCompany(detailCompany) ? detailCompany : "");
        appendDetailField(sb, "部门", firstNonEmptyField(resignedEntry, pr, "department"));
        appendDetailField(sb, "职务", firstNonEmptyField(pr, resignedEntry, "position"));
        appendDetailField(sb, "工号", firstNonEmptyField(pr, resignedEntry, "employee_id"));
        appendDetailField(sb, "邮箱", firstNonEmptyField(pr, resignedEntry, "email"));
        appendDetailField(sb, "手机", firstNonEmptyField(pr, resignedEntry, "phone"));
        appendDetailField(sb, "上级", firstNonEmptyField(pr, resignedEntry, "leader"));
        if (pr != null) {
            appendDetailField(sb, "群昵称", pr.optString("nickname", ""));
        }
        String tenantId = firstNonEmptyField(pr, resignedEntry, "tenant_id");
        if (!isEmpty(tenantId) && !"1".equals(tenantId)) {
            appendDetailField(sb, "企业 ID", tenantId);
        }
        appendDetailField(sb, "UID", uid);

        long ut = 0;
        if (resignedEntry != null) ut = optLong(resignedEntry, "resigned_at", optLong(resignedEntry, "update_time"));
        if (ut <= 0 && pr != null) ut = optLong(pr, "resigned_at", optLong(pr, "update_time"));
        ut = normalizeEpochSec(ut);
        if (isResigned && ut > 0) sb.append("\n离职时间：").append(fmtDate(ut));
        if (pr == null) sb.append("\n\n（仅保留历史离职名单，无详细通讯录资料）");

        final String detailText = sb.toString();
        final String cardUid = resolveProfileCardUid(uid, pr, resignedEntry);

        TextView tv = new TextView(ctx);
        tv.setText(detailText);
        tv.setTextSize(14);
        tv.setLineSpacing(0f, 1.25f);
        tv.setTextColor(Ui.titleColor(ctx));
        tv.setTextIsSelectable(true);
        int p = Ui.dp(ctx, 16);
        tv.setPadding(p, p, p, p);

        ScrollView sv = new ScrollView(ctx);
        sv.addView(tv);

        AlertDialog.Builder builder = new AlertDialog.Builder(ctx)
                .setTitle(name)
                .setView(sv)
                .setPositiveButton("复制全部", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                    ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("FeishuKit_profile", detailText));
                            Toast.makeText(ctx, "已复制", Toast.LENGTH_SHORT).show();
                        } catch (Throwable t) {
                            Toast.makeText(ctx, "复制失败: " + t, Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("关闭", null);
        if (!cardUid.isEmpty()) {
            builder.setNeutralButton("打开资料卡", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    if (!watchCurrentScopeOnly || detailScope.equals(ArchiveRuntime.key(ctx))) {
                        openProfileCard(ctx, cardUid);
                    }
                }
            });
        }
        final AlertDialog detailDialog = Ui.showDialog(builder);
        if (watchCurrentScopeOnly) {
            final Runnable scopeWatch = new Runnable() {
                public void run() {
                    if (!detailDialog.isShowing()) return;
                    if (!detailScope.equals(ArchiveRuntime.key(ctx))) { detailDialog.dismiss(); return; }
                    MAIN.postDelayed(this, 500);
                }
            };
            detailDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                public void onDismiss(DialogInterface ignored) { MAIN.removeCallbacks(scopeWatch); }
            });
            MAIN.post(scopeWatch);
        }
    }

    static String resolveProfileCardUid(String uid, JSONObject pr, JSONObject resignedEntry) {
        return HistoricalArchiveScanner.resolveProfileCardUid(uid, pr, resignedEntry);
    }

    private static void appendDetailField(StringBuilder sb, String label, String value) {
        if (!isEmpty(value)) sb.append("\n").append(label).append("：").append(value);
    }

    /**
     * 打开同事飞书资料卡（飞书进程内直接拉起 UserProfileActivityV3/V4；
     * 桌面模块进程经鉴权一次性令牌通知目标飞书宿主并切到前台打开资料卡）。
     */
    static void openProfileCard(Context ctx, String uid) {
        if (ctx == null || !ProfileBulk.isValidNumericUid(uid)) return;
        if (!Config.MODULE_PKG.equals(ctx.getPackageName())) {
            openChat(ctx, uid);
            return;
        }
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            String targetHost = null;
            Intent launchIntent = null;
            ArchiveScope cur = ArchiveRuntime.current(ctx);
            if (cur != null && !Config.MODULE_PKG.equals(cur.source)) {
                Intent cand = pm.getLaunchIntentForPackage(cur.source);
                if (cand != null) {
                    targetHost = cur.source;
                    launchIntent = cand;
                }
            }
            if (targetHost == null) {
                for (String pkg : Config.knownHostPackages()) {
                    Intent cand = pm.getLaunchIntentForPackage(pkg);
                    if (cand != null) {
                        targetHost = pkg;
                        launchIntent = cand;
                        break;
                    }
                }
            }
            if (targetHost == null || launchIntent == null) {
                Toast.makeText(ctx, "未检测到已安装的飞书客户端", Toast.LENGTH_SHORT).show();
                return;
            }
            String token = ConfigProvider.stageOpenProfileRequest(targetHost, uid);
            Intent req = new Intent(ArchiveSync.ACTION_OPEN_PROFILE);
            req.setPackage(targetHost);
            req.putExtra("token", token);
            ctx.sendBroadcast(req);
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            ctx.startActivity(launchIntent);
        } catch (Throwable t) {
            Toast.makeText(ctx, "打开飞书资料卡失败: " + t.getClass().getSimpleName(), Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 按 uid 在当前飞书宿主进程内打开该同事资料页（兼容飞书 8.x V4 与 7.x V3，以及国内版/国际版/白标定制版包名）。
     */
    static void openChat(Context ctx, String uid) {
        if (ctx == null || !ProfileBulk.isValidNumericUid(uid)) return;
        String hostPkg = !Config.MODULE_PKG.equals(ctx.getPackageName()) ? ctx.getPackageName() : PKG;
        if (!ProfileActivityRoutes.open(ctx, hostPkg, uid)) {
            Toast.makeText(ctx, "当前版本的资料卡入口不可用", Toast.LENGTH_SHORT).show();
        }
    }

    /** 打开外链(优先系统浏览器)。 */
    static void openUrl(Context ctx, String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable ignored) { }
    }

    // ── 全员档案分类与列表 ──────────────────────────────────────────
    static final String KIND_EMPLOYEE = "employee";
    static final String KIND_RESIGNED = "resigned";
    static final String KIND_EXTERNAL = "external";
    static final String KIND_BOT = "bot";
    static final int CHATTER_TYPE_UNKNOWN = 0;
    static final int CHATTER_TYPE_USER = 1;
    static final int CHATTER_TYPE_BOT = 2;

    static String classifyProfile(JSONObject pr) {
        if (pr == null) return KIND_EMPLOYEE;
        int chatterType = pr.optInt("chatter_type", CHATTER_TYPE_UNKNOWN);
        if (chatterType == CHATTER_TYPE_BOT) return KIND_BOT;
        if (pr.optBoolean("is_resigned", false)) return KIND_RESIGNED;
        if (!pr.optBoolean("is_home", false)) return KIND_EXTERNAL;
        if (chatterType == CHATTER_TYPE_USER) return KIND_EMPLOYEE;
        if (!isEmpty(pr.optString("department", ""))
                || !isEmpty(pr.optString("email", ""))
                || !isEmpty(pr.optString("employee_id", ""))
                || !isEmpty(pr.optString("position", ""))
                || !isEmpty(pr.optString("leader", ""))
                || !isEmpty(pr.optString("phone", ""))) return KIND_EMPLOYEE;
        return KIND_BOT;
    }

    static boolean isEmpty(String s) { return s == null || s.length() == 0; }

    static String kindLabel(String kind) {
        if (KIND_RESIGNED.equals(kind)) return "已离职";
        if (KIND_EXTERNAL.equals(kind)) return "外部";
        if (KIND_BOT.equals(kind)) return "机器人";
        return "同事";
    }

    static String kindIcon(String kind) {
        if (KIND_RESIGNED.equals(kind)) return "🚪";
        if (KIND_EXTERNAL.equals(kind)) return "🌐";
        if (KIND_BOT.equals(kind)) return "🤖";
        return "🏢";
    }

    static int kindRank(String kind) {
        if (KIND_EMPLOYEE.equals(kind)) return 0;
        if (KIND_RESIGNED.equals(kind)) return 1;
        if (KIND_EXTERNAL.equals(kind)) return 2;
        if (KIND_BOT.equals(kind)) return 3;
        return 4;
    }

    /** 全员档案人数（默认统计全量多账号去重后的合法 UID 条目）。 */
    static int profilesCount() {
        try {
            return HistoricalArchiveScanner.load((Context) null, HistoricalArchiveScanner.SCOPE_ALL).totalProfileCount;
        } catch (Throwable t) { return -1; }
    }

    private static final class ProfileRow {
        final String uid;
        final String kind;
        final String displayText;
        final String haystack;
        final JSONObject profile;
        final JSONObject resignedEntry;
        final List<ProfileDepartmentPaths.Segment> department;

        ProfileRow(String uid, String kind, String displayText, String haystack, JSONObject profile,
                   JSONObject resignedEntry, List<ProfileDepartmentPaths.Segment> department) {
            this.uid = uid;
            this.kind = kind;
            this.displayText = displayText;
            this.haystack = haystack;
            this.profile = profile;
            this.resignedEntry = resignedEntry;
            this.department = department;
        }
    }

    private static final class DepartmentGroup {
        final String key;
        final String label;
        final Map<String, DepartmentGroup> children = new LinkedHashMap<>();
        final List<ProfileRow> people = new ArrayList<>();
        int count;

        DepartmentGroup(String key, String label) {
            this.key = key;
            this.label = label;
        }

        void add(ProfileRow person) {
            DepartmentGroup group = this;
            for (ProfileDepartmentPaths.Segment segment : person.department) {
                DepartmentGroup child = group.children.get(segment.key);
                if (child == null) {
                    String childKey = group.key + segment.key.length() + ":" + segment.key;
                    child = new DepartmentGroup(childKey, segment.label);
                    group.children.put(segment.key, child);
                }
                child.count++;
                group = child;
            }
            group.people.add(person);
        }
    }

    private static final class ProfileListItem {
        final DepartmentGroup group;
        final ProfileRow person;
        final int depth;
        final boolean expanded;

        ProfileListItem(DepartmentGroup group, ProfileRow person, int depth, boolean expanded) {
            this.group = group;
            this.person = person;
            this.depth = depth;
            this.expanded = expanded;
        }
    }

    private static final class ProfileAdapter extends BaseAdapter {
        private final Context ctx;
        private final Map<String, Boolean> expansion = new HashMap<>();
        private final List<ProfileListItem> items = new ArrayList<>();
        private DepartmentGroup root;
        private List<ProfileRow> rows = Collections.emptyList();
        private boolean searching;
        private boolean grouped = true;

        ProfileAdapter(Context ctx) { this.ctx = ctx; }

        void setItems(List<ProfileRow> next, boolean searchActive) {
            rows = next;
            searching = searchActive;
            rebuild();
        }

        void setGrouped(boolean value) {
            if (grouped == value) return;
            grouped = value;
            rebuild();
        }

        private void rebuild() {
            if (grouped) {
                root = new DepartmentGroup("", "");
                for (ProfileRow person : rows) root.add(person);
            } else {
                root = null;
            }
            render();
        }

        void reset() {
            expansion.clear();
            setItems(Collections.<ProfileRow>emptyList(), false);
        }

        void toggle(ProfileListItem item) {
            if (searching) return;
            expansion.put(item.group.key, !item.expanded);
            render();
        }

        private void render() {
            items.clear();
            if (grouped) append(root, 0);
            else for (ProfileRow person : rows) items.add(new ProfileListItem(null, person, 0, false));
            notifyDataSetChanged();
        }

        private void append(DepartmentGroup parent, int depth) {
            List<DepartmentGroup> groups = new ArrayList<>(parent.children.values());
            Collections.sort(groups, new Comparator<DepartmentGroup>() {
                @Override public int compare(DepartmentGroup left, DepartmentGroup right) {
                    int cmp = left.label.compareTo(right.label);
                    return cmp != 0 ? cmp : left.key.compareTo(right.key);
                }
            });
            for (DepartmentGroup group : groups) {
                Boolean saved = expansion.get(group.key);
                boolean expanded = searching || (saved == null ? depth == 0 : saved);
                items.add(new ProfileListItem(group, null, depth, expanded));
                if (expanded) append(group, depth + 1);
            }
            for (ProfileRow person : parent.people) items.add(new ProfileListItem(null, person, depth, false));
        }

        @Override public int getCount() { return items.size(); }
        @Override public ProfileListItem getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            TextView text = convertView == null ? new TextView(ctx) : (TextView) convertView;
            ProfileListItem item = items.get(position);
            int padding = Ui.dp(ctx, 4 + Math.min(item.depth, 6) * 14);
            text.setPaddingRelative(padding, Ui.dp(ctx, 10), Ui.dp(ctx, 4), Ui.dp(ctx, 10));
            text.setTextSize(14);
            if (item.group != null) {
                String arrow = searching ? "" : item.expanded ? "▾ " : "▸ ";
                text.setText(arrow + item.group.label + "（" + item.group.count + " 人）");
                text.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                text.setTextColor(Ui.titleColor(ctx));
            } else {
                text.setText(item.person.displayText);
                text.setTypeface(android.graphics.Typeface.DEFAULT);
                text.setTextColor(item.person.resignedEntry == null && KIND_RESIGNED.equals(item.person.kind)
                        ? (Ui.isNight(ctx) ? 0xFFE8A0A0 : 0xFFC06060) : Ui.titleColor(ctx));
            }
            return text;
        }
    }

    private static View createArchiveLayoutSelector(Context ctx, final ProfileAdapter adapter, final String key) {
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
            final ProfileAdapter adapter = new ProfileAdapter(ctx);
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
                    else showProfileDetail(ctx, item.person.uid, item.person.profile, null, strictCurrent);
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

    /** 记录页后台刷新人数文本（展示全量含历史人数 + 当前登录账号人数）；不阻塞 UI 线程。 */
    static View archiveCountRow(final Context ctx, final boolean resigned, View.OnClickListener click) {
        final Ui.NavRow row = Ui.navRow(ctx, resigned ? "离职名单" : "全员档案", "正在读取…", Ui.ACCENT, click);
        final TextView subtitle = row.subtitle;
        final String[] revision = { null };
        final AtomicBoolean busy = new AtomicBoolean(false);
        final Runnable reload = new Runnable() {
            @Override public void run() {
                if (!row.isAttachedToWindow()) return;
                if (busy.compareAndSet(false, true)) {
                    final String prevRev = revision[0];
                    IO.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                File filesDir = HistoricalArchiveScanner.resolveFilesDir(ctx);
                                HistoricalArchiveScanner.compactStoredArchives(filesDir);
                                ArchiveScope cur = ArchiveRuntime.current(ctx);
                                final String next = HistoricalArchiveScanner.fingerprint(filesDir, cur);
                                if (!next.equals(prevRev)) {
                                    HistoricalArchiveScanner.ScopedData data =
                                            HistoricalArchiveScanner.load(filesDir, cur, HistoricalArchiveScanner.SCOPE_ALL);
                                    final int total = resigned ? data.totalResignedCount : data.totalProfileCount;
                                    final int curCnt = resigned ? data.currentResignedCount : data.currentProfileCount;
                                    final String text = formatArchiveCountSubtitle(total, curCnt);
                                    revision[0] = next;
                                    MAIN.post(new Runnable() {
                                        @Override public void run() {
                                            if (row.isAttachedToWindow()) {
                                                subtitle.setText(text);
                                            }
                                        }
                                    });
                                }
                            } catch (Throwable ignored) {
                                MAIN.post(new Runnable() {
                                    @Override public void run() {
                                        if (row.isAttachedToWindow() && revision[0] == null) {
                                            subtitle.setText("读取失败，请刷新重试");
                                        }
                                    }
                                });
                            } finally {
                                busy.set(false);
                            }
                        }
                    });
                }
                MAIN.postDelayed(this, 2000);
            }
        };
        row.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { MAIN.removeCallbacks(reload); MAIN.post(reload); }
            @Override public void onViewDetachedFromWindow(View view) { MAIN.removeCallbacks(reload); }
        });
        return row;
    }

    static String formatArchiveCountSubtitle(int total, int currentCount) {
        return HistoricalArchiveScanner.formatCountSubtitle(total, currentCount);
    }

    /** 离职名单人数（默认统计全量多账号含历史去重人数）。 */
    static int resignCount() {
        try {
            return HistoricalArchiveScanner.load((Context) null, HistoricalArchiveScanner.SCOPE_ALL).totalResignedCount;
        } catch (Throwable t) { return -1; }
    }

    static String moduleApkPath() {
        try {
            Class<?> c = Class.forName("com.chekayo.feishuantirecall.AntiRecall");
            Object v = c.getField("MODULE_PATH").get(null);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) { return null; }
    }

    static String moduleVersion() { return ModuleBuild.VERSION; }
    static int moduleVersionCode() { return ModuleBuild.VERSION_CODE; }
}
