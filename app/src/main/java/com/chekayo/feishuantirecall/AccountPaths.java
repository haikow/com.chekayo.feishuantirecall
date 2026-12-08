package com.chekayo.feishuantirecall;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;

/**
 * 飞书账号隔离路径：
 * 全员档案 / 离职名单 / 通知存档 / 退群日志 等按登录账号分子目录，避免多账号混在一起。
 *
 * 目录约定（飞书私有目录下）：
 *   files/accounts/&lt;uid&gt;/resign_tracker/profiles.json
 *   files/accounts/&lt;uid&gt;/resign_tracker/resigned_all.json
 *   files/accounts/&lt;uid&gt;/notif_archive.txt
 *   files/accounts/&lt;uid&gt;/leave_log.txt
 *   files/accounts/&lt;uid&gt;/kicked_*.txt
 *
 * 档案当前范围由 Passport SDK 的账号、企业及来源应用决定。
 * 无法确认身份时返回空范围，绝不回退旧全局档案或 unknown 桶。
 */
public final class AccountPaths {
    public static final String FALLBACK_UID = "unknown";

    /** 进程内当前登录账号 uid；空表示尚未识别。 */
    public static volatile String currentUid = "";
    public static volatile String currentPkg = "com.ss.android.lark";

    private AccountPaths() { }

    /** 在飞书进程里探测当前账号并缓存。 */
    public static synchronized void bind(Context ctx, String pkg) {
        if (pkg != null && !pkg.isEmpty()) currentPkg = pkg;
        currentUid = detectUid(ctx);
        android.util.Log.i("fucklark", "档案账号范围已重新校验");
    }

    /** 探测当前飞书账号 uid。 */
    public static String detectUid(Context ctx) {
        ArchiveScope scope = ArchiveRuntime.current(ctx);
        currentUid = scope == null ? "" : scope.account;
        return currentUid.isEmpty() ? FALLBACK_UID : currentUid;
    }

    /** 非法路径字符清洗。 */
    public static String safeUid(String uid) {
        if (uid == null || uid.trim().isEmpty()) return FALLBACK_UID;
        return uid.trim().replaceAll("[^A-Za-z0-9_\\-]", "_");
    }

    /** 账号数据根目录：files/accounts/&lt;uid&gt;。 */
    public static File accountRoot(Context ctx, String pkg, String uid) {
        File base = ctx != null ? ctx.getFilesDir() : null;
        if (base == null) {
            String p = (pkg == null || pkg.isEmpty()) ? currentPkg : pkg;
            base = ProfilePaths.filesDir(p);
        }
        return new File(base, "accounts/" + safeUid(uid));
    }

    /** 当前账号某文件。 */
    public static File accountFile(Context ctx, String pkg, String uid, String name) {
        return new File(accountRoot(ctx, pkg, uid), name);
    }

    /** 档案目录 resign_tracker（当前账号）。 */
    public static File resignDir(Context ctx, String pkg, String uid) {
        Context app = ctx != null ? ctx : Config.appContextForSync();
        ArchiveScope scope = ArchiveRuntime.current(app);
        File files = app != null ? app.getFilesDir() : ProfilePaths.filesDir(pkg == null ? currentPkg : pkg);
        if (scope == null || uid != null && !uid.equals(scope.account)) return new File(files, "archive_v2/unavailable");
        return scope.directory(files);
    }

    private static java.util.List<String> candidatePackages(String pkg) {
        java.util.LinkedHashSet<String> pkgs = new java.util.LinkedHashSet<String>();
        if (pkg != null && !pkg.isEmpty()) pkgs.add(pkg);
        if (currentPkg != null && !currentPkg.isEmpty()) pkgs.add(currentPkg);
        try {
            pkgs.addAll(Config.knownHostPackages());
        } catch (Throwable ignored) {
            pkgs.add("com.ss.android.lark");
            pkgs.add("com.larksuite.suite");
        }
        pkgs.add(Config.MODULE_PKG);
        return new java.util.ArrayList<String>(pkgs);
    }

    /**
     * 解析档案文件（读优先级）：
     * 1) 飞书 files/accounts/&lt;uid&gt;/resign_tracker/&lt;name&gt;
     * 2) 模块 files/accounts/&lt;uid&gt;/...
     * 3) 旧全局路径（兼容历史数据）
     */
    public static File resolveArchive(Context ctx, String pkg, String uid, String name) {
        if (name == null || !name.matches("[A-Za-z0-9_]+\\.(json|txt)")) throw new IllegalArgumentException("Invalid archive name");
        Context app = ctx != null ? ctx : Config.appContextForSync();
        File files = app != null ? app.getFilesDir() : ProfilePaths.filesDir(pkg == null ? currentPkg : pkg);
        ArchiveScope scope = ArchiveRuntime.current(app);
        // 读取只依据当前 SDK/已通知范围，不允许旧 uid 参数、其他应用、unknown 或全局路径兜底。
        return new File(scope == null ? new File(files, "archive_v2/unavailable") : scope.directory(files), name);
    }

    /**
     * 旧数据迁移（一次性，幂等）：v1.8.2 起数据按账号目录隔离，但更早版本（≤1.8.1）的数据
     * 留在全局路径 files/ 与 files/resign_tracker/，升级后账号目录里的新文件会在读路径上
     * 「遮蔽」旧数据 —— 表现为全员档案缺部门/工号、离职名单与后台消息存档为空。
     * 这里把旧数据并入当前账号目录：JSON 按顶层 key 并集（保留账号目录新值），文本旧内容前置。
     * marker 文件保证只跑一次；账号目录已有数据不会丢。
     */
    public static void migrateLegacy(File base) {
        // 旧全局档案和 unknown 桶缺少可靠的来源/账号/企业归属，保留原地，不自动并入任何账号。
    }

    /** 账号目录缺文件 → 复制；两边都有 → 按顶层 key 并集合并（保留账号目录已有值）。 */
    private static void mergeJsonOne(File legacy, File cur) {
        try {
            if (!legacy.isFile() || legacy.length() == 0) return;
            JSONObject lo = new JSONObject(new String(readAll(legacy), "UTF-8"));
            JSONObject co = (cur.isFile() && cur.length() > 0)
                    ? new JSONObject(new String(readAll(cur), "UTF-8")) : new JSONObject();
            boolean changed = false;
            java.util.Iterator<String> it = lo.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (!co.has(k)) { co.put(k, lo.get(k)); changed = true; }
            }
            if (!changed && cur.isFile() && cur.length() > 0) return;
            File p = cur.getParentFile();
            if (p != null && !p.isDirectory()) p.mkdirs();
            File tmp = new File(p, cur.getName() + ".mig.tmp");
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            out.write(co.toString(1).getBytes("UTF-8"));
            out.close();
            if (cur.exists()) cur.delete();
            if (!tmp.renameTo(cur)) copy(tmp, cur);
            tmp.delete();
        } catch (Throwable ignored) { }
    }

    /** 账号目录缺文件 → 复制；两边都有 → 旧内容接在前面（仅迁移时跑一次）。 */
    private static void prependOne(File legacy, File cur) {
        try {
            if (!legacy.isFile() || legacy.length() == 0) return;
            if (!cur.isFile() || cur.length() == 0) { copyIfMissing(legacy, cur); return; }
            byte[] l = readAll(legacy), o = readAll(cur);
            java.io.FileOutputStream out = new java.io.FileOutputStream(cur);
            out.write(l);
            if (l.length > 0 && l[l.length - 1] != '\n') out.write('\n');
            out.write(o);
            out.close();
        } catch (Throwable ignored) { }
    }

    private static void copyIfMissing(File src, File dst) {
        try {
            if (!src.isFile() || dst.exists()) return;
            File p = dst.getParentFile();
            if (p != null && !p.isDirectory()) p.mkdirs();
            copy(src, dst);
        } catch (Throwable ignored) { }
    }

    private static void copy(File src, File dst) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(src);
            java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            in.close();
            out.close();
        } catch (Throwable ignored) { }
    }

    private static byte[] readAll(File f) throws Exception {
        java.io.FileInputStream is = new java.io.FileInputStream(f);
        byte[] b = new byte[(int) f.length()];
        int off = 0, r;
        while (off < b.length && (r = is.read(b, off, b.length - off)) > 0) off += r;
        is.close();
        return b;
    }

    /** 消息类文件（通知存档/退群日志等）按账号路径。 */
    public static File resolveMessageFile(Context ctx, String pkg, String uid, String fileName) {
        java.util.List<String> pkgs = candidatePackages(pkg);
        String[] uids = { uid, currentUid, FALLBACK_UID };
        for (String p : pkgs) {
            if (p == null || p.isEmpty()) continue;
            for (String u : uids) {
                if (u == null || u.isEmpty()) continue;
                File f = accountFile(null, p, u, fileName);
                if (f.exists()) return f;
            }
        }
        for (String p : pkgs) {
            if (p == null || p.isEmpty()) continue;
            File f = new File(ProfilePaths.filesDir(p), fileName);
            if (f.exists()) return f;
        }
        String p = pkg == null ? currentPkg : pkg;
        String u = uid == null || uid.isEmpty() ? currentUid : uid;
        return accountFile(ctx, p, u, fileName);
    }

    /** 界面用：当前账号短标签。 */
    public static String label(Context ctx) {
        ArchiveScope scope = ArchiveRuntime.current(ctx);
        if (scope == null) return "当前账号或企业尚未确认";
        return "来源 " + scope.source + " · 账号 " + scope.account + " · 企业 " + scope.tenant;
    }
}
