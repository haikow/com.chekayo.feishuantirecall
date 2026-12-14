package com.chekayo.larkresign;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

import org.json.JSONArray;
import org.json.JSONObject;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

import com.chekayo.feishuantirecall.Config;
import com.chekayo.feishuantirecall.AntiRecall;
import com.chekayo.feishuantirecall.ProfileBulk;

/**
 * 组织档案通过登录进程的 SDK 读取，目录按来源应用、账号与企业隔离。
 * 范围观察器先通知独立 App 切换当前范围，再允许当前会话提交文件。
 * 旧 native 档案方法仅保留 ABI 声明，不再启动无法确认企业归属的数据库采集循环。
 */
public class ResignTracker implements IXposedHookLoadPackage, IXposedHookZygoteInit {

    static final String PKG_FEISHU = "com.ss.android.lark";
    static final String PKG_LARK = "com.larksuite.suite";   // 国际版, v7.72.10 真机确认
    static volatile String PKG = PKG_FEISHU;   // 运行时锁定当前目标包
    static boolean isLarkFamily(String pkg) { return PKG_FEISHU.equals(pkg) || PKG_LARK.equals(pkg); }
    static final String TAG = "LarkResign";

    static volatile String MODULE_PATH = null;
    static volatile boolean STARTED = false;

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
        XposedBridge.log(TAG + ": 请求刷新 " + reason);
    }

    private static void waitForRefresh(long delay, long generation) {
        synchronized (REFRESH) {
            if (refreshGeneration != generation) return;
            try { REFRESH.wait(delay); } catch (InterruptedException ignored) {}
        }
    }

    public static native boolean nativeInit();
    public static native int nativeArmDump(String path);   // 请求一次 dump(下次 contact.db prepare 时就地完成)
    public static native int nativePoll();                 // -999 pending, >=0 行数, -1 句柄未就绪, 其它负=错误
    public static native int nativeArmProfiles(String path);// 请求一次 V3 富资料批量 dump -> JSONL
    public static native int nativeProfileResult();         // -999 pending, >=0 行数, -1 句柄未就绪

    // 全量花名册(不限 is_resigned): 从本地通讯录缓存补充 API 采集不到的成员。
    public static native int nativeArmRoster(String path);  // 请求一次全量花名册 dump -> JSONL
    public static native int nativeRosterResult();          // -999 pending, >=0 行数, -1 句柄未就绪

    @Override
    public void initZygote(IXposedHookZygoteInit.StartupParam sp) { MODULE_PATH = sp.modulePath; }

    @Override
    public void handleLoadPackage(LoadPackageParam lpparam) {
        if (!isLarkFamily(lpparam.packageName) && !AntiRecall.isLarkApp(lpparam.classLoader)) return;
        PKG = lpparam.packageName;   // 锁定当前目标(主进程内唯一)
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
                if (ctx == null) { XposedBridge.log(TAG + ": 拿不到 app context, 放弃"); return; }
                try { start(ctx, lpparam.classLoader); }
                catch (Throwable t) { XposedBridge.log(TAG + ": start err " + t); }
            }
        }, "lark-resign-boot");
        boot.setDaemon(true);
        boot.start();
    }

    static Context currentAppContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = XposedHelpers.callStaticMethod(at, "currentApplication");
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) { return null; }
    }

    static void start(final Context ctx, final ClassLoader hostLoader) throws Exception {
        Config.setFilesDir(ctx.getFilesDir());
        com.chekayo.feishuantirecall.Diag.setFilesDir(ctx.getFilesDir());
        com.chekayo.feishuantirecall.ArchiveRuntime.install(ctx, hostLoader);
        OrganizationApiCollector.install(ctx, hostLoader);
        XposedBridge.log(TAG + ": 组织 API 调度已安装，档案使用 SDK 账号与企业范围");
        com.chekayo.feishuantirecall.Diag.w("成员档案服务已启动，等待确认账号与企业范围");
        // 旧 native 采集持有数据库句柄，无法证明其所属当前企业；不再写入新隔离档案。
        // 消息防撤回的 native 初始化仍由 AntiRecall 独立负责。
    }

    static int mergeInto(File allFile, File snapFile) {
        synchronized (Config.PROFILES_LOCK) {
            try {
                JSONArray snap = new JSONArray(readText(snapFile));
                JSONObject all = allFile.exists() ? new JSONObject(readText(allFile)) : new JSONObject();
                long now = System.currentTimeMillis();
                for (int i = 0; i < snap.length(); i++) {
                    JSONObject r = snap.getJSONObject(i);
                    String id = r.optString("id", "").trim();
                    if (!ProfileBulk.isValidNumericUid(id)) continue;
                    JSONObject e = all.optJSONObject(id);
                    if (e == null) { e = new JSONObject(); e.put("first_seen", now); }
                    e.put("id", id);
                    e.put("name", r.optString("name"));
                    e.put("en_us_name", r.optString("en_us_name"));
                    String updateTime = r.optString("update_time", "");
                    if (isNumericTimestamp(updateTime)) {
                        e.put("update_time", updateTime);
                        e.put("resigned_at", updateTime);
                    }
                    e.put("is_frozen", r.optString("is_frozen"));
                    e.put("last_seen", now);
                    all.put(id, e);
                }
                writeText(allFile, all.toString(1));
                return all.length();
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": merge err " + t);
                return -1;
            }
        }
    }

    static String readText(File f) throws Exception {
        FileInputStream is = new FileInputStream(f);
        byte[] b = new byte[(int) f.length()];
        int off = 0, r; while (off < b.length && (r = is.read(b, off, b.length - off)) > 0) off += r;
        is.close(); return new String(b, 0, off, "UTF-8");
    }
    private static boolean isNumericTimestamp(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) < '0' || value.charAt(i) > '9') return false;
        return true;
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
