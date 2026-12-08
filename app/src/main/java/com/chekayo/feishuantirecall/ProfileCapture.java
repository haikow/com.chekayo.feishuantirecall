package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.content.Intent;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.json.JSONObject;

import io.github.libxposed.api.XposedInterface;

/**
 * FeishuKit「开资料页即归档」——V3 资料页是 section 分块渲染, 数据不走 entity.Profile,
 * 所以直接抓页面渲染出的 UI 文本(部门/企业邮箱/直属上级/职务/工号/手机号), 按 label→value 配对,
 * 连同 uid(从 Activity intent 取)存进 profiles.json。你打开过谁的资料就存谁, 离职后归档仍在。
 *
 * 生命周期: 不再实现 legacy 入口接口, 由唯一 modern 入口 FeishuKitModule 在
 * onPackageReady 调 {@link #install} 分发。
 */
public class ProfileCapture {

    static final String PKG_FEISHU = "com.ss.android.lark";
    static final String PKG_LARK = "com.larksuite.suite";   // 国际版应用包名(内部类名仍沿用 com.ss.android.lark.* 前缀)
    static volatile String PKG = PKG_FEISHU;   // 运行时锁定当前目标
    static boolean isLarkFamily(String pkg) { return PKG_FEISHU.equals(pkg) || PKG_LARK.equals(pkg); }
    // UserProfileActivityV3 国际版 dex 实测同样保留, 类名不用改
    static final String ACT = "com.ss.android.lark.profile.func.v3.userprofile.UserProfileActivityV3";
    static volatile File OUT;   // install 按当前目标包设(/data/data/<应用包名>/files/resign_tracker/)

    private static final java.util.Map<Activity, ArchiveScope> OWNERS = new java.util.WeakHashMap<Activity, ArchiveScope>();
    private static final java.util.concurrent.ExecutorService IO_EXEC = java.util.concurrent.Executors.newSingleThreadExecutor(
        new java.util.concurrent.ThreadFactory() {
            public Thread newThread(Runnable task) { Thread t = new Thread(task, "profile-archive-io"); t.setDaemon(true); return t; }
        });

    // label 文本 -> 输出字段
    static String labelKey(String t) {
        if (t == null) return null;
        t = t.trim();
        if (t.equals("部门")) return "department";
        if (t.equals("企业邮箱") || t.equals("邮箱")) return "email";
        if (t.equals("直属上级") || t.equals("上级")) return "leader";
        if (t.equals("职务")) return "position";
        if (t.equals("工号") || t.equals("员工编号") || t.equals("员工 ID") || t.equals("员工ID")) return "employee_id";
        if (t.equals("手机号") || t.equals("手机")) return "phone";
        if (t.equals("城市") || t.equals("所在城市")) return "city";
        return null;
    }
    static final Set<String> CHROME = new HashSet<String>(Arrays.asList(
            "消息", "语音", "视频", "编辑内容", "显示", "备注与描述", "添加描述", "更多", "复制"));

    /** 完整功能安装。唯一分发点: FeishuKitModule.onPackageReady(已过滤国内/国际/白标)。 */
    public static void install(String packageName, ClassLoader classLoader) {
        if (!isLarkFamily(packageName) && !AntiRecall.isLarkApp(classLoader)) return;
        PKG = packageName;
        // 按当前飞书账号隔离 profiles.json
        try { AccountPaths.bind(null, PKG); } catch (Throwable ignored) {}
        OUT = AccountPaths.accountFile(null, PKG, AccountPaths.currentUid, "resign_tracker/profiles.json");
        try {
            HookRuntime.findAndHookMethod(ACT, classLoader, "onCreate", new Class<?>[]{Bundle.class},
                    "profilecapture.onCreate", new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    final Activity act = (Activity) chain.getThisObject();
                    OWNERS.put(act, ArchiveRuntime.current(act));
                    // section 数据异步加载, 排几次延时抓取(幂等, 只在抓到字段时存)
                    Handler h = new Handler(Looper.getMainLooper());
                    for (long d : new long[]{1500, 3000, 5000, 8000}) {
                        // 延时任务按未完成计数登记（06 文档 §3.2「delayed task 是否存在」），run 结束递减
                        HotReloadSafety.beginDelayedTask("profilecapture.scrape-delayed");
                        h.postDelayed(new Runnable() {
                            @Override public void run() {
                                try { scrape(act); } catch (Throwable t) { ModuleLog.log("[fucklark] scrape err " + t); }
                                finally { HotReloadSafety.endDelayedTask("profilecapture.scrape-delayed"); }
                            }
                        }, d);
                    }
                    return result;
                }
            });
            ModuleLog.log("[fucklark] ProfileCapture hooked UserProfileActivityV3.onCreate");
        } catch (Throwable t) {
            ModuleLog.log("[fucklark] ProfileCapture hook 失败 " + t);
        }
    }

    static void scrape(Activity act) {
        if (!Config.resign) return;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        ArchiveScope pageOwner = OWNERS.get(act);
        if (pageOwner == null || !ArchiveRuntime.isCurrent(pageOwner)) return;
        Window w = act.getWindow();
        if (w == null) return;
        List<String> texts = new ArrayList<String>();
        collect(w.getDecorView(), texts);
        if (texts.isEmpty()) return;

        JSONObject rec = new JSONObject();
        // label→value 配对: 遇到 label, 收集其后到下一个 label 之间的非 chrome 文本
        for (int i = 0; i < texts.size(); i++) {
            String key = labelKey(texts.get(i));
            if (key == null) continue;
            StringBuilder val = new StringBuilder();
            for (int j = i + 1; j < texts.size(); j++) {
                String t = texts.get(j);
                if (labelKey(t) != null) break;
                if (CHROME.contains(t.trim())) continue;
                if (t.trim().isEmpty()) continue;
                if (val.length() > 0) val.append(" / ");
                val.append(t.trim());
                if (!key.equals("department")) break;  // 只有部门允许多值
            }
            if (val.length() > 0) safePut(rec, key, val.toString());
        }
        if (rec.length() == 0) return;   // 没抓到字段, 可能还没渲染

        // uid + name 从 Activity intent 取
        String uid = null, name = null;
        try {
            Intent it = act.getIntent();
            Bundle ex = it != null ? it.getExtras() : null;
            if (ex != null) {
                for (String k : ex.keySet()) {
                    Object v = ex.get(k);
                    String s = v == null ? "" : String.valueOf(v);
                    if (uid == null && s.matches("\\d{15,20}")) uid = s;
                    if (name == null && (k.toLowerCase().contains("name")) && s.length() > 0 && s.length() < 40) name = s;
                }
            }
        } catch (Throwable ignored) {}
        // name 兜底: 页面上第一个非 chrome/非 label 的短文本(通常是姓名)
        if (name == null) {
            for (String t : texts) {
                String tt = t.trim();
                if (tt.isEmpty() || CHROME.contains(tt) || labelKey(tt) != null) continue;
                if (tt.length() <= 20 && !tt.contains("@") && !tt.startsWith("+")) { name = tt; break; }
            }
        }
        final String keyId = uid != null ? uid : (name != null ? "name:" + name : null);
        if (keyId == null) return;
        safePut(rec, "id", uid);
        safePut(rec, "name", name);

        final Context appCtx = act.getApplicationContext();
        final ArchiveScope capturedScope = pageOwner;
        if (capturedScope == null || !ArchiveRuntime.isCurrent(capturedScope)) return;
        final JSONObject capturedRec = rec;
        final String finalUid = uid;
        final String finalName = name;
        IO_EXEC.execute(new Runnable() {
            @Override public void run() {
                persistCaptured(appCtx, keyId, finalUid, finalName, capturedRec, capturedScope);
            }
        });
    }

    private static void persistCaptured(Context appCtx, String keyId, String uid, String name, JSONObject rec, ArchiveScope capturedScope) {
        try {
            if (!ArchiveRuntime.isCurrent(capturedScope)) return;
            File outFile = new File(capturedScope.directory(appCtx.getFilesDir()), "profiles.json");

            int total;
            JSONObject merged = rec;
            synchronized (Config.PROFILES_LOCK) {   // 与 ProfileBulk 批量写互斥
                if (!ArchiveRuntime.isCurrent(capturedScope)) return;
                JSONObject all = (outFile.exists() && outFile.length() > 0)
                        ? new JSONObject(read(outFile)) : new JSONObject();
                JSONObject prev = all.optJSONObject(keyId);
                if (prev != null) {                     // 合并, 保留旧非空字段
                    java.util.Iterator<String> it = rec.keys();
                    while (it.hasNext()) { String k = it.next(); prev.put(k, rec.get(k)); }
                    merged = prev;
                }
                merged.put("captured_at", System.currentTimeMillis());
                all.put(keyId, merged);
                File parent = outFile.getParentFile();
                if (parent != null && !parent.isDirectory()) parent.mkdirs();
                Config.write(outFile, all.toString(1));
                total = all.length();
            }
            ArchiveSync.pushProfiles();
            ModuleLog.log("[fucklark] 当前隔离范围的单人资料已归档");
        } catch (Throwable t) {
            ModuleLog.log("[fucklark] 归档失败 " + t);
        }
    }

    static void collect(View v, List<String> out) {
        if (v == null) return;
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            String s = cs == null ? "" : cs.toString();
            // 去掉双向排版控制符(‎/‏/‪-‮)等不可见字符
            s = s.replaceAll("[\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]", "").trim();
            if (!s.isEmpty()) out.add(s);
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) collect(vg.getChildAt(i), out);
        }
    }

    static void safePut(JSONObject o, String k, String val) { try { if (val != null && !val.isEmpty()) o.put(k, val); } catch (Throwable ignored) {} }

    static String read(File f) throws Exception {
        FileInputStream is = new FileInputStream(f);
        try {
            byte[] b = new byte[(int) f.length()];
            int off = 0, r; while (off < b.length && (r = is.read(b, off, b.length - off)) > 0) off += r;
            return new String(b, 0, off, "UTF-8");
        } finally {
            is.close();
        }
    }
}
