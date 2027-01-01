package com.chekayo.feishuantirecall;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.json.JSONObject;
import android.content.Context;
import android.os.Bundle;

/**
 * FeishuKit 统一配置：进程内共享开关（设置面板与各 hook 同在飞书进程，直接读写内存 flag + 持久化 JSON）。
 * 改开关即时生效，无需重装/重启。用固定路径, 三处(AntiRecall/ResignTracker/设置面板)都能直接调。
 *
 * 存储布局（双副本，同一 schema）：
 *   - 模块进程：  /data/data/com.chekayo.feishuantirecall/files/fucklark_cfg.json
 *   - 飞书进程：  /data/data/&lt;lark&gt;/files/fucklark_cfg.json
 *
 */
public class Config {
    public static final String ACTION_SYNC = "com.chekayo.feishuantirecall.CONFIG_SYNC";
    private static volatile Context appContext;
    private static volatile long updatedAt;
    public static volatile boolean antirecall = true;   // 防撤回
    public static volatile boolean resign = false;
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
    static final int PEEK_NATIVE = 0, PEEK_FOLDED = 1, PEEK_HIDDEN = 2;
    static volatile int aiPeekMode = PEEK_FOLDED;                // AI 预览与速览：0=原生显示 1=原地展开收起 2=完全隐藏
    public static volatile boolean suppressAiQuotaToast = false; // 屏蔽 AI 额度用完提示弹窗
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
    private static JSONObject pendingEdits;
    private static volatile String syncError = "";
    static final String MODULE_PKG = "com.chekayo.feishuantirecall";
    private static final Pattern PKG_PATTERN = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");
    private static final int MAX_KNOWN_HOSTS = 32;
    private static final Set<String> KNOWN_HOSTS = new LinkedHashSet<String>();
    private static File knownHostsLoadedFrom;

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

    static synchronized JSONObject values() {
        return SettingsCodec.values(updatedAt);
    }

    public static synchronized String snapshot() {
        return values().toString();
    }

    static synchronized void validateBackup(JSONObject settings) throws Exception {
        SettingsCodec.validateBackup(settings, updatedAt);
    }

    private static void persistSettings(JSONObject settings) throws Exception {
        JSONObject previous = values();
        updatedAt = settings.getLong("updatedAt");
        SettingsCodec.applyFields(settings);
        if (!save()) {
            SettingsCodec.applyFields(previous);
            updatedAt = previous.getLong("updatedAt");
            throw new java.io.IOException("配置未保存");
        }
        notifyHooks();
    }

    /**
     * 导入剪贴板或用户显式导入的 JSON 快照：抬高 updatedAt，保存并跨进程推送，避免被轮询覆盖。
     * @return true=导入成功；false=输入为空、非法 JSON 或不含有效配置项。
     */
    public static synchronized boolean applyImportedSnapshot(String json) {
        try {
            if (json == null || json.trim().isEmpty()) return false;
            JSONObject patch = new JSONObject(json.trim());
            prepareEdit();
            commitEdit(patch);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 备份恢复后抬高修订并同步到模块/宿主进程，防止轮询用旧配置覆盖恢复结果。 */
    static synchronized void syncAfterRestore(Context c) throws Exception {
        if (c != null) setContext(c);
        updatedAt = Math.max(System.currentTimeMillis(), updatedAt + 1);
        if (!save()) throw new java.io.IOException("配置修订未保存");
        clearPendingEdits();
        notifyHooks();
        publishChanges(new JSONObject(snapshot()));
        if (c != null && MODULE_PKG.equals(c.getPackageName())) ConfigSync.sendTo(c, MODULE_PKG);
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
            JSONObject settings = SettingsStore.read(cfgFile);
            if (settings == null) return;
            updatedAt = settings.optLong("updatedAt", 0);
            SettingsCodec.applyFields(settings);
            notifyHooks();
        } catch (Exception failure) {
            android.util.Log.w("FeishuKit", "读取配置失败", failure);
        }
    }

    /** 修改单个布尔配置并立即持久化、广播同步。值未变则不写不广播。 */
    public static synchronized void set(String key, boolean value) {
        if (!edit(key, value)) throw new IllegalStateException("开关未保存");
    }

    static synchronized boolean edit(String key, Object value) {
        try {
            prepareEdit();
            if (value.equals(values().opt(key))) return true;
            commitEdit(new JSONObject().put(key, value));
            return true;
        } catch (Exception failure) {
            android.util.Log.w("FeishuKit", "配置未保存：" + key, failure);
            return false;
        }
    }

    public static synchronized void setDismissed(int vc) {
        edit("dismissedUpc", vc);
    }

    /** 更新两种撤回呈现模式，并复用现有配置 patch/广播同步协议。 */
    public static synchronized boolean setRecallDisplayMode(int mode) {
        return edit("recallDisplayMode", sanitizeRecallDisplayMode(mode));
    }

    static int sanitizeRecallDisplayMode(int mode) {
        return mode == RECALL_MODE_HINT ? RECALL_MODE_HINT : RECALL_MODE_COLOR;
    }

    public static synchronized boolean setStr(String key, String value) {
        return value != null && edit(key, value);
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

    static void requestSync() { ConfigSync.requestSync(); }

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

    private static void acceptAuthority(String json) throws Exception {
        persistSettings(new JSONObject(json));
    }

    private static void prepareEdit() throws Exception {
        Context c = appContext;
        if (c == null) return;
        if (MODULE_PKG.equals(c.getPackageName())) load();
        else loadPendingEdits();
    }

    private static void commitEdit(JSONObject patch) throws Exception {
        persistSettings(SettingsCodec.merge(patch, updatedAt));
        publishChanges(patch);
    }

    private static void publishChanges(JSONObject patch) throws Exception {
        Context context = appContext;
        if (context == null || MODULE_PKG.equals(context.getPackageName())) {
            ConfigSync.broadcast(appContext);
            return;
        }
        JSONObject current = new JSONObject(snapshot());
        JSONObject pending = pendingEditsObj();
        Iterator<String> keys = patch.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!"updatedAt".equals(key) && !"schema".equals(key) && current.has(key))
                pending.put(key, current.get(key));
        }
        try {
            persistPendingEdits();
        } catch (Exception failure) {
            syncError = "设置已保存到本机，待同步更改未能写入磁盘";
            android.util.Log.w("FeishuKit", syncError, failure);
        }
        requestSync();
    }

    /** Provider 内串行合并单项改动，避免两个进程的旧快照互相覆盖。 */
    static synchronized String applyPatch(String json) throws Exception {
        load();
        persistSettings(SettingsCodec.merge(new JSONObject(json), updatedAt));
        ConfigSync.broadcast(appContext);
        if (appContext != null) ConfigSync.sendTo(appContext, MODULE_PKG);
        return snapshot();
    }

    private static File pendingFile() {
        return cfgFile == null ? null : new File(cfgFile.getParentFile(), "fucklark_cfg_pending.json");
    }
    private static void loadPendingEdits() throws Exception {
        File f = pendingFile();
        if (f == null || !f.exists()) return;
        JSONObject saved = new JSONObject(read(f));
        JSONObject valid = values();
        JSONObject pending = pendingEditsObj();
        boolean pruned = false;
        Iterator<String> keys = saved.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if ("updatedAt".equals(key) || "schema".equals(key) || !valid.has(key)) {
                pruned = true;
                continue;
            }
            if (!pending.has(key)) pending.put(key, saved.get(key));
        }
        if (pruned) {
            if (pending.length() == 0) clearPendingEdits();
            else persistPendingEdits();
        }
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
        try { AiPeekBlock.onConfigChanged(); } catch (Throwable ignored) {}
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
    static void startPolling() { ConfigSync.startPolling(appContext); }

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

    static synchronized boolean save() {
        return SettingsStore.save(cfgFile, snapshot());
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

    static void write(File file, String data) throws Exception {
        AtomicFiles.write(file, data.getBytes("UTF-8"));
    }
}
