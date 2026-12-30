package com.chekayo.feishuantirecall;

import static com.chekayo.feishuantirecall.DataViews.*;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.widget.Toast;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;

final class UpdateChecker {
    private UpdateChecker() { }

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
}
