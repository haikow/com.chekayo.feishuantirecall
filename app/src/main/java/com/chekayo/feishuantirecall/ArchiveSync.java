package com.chekayo.feishuantirecall;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

/**
 * 同事档案副本同步：飞书进程归档写完后，把 profiles.json / resigned_all.json / employment_events.json
 * 优先经 ContentProvider FD 流式（gzip 压缩 + commitFile）推送到模块目录（规避 Binder 1MB 上限）；
 * 仅对 <= 200KB 的小文件保留 经鉴权的 putFile 兜底。
 */
public final class ArchiveSync {
    public static final String ACTION_PUSH = "com.chekayo.feishuantirecall.ARCHIVE_PUSH";
    /** 模块 → 飞书：请把档案/离职名单推过来（模块进程活着时才收得到 PUSH）。 */
    public static final String ACTION_PULL = "com.chekayo.feishuantirecall.ARCHIVE_PULL";
    public static final String ACTION_REFRESH = "com.chekayo.feishuantirecall.ARCHIVE_REFRESH";
    public static final String ACTION_OPEN_PROFILE = "com.chekayo.feishuantirecall.OPEN_PROFILE";

    private static final long MAX_ARCHIVE_BYTES = 16L * 1024L * 1024L;
    private static final int SMALL_FALLBACK_LIMIT = 200 * 1024;
    private static final int MAX_BROADCAST_RECV_BYTES = 256 * 1024;
    private static final int STREAM_BUF_SIZE = 32 * 1024;
    private static volatile String lastPushedHistoryFp = "";

    private ArchiveSync() { }

    public static void invalidateHistoryPushCache() {
        lastPushedHistoryFp = "";
    }

    public static void requestRefresh(Context ctx) {
        if (ctx == null) return;
        if (!Config.MODULE_PKG.equals(ctx.getPackageName())) {
            com.chekayo.larkresign.ResignTracker.requestRefresh("打开离职名单");
        } else {
            ArchiveScope selected = ArchiveRuntime.current(ctx);
            for (String pkg : Config.knownHostPackages()) {
                if (selected != null && !selected.source.equals(pkg)) continue;
                try {
                    Intent i = new Intent(ACTION_REFRESH);
                    i.setPackage(pkg);
                    ctx.sendBroadcast(i);
                } catch (Throwable ignored) { }
            }
        }
        requestPull(ctx);
    }

    /** 模块进程打开记录页时：请求飞书侧推送档案副本（需飞书在运行）。 */
    public static void requestPull(Context ctx) {
        try {
            Context c = ctx != null ? ctx.getApplicationContext() : Config.appContextForSync();
            if (c == null) return;
            ArchiveScope selected = ArchiveRuntime.current(ctx);
            for (String pkg : Config.knownHostPackages()) {
                if (selected != null && !selected.source.equals(pkg)) continue;
                try {
                    Intent i = new Intent(ACTION_PULL);
                    i.setPackage(pkg);
                    c.sendBroadcast(i);
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
    }

    /** 将飞书侧档案文件推送到模块副本目录。name 仅接受 *.json / *.txt。 */
    public static boolean pushToModule(String name) {
        try {
            if (name == null || !name.matches("[A-Za-z0-9_]+\\.(json|txt)")) return false;
            Context c = Config.appContextForSync();
            if (c == null) { Diag.w("档案同步: Application 未就绪 " + name); return false; }
            ArchiveScope scope = ArchiveRuntime.current(c);
            if (scope == null || !ArchiveRuntime.isCurrent(scope)) return false;
            File f = new File(scope.directory(c.getFilesDir()), name);
            if (f == null || !f.exists() || f.length() == 0) {
                Diag.once("档案当前范围尚无此类数据，等待采集后同步");
                return false;
            }
            long fileLen = f.length();
            if (fileLen > MAX_ARCHIVE_BYTES) {
                Diag.w("档案同步: 文件超过 16MB 上限，跳过 " + name + " bytes=" + fileLen);
                return false;
            }

            // 1) 主路径：FD 流式（gzip 压缩写入 staging 文件，再 commitFile 原子落盘），不走 Binder 字节数组
            if (pushViaProviderStream(c, f, scope, name)) {
                return true;
            }

            // 2) 回落路径：仅 <= 200KB 小文件尝试 putFile，避免 TransactionTooLargeException
            if (fileLen > SMALL_FALLBACK_LIMIT) {
                Diag.w("档案同步: Provider 流式通道不可用且文件超过 200KB，等待下次重试 " + name + " bytes=" + fileLen);
                return false;
            }
            byte[] data = Config.readBytes(f);
            if (data == null || data.length == 0 || data.length > SMALL_FALLBACK_LIMIT) {
                Diag.w("档案同步: 读取源文件失败或超限 " + name + " length=" + fileLen);
                return false;
            }
            try {
                if (!ArchiveRuntime.isCurrent(scope)) return false;
                Bundle extras = ArchiveRuntime.bundle(scope);
                extras.putByteArray("data", data);
                Bundle result = c.getContentResolver().call(ConfigProvider.URI, "putFile", name, extras);
                if (result != null && result.getBoolean("ok")) {
                    Diag.w("档案同步: putFile 已确认 " + name + " bytes=" + data.length + " scoped=" + true);
                    return true;
                }
            } catch (Throwable t) {
                android.util.Log.w("fucklark", "档案 Provider putFile 失败，等待重试", t);
            }
            Diag.once("档案同步未获确认，保留当前范围文件等待重试");
        } catch (Throwable error) { Diag.w("档案同步失败 " + name + " " + error.getClass().getSimpleName()); }
        return false;
    }

    private static boolean pushViaProviderStream(Context c, File src, ArchiveScope scope, String name) {
        try {
            String token = UUID.randomUUID().toString().replace("-", "");
            Uri stageUri = Uri.parse("content://" + ConfigProvider.AUTHORITY + "/archive_stage/" + token);
            OutputStream raw = c.getContentResolver().openOutputStream(stageUri, "w");
            if (raw == null) return false;
            long rawBytes = 0;
            try {
                GZIPOutputStream gz = new GZIPOutputStream(new BufferedOutputStream(raw));
                try {
                    InputStream in = new BufferedInputStream(new FileInputStream(src));
                    try {
                        byte[] buf = new byte[STREAM_BUF_SIZE];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            rawBytes += n;
                            if (rawBytes > MAX_ARCHIVE_BYTES) {
                                throw new java.io.IOException("archive grew beyond 16MB during stream");
                            }
                            gz.write(buf, 0, n);
                        }
                    } finally { in.close(); }
                } finally { gz.close(); }
            } finally {
                try { raw.close(); } catch (Throwable ignored) {}
            }
            if (rawBytes == 0) return false;
            if (!ArchiveRuntime.isCurrent(scope)) return false;
            Bundle extras = ArchiveRuntime.bundle(scope);
            extras.putString("token", token);
            extras.putBoolean("gzip", true);
            Bundle result = c.getContentResolver().call(ConfigProvider.URI, "commitFile", name, extras);
            if (result != null && result.getBoolean("ok")) {
                Diag.w("档案同步: FD流式已确认 " + name + " bytes=" + rawBytes + " scoped=" + true);
                return true;
            }
        } catch (Throwable t) {
            android.util.Log.w("fucklark", "档案 FD 流式推送失败 name=" + name, t);
        }
        return false;
    }

    private static boolean pushBytesViaProviderStream(Context c, byte[] payload, ArchiveScope scope, String name) {
        if (payload == null || payload.length == 0 || payload.length > MAX_ARCHIVE_BYTES) return false;
        try {
            String token = UUID.randomUUID().toString().replace("-", "");
            Uri stageUri = Uri.parse("content://" + ConfigProvider.AUTHORITY + "/archive_stage/" + token);
            OutputStream raw = c.getContentResolver().openOutputStream(stageUri, "w");
            if (raw == null) return false;
            try {
                GZIPOutputStream gz = new GZIPOutputStream(new BufferedOutputStream(raw));
                try {
                    gz.write(payload);
                } finally { gz.close(); }
            } finally {
                try { raw.close(); } catch (Throwable ignored) {}
            }
            if (!ArchiveRuntime.isCurrent(scope)) return false;
            Bundle extras = ArchiveRuntime.bundle(scope);
            extras.putString("token", token);
            extras.putBoolean("gzip", true);
            Bundle result = c.getContentResolver().call(ConfigProvider.URI, "commitFile", name, extras);
            if (result != null && result.getBoolean("ok")) {
                Diag.w("档案同步: 历史快照FD流式已确认 " + name + " bytes=" + payload.length);
                return true;
            }
        } catch (Throwable t) {
            android.util.Log.w("fucklark", "历史快照 FD 流式推送失败 name=" + name, t);
        }
        return false;
    }

    private static boolean pushBytesToModule(Context c, ArchiveScope scope, String name, byte[] payload) {
        if (payload == null || payload.length == 0 || payload.length > MAX_ARCHIVE_BYTES) return false;
        if (pushBytesViaProviderStream(c, payload, scope, name)) return true;
        if (payload.length > SMALL_FALLBACK_LIMIT) return false;
        try {
            if (!ArchiveRuntime.isCurrent(scope)) return false;
            Bundle extras = ArchiveRuntime.bundle(scope);
            extras.putByteArray("data", payload);
            Bundle result = c.getContentResolver().call(ConfigProvider.URI, "putFile", name, extras);
            return result != null && result.getBoolean("ok");
        } catch (Throwable t) {
            android.util.Log.w("fucklark", "历史快照 putFile 失败 name=" + name, t);
            return false;
        }
    }

    /** 将飞书本机全部历史/多账号聚合快照推送到模块 history_snapshot 目录（只读查看用，不污染当前范围）。 */
    public static boolean pushHistorySnapshot(boolean force) {
        try {
            Context c = Config.appContextForSync();
            if (c == null || Config.MODULE_PKG.equals(c.getPackageName())) return false;
            ArchiveScope scope = ArchiveRuntime.current(c);
            if (scope == null || !ArchiveRuntime.isCurrent(scope)) return false;
            File filesDir = c.getFilesDir();
            String fp = scope.key() + ":" + scope.revision + "|" + HistoricalArchiveScanner.hostRawFingerprint(filesDir);
            if (!force && fp.equals(lastPushedHistoryFp)) return true;
            HistoricalArchiveScanner.HostExport export = HistoricalArchiveScanner.exportForHostSync(filesDir, scope);
            boolean okRes = pushBytesToModule(c, scope, HistoricalArchiveScanner.SNAPSHOT_RESIGNED, export.resignedBytes);
            boolean okProf = pushBytesToModule(c, scope, HistoricalArchiveScanner.SNAPSHOT_PROFILES, export.profilesBytes);
            if (okRes && okProf) {
                lastPushedHistoryFp = fp;
                return true;
            }
        } catch (Throwable error) {
            Diag.w("历史档案快照同步失败 " + error.getClass().getSimpleName());
        }
        return false;
    }

    public static void pushProfiles() {
        pushToModule("profiles.json");
        pushHistorySnapshot(false);
    }

    public static void pushResigned() {
        pushToModule("resigned_all.json");
        pushHistorySnapshot(false);
    }

    /** 后台消息存档（文本日志），供桌面统计条数。 */
    public static void pushNotifArchive() { pushToModule("notif_archive.txt"); }

    /** 一次把当前范围的档案、离职名单、提醒事件及多账号历史快照推过去。 */
    public static boolean pushAll() {
        boolean profiles = pushToModule("profiles.json");
        boolean resigned = pushToModule("resigned_all.json");
        boolean events = pushToModule("employment_events.json");
        boolean organization = pushToModule("organization_tree.json");
        boolean history = pushHistorySnapshot(false);
        return profiles && resigned && events && organization && history;
    }

    /** 模块进程接收小文件档案推送并落盘（manifest 注册）。 */
    public static class Receiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            // 无法可靠校验发送 UID 的旧广播上传已停用；仅接受鉴权 Provider 提交。
        }
    }
}
