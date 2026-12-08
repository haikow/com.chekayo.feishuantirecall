package com.chekayo.larkresign;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.json.JSONArray;
import org.json.JSONObject;

import com.chekayo.feishuantirecall.Config;
import com.chekayo.feishuantirecall.AntiRecall;
import com.chekayo.feishuantirecall.HotReloadSafety;
import com.chekayo.feishuantirecall.ProfileBulk;
import com.chekayo.feishuantirecall.Reflect;
import com.chekayo.feishuantirecall.HookRuntime;
import com.chekayo.feishuantirecall.ModuleLog;
import io.github.libxposed.api.XposedInterface;

/**
 * 组织档案通过登录进程的 SDK 读取，目录按来源应用、账号与企业隔离。
 * 范围观察器先通知独立 App 切换当前范围，再允许当前会话提交文件。
 * 旧 native 档案方法仅保留 ABI 声明，不再启动无法确认企业归属的数据库采集循环。
 */
public class ResignTracker {

    static final String PKG_FEISHU = "com.ss.android.lark";
    static final String PKG_LARK = "com.larksuite.suite";   // 国际版, v7.72.10 真机确认
    static volatile String PKG = PKG_FEISHU;   // 运行时锁定当前目标包(FeishuKitModule 分发时)
    static boolean isLarkFamily(String pkg) { return PKG_FEISHU.equals(pkg) || PKG_LARK.equals(pkg); }
    static final String TAG = "LarkResign";

    static volatile String MODULE_PATH = null;
    static volatile boolean STARTED = false;
    static ClassLoader hostLoader;

    private static final Object REFRESH = new Object();
    private static volatile long refreshGeneration;
    private static long lastRefreshRequest;
    public static void requestRefresh(String reason) {
        synchronized (REFRESH) {
            long now = System.currentTimeMillis();
            if (now - lastRefreshRequest < 1500) return;
            lastRefreshRequest = now;
            refreshGeneration++;
            REFRESH.notifyAll();
        }
        OrganizationApiCollector.requestRefresh(true);
        ModuleLog.log(TAG + ": 请求刷新 " + reason);
    }

    private static void waitForRefresh(long delay, long generation) {
        synchronized (REFRESH) {
            if (refreshGeneration != generation) return;
            try { REFRESH.wait(delay); } catch (InterruptedException ignored) {}
        }
    }

    private static void installRefreshHooks() {
        HookRuntime.hookMethod(android.app.Instrumentation.class, "callActivityOnResume",
                new Class<?>[]{android.app.Activity.class}, "resign.refresh.activity", new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                try {
                    android.app.Activity activity = (android.app.Activity) chain.getArg(0);
                    String name = activity.getClass().getName().toLowerCase(java.util.Locale.ROOT);
                    if (name.contains("contact") || name.contains("department") || name.contains("organization"))
                        requestRefresh("进入通讯录 " + activity.getClass().getSimpleName());
                } catch (Throwable ignored) {}
                return chain.proceed();
            }
        });
        HookRuntime.hookMethod(android.widget.TextView.class, "setText",
                new Class<?>[]{CharSequence.class, android.widget.TextView.BufferType.class},
                "resign.refresh.breadcrumb", new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object result = chain.proceed();
                try {
                    Object text = chain.getArg(0);
                    if (text == null) return result;
                    String title = text.toString().trim();
                    android.widget.TextView v = (android.widget.TextView) chain.getThisObject();
                    String id = "";
                    try { id = v.getResources().getResourceEntryName(v.getId()); } catch (Throwable ignored) {}
                    if ("breadcrumb_label_tv".equals(id) || title.equals("组织架构")
                            || title.equals("组织内联系人") || title.equals("组织结构")) requestRefresh("组织架构加载");
                } catch (Throwable ignored) {}
                return result;
            }
        });
    }

    public static native boolean nativeInit();
    public static native int nativeArmDump(String path);   // 请求一次 dump(下次 contact.db prepare 时就地完成)
    public static native int nativePoll();                 // -999 pending, >=0 行数, -1 句柄未就绪, 其它负=错误
    public static native int nativeArmProfiles(String path);// 请求一次 V3 富资料批量 dump -> JSONL
    public static native int nativeProfileResult();         // -999 pending, >=0 行数, -1 句柄未就绪

    // 全量花名册(不限 is_resigned): 配合组织架构巡游, 把全员落 JSONL, 补齐无 profile 的同事姓名。
    public static native int nativeArmRoster(String path);  // 请求一次全量花名册 dump -> JSONL
    public static native int nativeRosterResult();          // -999 pending, >=0 行数, -1 句柄未就绪

    /** 供 ModulePath 在 onModuleLoaded 阶段回写模块 APK 路径(legacy 由 initZygote 设置)。 */
    public static void setModulePath(String path) { MODULE_PATH = path; }

    /**
     * 完整功能安装。唯一分发点: FeishuKitModule.onPackageReady(已过滤国内/国际/白标)。
     * 本类自带主进程限制: 只在主进程干活 (子进程无消息库/会重复)。
     */
    public static void install(String packageName, ClassLoader classLoader) {
        if (!isLarkFamily(packageName) && !AntiRecall.isLarkApp(classLoader)) return;
        hostLoader = classLoader;
        PKG = packageName;   // 锁定当前目标(主进程内唯一)
        // 只在主进程干活 (子进程无消息库/会重复)
        if (!PKG.equals(currentProcessName())) return;

        if (STARTED) return; STARTED = true;

        // 起后台线程: 先等 Application context 就绪, 再抽 so + 装 hook + 周期 dump
        Thread boot = new Thread(new Runnable() {
            @Override public void run() {
                Context ctx = null;
                for (int i = 0; i < 400; i++) {           // 等 app 起来
                    ctx = currentAppContext();
                    if (ctx != null) break;
                    sleep(150);
                }
                if (ctx == null) { com.chekayo.feishuantirecall.ModuleLog.log(TAG + ": 拿不到 app context, 放弃"); return; }
                try { start(ctx); } catch (Throwable t) { com.chekayo.feishuantirecall.ModuleLog.log(TAG + ": start err " + t); }
            }
        }, "lark-resign-boot");
        boot.setDaemon(true);
        // 06 文档 §3.2：boot 线程已启动即登记（它随后拉起 tracker 常驻线程并装载 native，无停止信号）
        HotReloadSafety.markThread("resigntracker.boot-thread");
        boot.start();
    }

    static Context currentAppContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = Reflect.callStaticMethod(at, "currentApplication");
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) { return null; }
    }

    static void start(final Context ctx) throws Exception {
        Config.setFilesDir(ctx.getFilesDir());
        com.chekayo.feishuantirecall.ArchiveRuntime.install(ctx, hostLoader);
        OrganizationApiCollector.install(ctx, hostLoader);
        HotReloadSafety.markThread("archive-scope-runtime");
        ModuleLog.log(TAG + ": 组织 API 与账号企业隔离调度已安装");
    }

    static int mergeInto(File allFile, File snapFile) {
        synchronized (Config.PROFILES_LOCK) {
            try {
                JSONArray snap = new JSONArray(readText(snapFile));
                JSONObject all = allFile.exists() ? new JSONObject(readText(allFile)) : new JSONObject();
                long now = System.currentTimeMillis();
                for (int i = 0; i < snap.length(); i++) {
                    JSONObject r = snap.getJSONObject(i);
                    String id = r.optString("id", "");
                    if (id.isEmpty()) continue;
                    JSONObject e = all.optJSONObject(id);
                    if (e == null) { e = new JSONObject(); e.put("first_seen", now); }
                    e.put("id", id);
                    e.put("name", r.optString("name"));
                    e.put("en_us_name", r.optString("en_us_name"));
                    e.put("update_time", r.optString("update_time"));
                    e.put("is_frozen", r.optString("is_frozen"));
                    e.put("last_seen", now);
                    all.put(id, e);
                }
                writeText(allFile, all.toString(1));
                return all.length();
            } catch (Throwable t) {
                com.chekayo.feishuantirecall.ModuleLog.log(TAG + ": merge err " + t);
                return -1;
            }
        }
    }

    static void extractSo(File out) throws Exception {
        ZipFile zf = new ZipFile(MODULE_PATH);
        try {
            ZipEntry e = zf.getEntry("lib/arm64-v8a/libresign.so");
            if (e == null) throw new IllegalStateException("libresign.so not in apk");
            InputStream is = zf.getInputStream(e);
            FileOutputStream os = new FileOutputStream(out);
            byte[] buf = new byte[65536]; int r;
            while ((r = is.read(buf)) > 0) os.write(buf, 0, r);
            os.flush(); os.close(); is.close();
        } finally { zf.close(); }
        out.setReadable(true, false);
        out.setExecutable(true, false);
    }

    static String readText(File f) throws Exception {
        FileInputStream is = new FileInputStream(f);
        byte[] b = new byte[(int) f.length()];
        int off = 0, r; while (off < b.length && (r = is.read(b, off, b.length - off)) > 0) off += r;
        is.close(); return new String(b, 0, off, "UTF-8");
    }
    static void writeText(File f, String s) throws Exception {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        FileOutputStream os = new FileOutputStream(tmp);
        try { os.write(s.getBytes("UTF-8")); os.flush(); } finally { os.close(); }
        if (!tmp.renameTo(f)) throw new java.io.IOException("档案写入失败 " + f);
        f.setReadable(true, false);
    }

    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) {} }

    static String currentProcessName() {
        try {
            FileInputStream fis = new FileInputStream("/proc/self/cmdline");
            byte[] buf = new byte[256]; int n = fis.read(buf); fis.close();
            if (n <= 0) return "";
            int end = 0; while (end < n && buf[end] != 0) end++;
            return new String(buf, 0, end).trim();
        } catch (Throwable t) { return ""; }
    }
}
