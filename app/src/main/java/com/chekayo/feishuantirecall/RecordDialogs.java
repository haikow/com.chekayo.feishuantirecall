package com.chekayo.feishuantirecall;

import static com.chekayo.feishuantirecall.DataViews.*;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class RecordDialogs {
    private RecordDialogs() { }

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

    static void showNotifArchive(Context context) { showHistory(context, true); }

    static void showLeaveLog(Context context) { showHistory(context, false); }

    private static void showHistory(final Context context, final boolean notifications) {
        final String title = notifications ? "后台消息存档" : "退群/移除记录";
        final TextView text = createStatusView(context, "正在读取…");
        text.setGravity(Gravity.START);
        text.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(context);
        scroll.addView(text);
        final AlertDialog dialog = Ui.showDialog(new AlertDialog.Builder(context).setTitle(title)
                .setView(scroll).setPositiveButton("复制全部", null)
                .setNeutralButton("清空", null).setNegativeButton("关闭", null));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(false);
        IO.execute(new Runnable() {
            @Override public void run() {
                try {
                    final File file = notifications ? NotifArchive.resolveArchiveFile()
                            : AccountPaths.resolveMessageFile(context, PKG, AccountPaths.currentUid, "leave_log.txt");
                    final String content = file != null && file.isFile() ? Config.read(file) : "";
                    String[] lines = content.split("\n");
                    final StringBuilder display = new StringBuilder();
                    int count = 0;
                    for (int index = lines.length - 1; index >= 0; index--) {
                        String line = lines[index].trim();
                        if (line.isEmpty()) continue;
                        count++;
                        String[] parts = line.split("\t", 3);
                        if (notifications && parts.length == 3) {
                            display.append(parts[0]).append("  ·  ").append(parts[1]).append("\n")
                                    .append(parts[2]).append("\n\n");
                        } else display.append(line.replace("\t", "  ·  ")).append("\n");
                    }
                    final int total = count;
                    MAIN.post(new Runnable() {
                        @Override public void run() {
                            if (!dialog.isShowing()) return;
                            if (total == 0) { text.setText("暂无记录"); return; }
                            dialog.setTitle(title + "（" + total + "）");
                            text.setText(display);
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(true);
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                                @Override public void onClick(View view) {
                                    try {
                                        android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                                                context.getSystemService(Context.CLIPBOARD_SERVICE);
                                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(title, content));
                                        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show();
                                    } catch (RuntimeException failure) {
                                        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show();
                                    }
                                }
                            });
                            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(new View.OnClickListener() {
                                @Override public void onClick(View view) {
                                    dialog.dismiss();
                                    confirmClear(context, title, file);
                                }
                            });
                        }
                    });
                } catch (Exception failure) {
                    MAIN.post(new Runnable() {
                        @Override public void run() { if (dialog.isShowing()) text.setText("读取失败，请重试"); }
                    });
                }
            }
        });
    }

    private static void confirmClear(final Context context, String label, final File file) {
        Ui.showDialog(new AlertDialog.Builder(context)
                .setTitle("清空" + label + "？")
                .setMessage("将删除当前账号的本地记录，此操作无法撤销。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        IO.execute(new Runnable() {
                            @Override public void run() {
                                File root = LocalDataStore.canonicalSafeRoot(context.getFilesDir());
                                final boolean cleared = LocalDataStore.isSafeFile(root, file) && file.delete();
                                MAIN.post(new Runnable() {
                                    @Override public void run() {
                                        Toast.makeText(context, cleared ? "已清空" : "清空失败，请重试",
                                                Toast.LENGTH_SHORT).show();
                                    }
                                });
                            }
                        });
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
}
