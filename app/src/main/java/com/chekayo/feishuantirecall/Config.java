package com.chekayo.feishuantirecall;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.json.JSONObject;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/**
 * FeishuKit 统一配置：进程内共享开关（设置面板与各 hook 同在飞书进程，直接读写内存 flag + 持久化 JSON）。
 * 改开关即时生效，无需重装/重启。用固定路径, 三处(AntiRecall/ResignTracker/设置面板)都能直接调。
 *
 * 存储布局（双副本，同一 schema）：
 *   - 模块进程：  /data/data/com.chekayo.feishuantirecall/files/fucklark_cfg.json
 *   - 飞书进程：  /data/data/&lt;lark&gt;/files/fucklark_cfg.json
 *
 * 同步协议（防死循环/掉帧）：
 * 1. 仅用户改动（set/setStr/setDismissed）才 broadcast；
 * 2. 接收端只 apply，绝不回推（回推曾导致广播风暴）；
 * 3. apply 保留对端 updatedAt，不抬到 now（否则双方永远"我更新"）；
 * 4. 不向本包名广播；
 * 5. 飞书经 ContentProvider 合并单项改动，并定期拉取模块权威配置；
 * 6. 连续广播合并发送最新快照，不丢弃最后一次改动。
 */
public class Config {
    public static final String ACTION_SYNC = "com.chekayo.feishuantirecall.CONFIG_SYNC";
    private static volatile Context appContext;
    private static volatile long updatedAt;
    public static volatile boolean antirecall = true;   // 防撤回
    public static volatile boolean resign = true;       // 离职统计
    public static volatile boolean antiread = false;    // 防对方已读 (清空 UPDATE_MESSAGES_ME_READ 的 message_ids/fold_ids)
    public static volatile boolean diaglog = false;     // 诊断日志 (关=完全不写文件)
    public static volatile boolean keepkicked = false;  // 保留被踢群聊天记录
    public static volatile boolean leavenotify = false; // 退群/被移除提醒 (Toast + 记录)
    public static volatile boolean notifarchive = false; // 后台消息存档 (hook 通知抓正文, 救后台被撤回的消息)
    public static volatile boolean dewatermark = false; // 去除聊天水印 (hook View.setForeground 丢弃 watermark 前景)
    public static volatile boolean downloadunlock = false; // 解除文件/图片下载限制 (加密聊天禁另存 -> 强制放行)
    public static volatile boolean restrictunlock = false; // 解除保密模式复制/转发限制 (RestrictedMode 门禁拦截器 -> 全放行)
    public static volatile boolean pubdownload = false;    // 下载的文件同时另存到系统「下载」(MediaStore, 符合安卓规范)
    public static volatile boolean screenshotnoaudit = false; // 截图不上报 (no-op 截图审计检测器 ActivityObserver.onActivityResumed)
    public static volatile boolean forcescreenshot = false;   // 强制截图 (剥离 FLAG_SECURE / SurfaceView.setSecure, 仅飞书进程内)
    public static volatile boolean noauditall = false;        // 全审计无痕总闸 (no-op AuditEventStorage.writeData(Event), 一处掐全部上报)
    public static volatile String pubdownloadSubdir = "Lark";  // 公共下载子目录名 (空=直接 Download/; 默认 Download/Lark)
    public static volatile boolean updatebanner = true;  // 主页顶部更新横幅(有新版时提示)
    public static volatile int dismissedUpc = 0;         // 已忽略的更新 versionCode(× 关闭后记住, 不再唠叨)
    public static volatile boolean blockaipeek = true;   // 屏蔽 AI 总结「消息速览」浮层（整条）
    public static volatile boolean blockrelatedknowledge = true;  // 屏蔽消息中的「相关知识」AI推荐卡片
    public static volatile boolean messageTimeAlways = false;
    public static volatile boolean messageTimeFormatting = false;
    public static volatile String messageTimePattern = MessageTimeFormat.DEFAULT;
    // ── 防撤回展示选项 ──
    public static final int RECALL_MODE_HINT = 0;
    public static final int RECALL_MODE_COLOR = 1;
    public static volatile int recallDisplayMode = RECALL_MODE_COLOR;
    public static volatile boolean showRecallHint = true;      // 是否显示保留原消息的撤回提示或颜色标识
    public static final String DEFAULT_RECALL_BORDER_COLOR = "#E5484D";
    public static volatile String recallBorderColor = DEFAULT_RECALL_BORDER_COLOR;
    public static volatile String recallHintText = "撤回了一条消息"; // 可自定义提示文案（可用 {name} 代表发送人）

    // 由 AntiRecall.startNative / LauncherActivity / SettingsPanel 调 setFilesDir 初始化(按当前目标包, 国内/国际版自适应)。
    static volatile File cfgFile;
    private static final android.os.Handler MAIN = createMainHandler();
    private static boolean broadcastPending;
    private static boolean polling;
    private static JSONObject pendingEdits;
    private static volatile String syncError = "";
    static final String MODULE_PKG = "com.chekayo.feishuantirecall";
    private static final Pattern PKG_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");
    private static final int MAX_KNOWN_HOSTS = 32;
    private static final Set<String> KNOWN_HOSTS = new LinkedHashSet<String>();
    private static File knownHostsLoadedFrom;

    private static final String[] KNOWN_KEYS = {
            "schema", "antirecall", "resign", "antiread", "diaglog", "keepkicked",
            "leavenotify", "notifarchive", "dewatermark", "downloadunlock", "restrictunlock",
            "pubdownload", "screenshotnoaudit", "forcescreenshot", "noauditall",
            "pubdownloadSubdir", "updatebanner", "dismissedUpc", "showRecallHint",
            "recallDisplayMode", "recallBorderColor", "recallHintText",
            "blockaipeek", "blockrelatedknowledge", "messageTimeAlways",
            "messageTimeFormatting", "messageTimePattern"
    };

    private static android.os.Handler createMainHandler() {
        try { return new android.os.Handler(android.os.Looper.getMainLooper()); }
        catch (Throwable ignored) { return null; }
    }

    private static JSONObject pendingEditsObj() {
        if (pendingEdits == null) pendingEdits = new JSONObject();
        return pendingEdits;
    }

    /** 保存应用级 Context，用于向飞书进程发送配置同步广播。 */
    public static void setContext(Context c) { if (c != null) appContext = c.getApplicationContext(); }

    /** 供 ArchiveSync 等取 Context（可能尚未 setContext，则回落 ActivityThread.currentApplication）。 */
    static Context appContextForSync() {
        Context c = appContext;
        if (c != null) return c;
        try {
            Object app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                setContext((Context) app);
                return appContext;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 返回已知飞书宿主包名列表：始终包含国内版、国际版及已注册的白标宿主。 */
    static synchronized List<String> knownHostPackages() {
        loadKnownHostsLocked();
        LinkedHashSet<String> hosts = new LinkedHashSet<String>();
        hosts.add("com.ss.android.lark");
        hosts.add("com.larksuite.suite");
        hosts.addAll(KNOWN_HOSTS);
        Context c = appContext;
        if (c != null) {
            String self = c.getPackageName();
            if (isValidHostPackage(self)) hosts.add(self);
        }
        return new ArrayList<String>(hosts);
    }

    /** 校验并持久化新发现的白标飞书宿主包名到模块 filesDir/known_hosts.txt。 */
    static synchronized void registerHostPackage(String pkg) {
        if (!isValidHostPackage(pkg)) return;
        if ("com.ss.android.lark".equals(pkg) || "com.larksuite.suite".equals(pkg)) return;
        loadKnownHostsLocked();
        if (KNOWN_HOSTS.contains(pkg) || KNOWN_HOSTS.size() >= MAX_KNOWN_HOSTS) return;
        KNOWN_HOSTS.add(pkg);
        File f = knownHostsFile();
        if (f == null) return;
        try {
            File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            StringBuilder sb = new StringBuilder();
            for (String host : KNOWN_HOSTS) sb.append(host).append('\n');
            write(f, sb.toString());
        } catch (Throwable ignored) {}
    }

    private static boolean isValidHostPackage(String pkg) {
        return pkg != null && pkg.length() <= 128 && !MODULE_PKG.equals(pkg)
                && PKG_PATTERN.matcher(pkg).matches();
    }

    private static File knownHostsFile() {
        Context c = appContext;
        if (c != null && MODULE_PKG.equals(c.getPackageName())) {
            return new File(c.getFilesDir(), "known_hosts.txt");
        }
        if (c == null && cfgFile != null && cfgFile.getParentFile() != null) {
            return new File(cfgFile.getParentFile(), "known_hosts.txt");
        }
        try {
            return new File(ProfilePaths.filesDir(MODULE_PKG), "known_hosts.txt");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void loadKnownHostsLocked() {
        File f = knownHostsFile();
        if (f == null) return;
        if (f.equals(knownHostsLoadedFrom)) return;
        knownHostsLoadedFrom = f;
        if (!f.isFile()) return;
        try {
            String content = read(f);
            for (String line : content.split("\\r?\\n")) {
                String pkg = line.trim();
                if (isValidHostPackage(pkg) && !"com.ss.android.lark".equals(pkg)
                        && !"com.larksuite.suite".equals(pkg) && KNOWN_HOSTS.size() < MAX_KNOWN_HOSTS) {
                    KNOWN_HOSTS.add(pkg);
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 读文件全部字节；失败返回 null。 */
    static byte[] readBytes(File f) {
        try {
            FileInputStream is = new FileInputStream(f);
            try {
                byte[] b = new byte[(int) f.length()];
                int off = 0, r;
                while (off < b.length && (r = is.read(b, off, b.length - off)) > 0) off += r;
                if (off < b.length) {
                    byte[] exact = new byte[off];
                    System.arraycopy(b, 0, exact, 0, off);
                    return exact;
                }
                return b;
            } finally { is.close(); }
        } catch (Throwable t) { return null; }
    }

    /** 生成完整配置快照，供导出、剪贴板复制和跨进程同步使用。 */
    public static synchronized String snapshot() {
        try {
            JSONObject o = new JSONObject();
            o.put("schema", 1);
            o.put("updatedAt", updatedAt);
            o.put("antirecall", antirecall); o.put("resign", resign); o.put("antiread", antiread);
            o.put("diaglog", diaglog); o.put("keepkicked", keepkicked); o.put("leavenotify", leavenotify);
            o.put("notifarchive", notifarchive); o.put("dewatermark", dewatermark);
            o.put("downloadunlock", downloadunlock); o.put("restrictunlock", restrictunlock); o.put("pubdownload", pubdownload);
            o.put("screenshotnoaudit", screenshotnoaudit); o.put("forcescreenshot", forcescreenshot); o.put("noauditall", noauditall);
            o.put("pubdownloadSubdir", pubdownloadSubdir); o.put("updatebanner", updatebanner); o.put("dismissedUpc", dismissedUpc);
            o.put("showRecallHint", showRecallHint);
            o.put("recallDisplayMode", recallDisplayMode);
            o.put("recallBorderColor", recallBorderColor);
            o.put("recallHintText", recallHintText);
            o.put("blockaipeek", blockaipeek);
            o.put("blockrelatedknowledge", blockrelatedknowledge);
            o.put("messageTimeAlways", messageTimeAlways);
            o.put("messageTimeFormatting", messageTimeFormatting);
            o.put("messageTimePattern", messageTimePattern);
            return o.toString();
        } catch (Throwable t) { return "{}"; }
    }

    private static boolean hasKnownConfigKey(JSONObject o) {
        for (String key : KNOWN_KEYS) {
            if (o.has(key)) return true;
        }
        return false;
    }

    private static void applyFields(JSONObject o) {
        antirecall = o.optBoolean("antirecall", true);
        resign = o.optBoolean("resign", true);
        antiread = o.optBoolean("antiread", false);
        diaglog = o.optBoolean("diaglog", false);
        keepkicked = o.optBoolean("keepkicked", false);
        leavenotify = o.optBoolean("leavenotify", false);
        notifarchive = o.optBoolean("notifarchive", false);
        dewatermark = o.optBoolean("dewatermark", false);
        downloadunlock = o.optBoolean("downloadunlock", false);
        restrictunlock = o.optBoolean("restrictunlock", false);
        pubdownload = o.optBoolean("pubdownload", false);
        screenshotnoaudit = o.optBoolean("screenshotnoaudit", false);
        forcescreenshot = o.optBoolean("forcescreenshot", false);
        noauditall = o.optBoolean("noauditall", false);
        pubdownloadSubdir = sanitizeSubdir(o.optString("pubdownloadSubdir", "Lark"));
        updatebanner = o.optBoolean("updatebanner", true);
        dismissedUpc = o.optInt("dismissedUpc", 0);
        showRecallHint = o.optBoolean("showRecallHint", true);
        recallDisplayMode = sanitizeRecallDisplayMode(o.optInt("recallDisplayMode", RECALL_MODE_COLOR));
        recallBorderColor = sanitizeRecallBorderColor(o.optString("recallBorderColor", DEFAULT_RECALL_BORDER_COLOR));
        recallHintText = sanitizeRecallHint(o.optString("recallHintText", "撤回了一条消息"));
        blockaipeek = o.optBoolean("blockaipeek", true);
        blockrelatedknowledge = o.optBoolean("blockrelatedknowledge", true);
        messageTimeAlways = o.optBoolean("messageTimeAlways", false);
        messageTimeFormatting = o.optBoolean("messageTimeFormatting", false);
        messageTimePattern = sanitizeTimePattern(o.optString("messageTimePattern", MessageTimeFormat.DEFAULT));
    }

    /**
     * 校验并应用配置快照。保留对端 updatedAt，不抬到 now。
     * @return true=已写入本地（incoming 更新或首次）；false=本地更新或解析失败，未覆盖。
     */
    public static synchronized boolean applySnapshot(String s) {
        try {
            if (s == null || s.isEmpty()) return false;
            JSONObject o = new JSONObject(s);
            if (o.length() == 0) return false;
            long incoming = o.optLong("updatedAt", 0);
            // 本地更新 → 不覆盖（接收端禁止回推，否则广播风暴）
            if (incoming > 0 && incoming < updatedAt) return false;
            if (incoming > 0) updatedAt = incoming;
            applyFields(o);
            save();
            notifyHooks();
            return true;
        } catch (Throwable t) { return false; }
    }

    /**
     * 导入剪贴板或用户显式导入的 JSON 快照：抬高 updatedAt，保存并跨进程推送，避免被轮询覆盖。
     * @return true=导入成功；false=输入为空、非法 JSON 或不含有效配置项。
     */
    public static synchronized boolean applyImportedSnapshot(String json) {
        try {
            if (json == null || json.trim().isEmpty()) return false;
            JSONObject o = new JSONObject(json.trim());
            if (o.length() == 0 || !hasKnownConfigKey(o)) return false;
            long incoming = o.optLong("updatedAt", 0);
            updatedAt = Math.max(System.currentTimeMillis(), Math.max(updatedAt, incoming) + 1);
            applyFields(o);
            clearPendingEdits();
            save();
            notifyHooks();
            pushRestoredConfig(appContext);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 备份恢复后抬高修订并同步到模块/宿主进程，防止轮询用旧配置覆盖恢复结果。 */
    static synchronized void syncAfterRestore(Context c) {
        if (c != null) setContext(c);
        updatedAt = Math.max(System.currentTimeMillis(), updatedAt + 1);
        clearPendingEdits();
        save();
        notifyHooks();
        pushRestoredConfig(c != null ? c : appContext);
    }

    /** Provider 侧接收宿主强制恢复推送（忽略旧时间戳并抬高权威修订）。 */
    static synchronized boolean applyAuthorityRestore(String json) {
        try {
            if (json == null || json.trim().isEmpty()) return false;
            JSONObject o = new JSONObject(json.trim());
            if (o.length() == 0 || !hasKnownConfigKey(o)) return false;
            long incoming = o.optLong("updatedAt", 0);
            updatedAt = Math.max(System.currentTimeMillis(), Math.max(updatedAt, incoming) + 1);
            applyFields(o);
            save();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void pushRestoredConfig(Context c) {
        if (c == null || MODULE_PKG.equals(c.getPackageName())) {
            broadcast();
            return;
        }
        String snap = snapshot();
        try {
            Bundle extras = new Bundle();
            extras.putString("json", snap);
            extras.putBoolean("force", true);
            Bundle res = c.getContentResolver().call(ConfigProvider.URI, "put", null, extras);
            if (res != null && res.getString("json") != null) {
                acceptAuthority(res.getString("json"));
                clearPendingEdits();
                return;
            }
        } catch (Throwable t) {
            android.util.Log.w("fucklark", "恢复配置推送 Provider 失败，回落待同步队列与广播", t);
        }
        // Provider 暂不可达时：把恢复后的全部字段放入待同步补丁，待重连时优先合并，不被旧权威覆盖。
        try {
            JSONObject o = new JSONObject(snap);
            JSONObject pending = pendingEditsObj();
            Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if ("schema".equals(k) || "updatedAt".equals(k)) continue;
                pending.put(k, o.get(k));
            }
            persistPendingEdits();
        } catch (Throwable ignored) {}
        broadcast();
    }

    /** 本地 updatedAt（供同步协议判断谁更新）。 */
    public static synchronized long updatedAt() { return updatedAt; }

    public static void setFilesDir(File filesDir) {
        if (filesDir == null) return;
        cfgFile = new File(filesDir, "fucklark_cfg.json");
    }

    // profiles.json 由 ProfileCapture(扒UI) 与 ProfileBulk(批量解blob) 两处读改写, 共用此锁互斥, 防并发写坏
    public static final Object PROFILES_LOCK = new Object();

    public static synchronized void load() {
        try {
            if (cfgFile != null && cfgFile.exists()) {
                JSONObject o = new JSONObject(read(cfgFile));
                updatedAt = o.optLong("updatedAt", 0);
                // 旧版文件无 updatedAt：用文件 mtime 兜底，避免被模块侧"更新时间戳"误杀
                if (updatedAt <= 0) {
                    long m = cfgFile.lastModified();
                    if (m > 0) updatedAt = m;
                }
                applyFields(o);
                notifyHooks();
            } else {
                // 首次无本地文件：不立刻 save（多进程会互相覆盖成默认值）。由 sync 对齐后再落盘。
            }
        } catch (Throwable ignored) {}
    }

    /** 修改单个布尔配置并立即持久化、广播同步。值未变则不写不广播。 */
    public static synchronized void set(String key, boolean v) {
        prepareEdit();
        boolean changed = false;
        if ("antirecall".equals(key)) { changed = antirecall != v; antirecall = v; }
        else if ("resign".equals(key)) { changed = resign != v; resign = v; }
        else if ("antiread".equals(key)) { changed = antiread != v; antiread = v; }
        else if ("diaglog".equals(key)) { changed = diaglog != v; diaglog = v; }
        else if ("keepkicked".equals(key)) { changed = keepkicked != v; keepkicked = v; }
        else if ("leavenotify".equals(key)) { changed = leavenotify != v; leavenotify = v; }
        else if ("notifarchive".equals(key)) { changed = notifarchive != v; notifarchive = v; }
        else if ("dewatermark".equals(key)) { changed = dewatermark != v; dewatermark = v; }
        else if ("downloadunlock".equals(key)) { changed = downloadunlock != v; downloadunlock = v; }
        else if ("restrictunlock".equals(key)) { changed = restrictunlock != v; restrictunlock = v; }
        else if ("pubdownload".equals(key)) { changed = pubdownload != v; pubdownload = v; }
        else if ("screenshotnoaudit".equals(key)) { changed = screenshotnoaudit != v; screenshotnoaudit = v; }
        else if ("forcescreenshot".equals(key)) { changed = forcescreenshot != v; forcescreenshot = v; }
        else if ("noauditall".equals(key)) { changed = noauditall != v; noauditall = v; }
        else if ("updatebanner".equals(key)) { changed = updatebanner != v; updatebanner = v; }
        else if ("showRecallHint".equals(key)) { changed = showRecallHint != v; showRecallHint = v; }
        else if ("blockaipeek".equals(key)) { changed = blockaipeek != v; blockaipeek = v; }
        else if ("blockrelatedknowledge".equals(key)) { changed = blockrelatedknowledge != v; blockrelatedknowledge = v; }
        else if ("messageTimeFormatting".equals(key)) { changed = messageTimeFormatting != v; messageTimeFormatting = v; }
        else if ("messageTimeAlways".equals(key)) { changed = messageTimeAlways != v; messageTimeAlways = v; }
        if (!changed) return;
        commitEdit(key, Boolean.valueOf(v));
    }

    public static synchronized void setDismissed(int vc) {
        prepareEdit();
        if (dismissedUpc == vc) return;
        dismissedUpc = vc;
        commitEdit("dismissedUpc", Integer.valueOf(vc));
    }

    /** 更新两种撤回呈现模式，并复用现有配置 patch/广播同步协议。 */
    public static synchronized void setRecallDisplayMode(int mode) {
        prepareEdit();
        int next = sanitizeRecallDisplayMode(mode);
        if (recallDisplayMode == next) return;
        recallDisplayMode = next;
        commitEdit("recallDisplayMode", Integer.valueOf(next));
    }

    static int sanitizeRecallDisplayMode(int mode) {
        return mode == RECALL_MODE_HINT ? RECALL_MODE_HINT : RECALL_MODE_COLOR;
    }

    // 字符串配置。子目录名与提示文案做基本清洗。
    public static synchronized void setStr(String key, String v) {
        prepareEdit();
        if ("pubdownloadSubdir".equals(key)) {
            String nv = sanitizeSubdir(v);
            if (nv.equals(pubdownloadSubdir)) return;
            pubdownloadSubdir = nv;
        } else if ("recallHintText".equals(key)) {
            String nv = sanitizeRecallHint(v);
            if (nv.equals(recallHintText)) return;
            recallHintText = nv;
        } else if ("messageTimePattern".equals(key)) {
            String nv = sanitizeTimePattern(v);
            if (nv.equals(messageTimePattern)) return;
            messageTimePattern = nv;
        } else if ("recallBorderColor".equals(key)) {
            String nv = sanitizeRecallBorderColor(v);
            if (nv.equals(recallBorderColor)) return;
            recallBorderColor = nv;
        } else {
            return;
        }
        commitEdit(key, "pubdownloadSubdir".equals(key) ? pubdownloadSubdir
                : "messageTimePattern".equals(key) ? messageTimePattern
                : "recallBorderColor".equals(key) ? recallBorderColor : recallHintText);
    }

    static String sanitizeRecallBorderColor(String value) {
        if (value == null || !value.matches("#[0-9a-fA-F]{6}")) return DEFAULT_RECALL_BORDER_COLOR;
        return value.toUpperCase(java.util.Locale.US);
    }

    static String sanitizeTimePattern(String value) {
        return MessageTimeFormat.valid(value) ? value.trim() : MessageTimeFormat.DEFAULT;
    }

    /** 撤回提示文案清洗：去空白，默认「撤回了一条消息」；保留 {name}/{sender} 占位。 */
    static String sanitizeRecallHint(String s) {
        if (s == null) return "撤回了一条消息";
        s = s.trim().replace('\n', ' ').replace('\r', ' ');
        if (s.isEmpty()) return "撤回了一条消息";
        if (s.length() > 40) s = s.substring(0, 40);
        return s;
    }

    /** 合并连续改动后发送最新快照，最后一次改动一定送出。 */
    public static synchronized void broadcast() {
        if (MAIN == null || broadcastPending) return;
        broadcastPending = true;
        MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                synchronized (Config.class) { broadcastPending = false; }
                Context c = appContext;
                if (c == null) return;
                String json = snapshot();
                String self = c.getPackageName();
                for (String pkg : knownHostPackages()) {
                    if (!pkg.equals(self)) sendTo(c, pkg, json);
                }
                if (!MODULE_PKG.equals(self)) sendTo(c, MODULE_PKG, json);
            }
        }, 100);
    }

    private static void sendTo(Context c, String pkg, String json) {
        try {
            Intent i = new Intent(ACTION_SYNC);
            i.setPackage(pkg);
            i.putExtra("json", json);
            c.sendBroadcast(i);
        } catch (Throwable ignored) {}
    }

    /**
     * 同步接收回调：应用对端快照。只 apply，不回推（回推曾导致模块卡顿/掉帧）。
     * @return true=内存/磁盘已刷新。
     */
    public static boolean onSyncReceive(String json) {
        return applySnapshot(json);
    }

    /** 打开面板时：读本地 + 与模块权威源对齐。不在此 broadcast（用户改开关才广播）。 */
    public static synchronized void loadAndAnnounce() {
        load();
        syncWithProvider();
        // 对齐后仍无有效时间戳则落盘默认值（仅一次）
        if (updatedAt <= 0 && cfgFile != null && !cfgFile.exists()) {
            updatedAt = System.currentTimeMillis();
            save();
        }
    }

    /**
     * 飞书进程：经 ContentProvider 与模块进程对齐（新者胜）。
     * 模块进程：no-op（自己就是权威源）。
     */
    public static synchronized void syncWithProvider() {
        Context c = appContext;
        if (c == null || MODULE_PKG.equals(c.getPackageName())) return;
        try {
            loadPendingEdits();
            JSONObject pending = pendingEditsObj();
            if (pending.length() > 0) {
                Bundle patch = new Bundle();
                patch.putString("json", pending.toString());
                Bundle applied = c.getContentResolver().call(ConfigProvider.URI, "patch", null, patch);
                if (applied == null || applied.getString("json") == null) throw new IllegalStateException("配置源无响应");
                acceptAuthority(applied.getString("json"));
                clearPendingEdits();
            }
            Bundle info = new Bundle();
            info.putString("package", c.getPackageName());
            info.putString("process", android.os.Build.VERSION.SDK_INT >= 28
                    ? android.app.Application.getProcessName() : c.getPackageName());
            info.putString("version", ModuleBuild.VERSION);
            info.putString("build", ModuleBuild.BUILD);
            info.putInt("versionCode", ModuleBuild.VERSION_CODE);
            info.putLong("updatedAt", updatedAt);
            try { info.putString("timeStatus", MessageTimeDisplay.status()); } catch (Throwable ignored) {}
            try { info.putString("recallStatus", RecallMessages.status()); } catch (Throwable ignored) {}
            try { info.putString("bubbleStatus", RecallBubbleUi.status()); } catch (Throwable ignored) {}
            try { info.putBoolean("nativeLoaded", AntiRecall.NATIVE_STARTED); } catch (Throwable ignored) {}
            Bundle b = c.getContentResolver().call(ConfigProvider.URI, "get", null, info);
            if (b == null || b.getString("json") == null) throw new IllegalStateException("配置源无响应");
            String remote = b.getString("json");
            if (!remote.equals(snapshot())) acceptAuthority(remote);
            syncError = "";
        } catch (Throwable t) {
            String nextError = String.valueOf(t);
            if (!nextError.equals(syncError)) android.util.Log.w("fucklark", "配置同步失败: " + t);
            syncError = nextError;
        }
    }

    private static void acceptAuthority(String json) {
        // 模块 Provider 为权威源；迁移旧版副本时不能让飞书的文件时间覆盖桌面设置。
        updatedAt = 0;
        applySnapshot(json);
    }

    private static void prepareEdit() {
        Context c = appContext;
        if (c == null) return;
        if (MODULE_PKG.equals(c.getPackageName())) load();
        else syncWithProvider();
    }

    private static void commitEdit(String key, Object value) {
        Context c = appContext;
        if (c != null && !MODULE_PKG.equals(c.getPackageName())) {
            try { pendingEditsObj().put(key, value); persistPendingEdits(); }
            catch (Throwable t) { android.util.Log.w("fucklark", "待同步配置保存失败: " + t); }
            syncWithProvider();
            if (pendingEditsObj().length() == 0) return;
        }
        updatedAt = Math.max(System.currentTimeMillis(), updatedAt + 1);
        save();
        notifyHooks();
        // 离线的飞书编辑不广播整份陈旧快照；恢复连接后只合并用户改过的字段。
        if (c == null || MODULE_PKG.equals(c.getPackageName())) broadcast();
    }

    /** Provider 内串行合并单项改动，避免两个进程的旧快照互相覆盖。 */
    static synchronized String applyPatch(String json) throws Exception {
        load();
        JSONObject current = new JSONObject(snapshot());
        JSONObject patch = new JSONObject(json);
        Iterator<String> keys = patch.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if ("updatedAt".equals(key) || "schema".equals(key) || !current.has(key)) continue;
            Object old = current.get(key), value = patch.get(key);
            if ((old instanceof Boolean && value instanceof Boolean)
                    || (old instanceof Number && value instanceof Number)
                    || (old instanceof String && value instanceof String)) current.put(key, value);
        }
        current.put("pubdownloadSubdir", sanitizeSubdir(current.optString("pubdownloadSubdir", "Lark")));
        current.put("recallHintText", sanitizeRecallHint(current.optString("recallHintText", "撤回了一条消息")));
        current.put("recallDisplayMode", sanitizeRecallDisplayMode(current.optInt("recallDisplayMode", RECALL_MODE_COLOR)));
        current.put("recallBorderColor", sanitizeRecallBorderColor(current.optString("recallBorderColor", DEFAULT_RECALL_BORDER_COLOR)));
        current.put("messageTimePattern", sanitizeTimePattern(current.optString("messageTimePattern", MessageTimeFormat.DEFAULT)));
        current.put("updatedAt", Math.max(System.currentTimeMillis(), updatedAt + 1));
        applySnapshot(current.toString());
        broadcast();
        return snapshot();
    }

    private static File pendingFile() {
        return cfgFile == null ? null : new File(cfgFile.getParentFile(), "fucklark_cfg_pending.json");
    }
    private static void loadPendingEdits() throws Exception {
        File f = pendingFile();
        if (f == null || !f.exists()) return;
        JSONObject saved = new JSONObject(read(f));
        JSONObject pending = pendingEditsObj();
        Iterator<String> keys = saved.keys();
        while (keys.hasNext()) { String key = keys.next(); if (!pending.has(key)) pending.put(key, saved.get(key)); }
    }
    private static void persistPendingEdits() throws Exception {
        File f = pendingFile();
        if (f != null) { f.getParentFile().mkdirs(); write(f, pendingEditsObj().toString()); }
    }
    private static void clearPendingEdits() {
        if (pendingEdits != null) {
            Iterator<String> keys = pendingEdits.keys();
            while (keys.hasNext()) { keys.next(); keys.remove(); }
        }
        File f = pendingFile();
        if (f != null) f.delete();
    }

    private static void notifyHooks() {
        Context c = appContext;
        if (c == null || MODULE_PKG.equals(c.getPackageName())) return;
        try { RecallBubbleUi.schedule(); } catch (Throwable ignored) {}
        try { RelatedKnowledgeBlock.onConfigChanged(); } catch (Throwable ignored) {}
        try { MessageTimeDisplay.onConfigChanged(); } catch (Throwable ignored) {}
        try {
            AntiRecall.nativeSetRecall(antirecall);
            AntiRecall.nativeSetDiag(diaglog);
            AntiRecall.nativeSetKeepKicked(keepkicked);
            AntiRecall.nativeSetLeaveNotify(leavenotify);
        } catch (Throwable ignored) {}
    }

    /** 广播被系统拦截时的补偿通道，不在 UI 线程轮询。 */
    static synchronized void startPolling() {
        if (polling || appContext == null || MODULE_PKG.equals(appContext.getPackageName())) return;
        polling = true;
        java.util.concurrent.ScheduledExecutorService worker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        worker.scheduleWithFixedDelay(new Runnable() {
            @Override public void run() { syncWithProvider(); }
        }, 2, 10, java.util.concurrent.TimeUnit.SECONDS);
    }

    static String syncError() { return syncError; }

    /** @deprecated 旧名，保留兼容 */
    public static void pullFromProvider() { syncWithProvider(); }

    static String sanitizeSubdir(String s) {
        if (s == null) return "";
        s = s.trim();
        // 去掉首尾斜杠, 过滤路径穿越与非法文件名字符
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        s = s.replace("..", "").replaceAll("[\\\\:*?\"<>|]", "");
        return s.trim();
    }

    static synchronized void save() {
        try {
            if (cfgFile == null) return;
            JSONObject o = new JSONObject();
            o.put("updatedAt", updatedAt);
            o.put("antirecall", antirecall);
            o.put("resign", resign);
            o.put("antiread", antiread);
            o.put("diaglog", diaglog);
            o.put("keepkicked", keepkicked);
            o.put("leavenotify", leavenotify);
            o.put("notifarchive", notifarchive);
            o.put("dewatermark", dewatermark);
            o.put("downloadunlock", downloadunlock);
            o.put("restrictunlock", restrictunlock);
            o.put("pubdownload", pubdownload);
            o.put("screenshotnoaudit", screenshotnoaudit);
            o.put("forcescreenshot", forcescreenshot);
            o.put("noauditall", noauditall);
            o.put("pubdownloadSubdir", pubdownloadSubdir);
            o.put("updatebanner", updatebanner);
            o.put("dismissedUpc", dismissedUpc);
            o.put("showRecallHint", showRecallHint);
            o.put("recallDisplayMode", recallDisplayMode);
            o.put("recallBorderColor", recallBorderColor);
            o.put("recallHintText", recallHintText);
            o.put("blockaipeek", blockaipeek);
            o.put("blockrelatedknowledge", blockrelatedknowledge);
            o.put("messageTimeAlways", messageTimeAlways);
            o.put("messageTimeFormatting", messageTimeFormatting);
            o.put("messageTimePattern", messageTimePattern);
            File dir = cfgFile.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();   // 定制飞书 files 目录可能尚未创建
            write(cfgFile, o.toString());
        } catch (Throwable t) {
            // 不再静默: 定制/白标飞书写盘失败时(路径/权限/沙箱), 打日志便于用户反馈定位「重启掉配置」。
            try { android.util.Log.w("fucklark", "Config.save 失败 path=" + cfgFile + " err=" + t); } catch (Throwable ignored) {}
        }
    }

    static String read(File f) throws Exception {
        FileInputStream is = new FileInputStream(f);
        try {
            byte[] b = new byte[(int) f.length()];
            int off = 0, r;
            while (off < b.length && (r = is.read(b, off, b.length - off)) > 0) off += r;
            return new String(b, 0, off, "UTF-8");
        } finally { is.close(); }
    }

    static void write(File f, String s) throws Exception {
        writeBytes(f, s.getBytes("UTF-8"));
    }

    static void writeBytes(File f, byte[] data) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        long pid = 0;
        try { pid = android.os.Process.myPid(); } catch (Throwable ignored) {}
        File temp = new File(parent, f.getName() + ".tmp." + pid + "." + Thread.currentThread().getId());
        try {
            FileOutputStream os = new FileOutputStream(temp);
            try { os.write(data); os.flush(); os.getFD().sync(); }
            finally { os.close(); }
            if (!temp.renameTo(f)) {
                if (!(f.exists() && f.delete() && temp.renameTo(f))) {
                    throw new java.io.IOException("无法替换配置文件 " + f);
                }
            }
            f.setReadable(true, false);
        } finally { if (temp.exists()) temp.delete(); }
    }
}
