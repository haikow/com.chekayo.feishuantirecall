package com.chekayo.feishuantirecall;

import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.File;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

final class DataViews {
    private DataViews() { }

    static final long SEARCH_DEBOUNCE_MS = 200L;
    static final Handler MAIN = new Handler(Looper.getMainLooper());
    static final ExecutorService IO = Executors.newFixedThreadPool(2, new ThreadFactory() {
        private int seq = 0;
        @Override public synchronized Thread newThread(Runnable r) {
            Thread t = new Thread(r, "FeishuKit-io-" + (++seq));
            t.setDaemon(true);
            return t;
        }
    });

    /** 目标飞书包名（飞书进程由入口锁定）。 */
    static volatile String PKG = "com.ss.android.lark";

    static int dialogListHeight(Context ctx) {
        int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        int target = (int) (screenH * 0.55f);
        int min = Ui.dp(ctx, 300);
        int max = Ui.dp(ctx, 520);
        if (target < min) target = min;
        if (target > max) target = max;
        return target;
    }

    static EditText createSearchInput(Context ctx, String hint) {
        EditText search = new EditText(ctx);
        search.setHint(hint);
        search.setTextSize(14);
        search.setSingleLine(true);
        search.setTextColor(Ui.titleColor(ctx));
        search.setHintTextColor(Ui.muteColor(ctx));
        search.setPadding(Ui.dp(ctx, 10), Ui.dp(ctx, 8), Ui.dp(ctx, 10), Ui.dp(ctx, 8));
        return search;
    }

    static TextView createStatusView(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTextColor(Ui.subColor(ctx));
        tv.setGravity(Gravity.CENTER);
        int p = Ui.dp(ctx, 20);
        tv.setPadding(p, p, p, p);
        return tv;
    }

    static ListView createDialogListView(Context ctx, boolean withDivider) {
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

    static String firstNonEmptyField(JSONObject a, JSONObject b, String key) {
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

    static long normalizeEpochSec(long t) {
        return t > 100000000000L ? t / 1000L : t;
    }

    static String fmtDate(long sec) {
        if (sec <= 0 || sec > Long.MAX_VALUE / 1000L) return "?";
        try {
            return new java.text.SimpleDateFormat(MessageTimeFormat.DEFAULT, Locale.US)
                    .format(new java.util.Date(sec * 1000L));
        } catch (Throwable t) { return "?"; }
    }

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

    static String moduleVersion() { return ModuleBuild.VERSION; }
    static int moduleVersionCode() { return ModuleBuild.VERSION_CODE; }
}
