package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Handler;
import android.os.Looper;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * FeishuKit「开资料页即归档 & 离职状态即时同步」：
 * 兼容飞书 8.x UserProfileActivityV4 与 7.x UserProfileActivityV3，配合 MGET_CHATTERS(FORCE_SERVER)、
 * GetUserProfileResponse 与 UI「已离职」徽标识别，打开资料卡发现前同事已离职时立即同步更新离职名单。
 */
public final class ProfileCapture {

    static final String PKG_FEISHU = "com.ss.android.lark";
    static final String PKG_LARK = "com.larksuite.suite";
    static volatile String PKG = PKG_FEISHU;
    static boolean isLarkFamily(String pkg) { return PKG_FEISHU.equals(pkg) || PKG_LARK.equals(pkg); }

    private static final Map<Activity, ArchiveScope> OWNERS = new WeakHashMap<Activity, ArchiveScope>();

    private ProfileCapture() {}

    public static void install(String packageName, final ClassLoader classLoader) {
        if (!isLarkFamily(packageName) && !AntiRecall.isLarkApp(classLoader)) return;
        PKG = packageName;
        if (!PKG.equals(AntiRecall.currentProcessName())) return;
        try { AccountPaths.bind(null, PKG); } catch (Throwable ignored) {}

        try {
            HookBridge.hookAllMethods(Instrumentation.class, "callActivityOnCreate",
                    "profilecapture.activityCreated", new HookBridge.Callback() {
                @Override protected void after(HookBridge.CallFrame frame) {
                    if (frame.args.length == 0 || !(frame.args[0] instanceof Activity)) return;
                    Activity activity = (Activity) frame.args[0];
                    if (ProfileActivityRoutes.isProfilePage(activity, packageName)) {
                        capturePage(activity, classLoader);
                    }
                }
            });
        } catch (Throwable error) {
            Diag.once("资料卡生命周期入口不可用: " + error.getClass().getSimpleName());
        }

        try {
            Class<?> respCls = classLoader.loadClass(ProfileCardSyncHelper.GET_USER_PROFILE_RESPONSE);
            HookBridge.hookAllConstructors(respCls, "profilecapture.GetUserProfileResponse", new HookBridge.Callback() {
                @Override protected void after(HookBridge.CallFrame param) {
                    ProfileCardSyncHelper.onUserProfileResponseConstructed(param.thisObject);
                }
            });
        } catch (Throwable ignored) { }
    }

    private static void capturePage(final Activity activity, ClassLoader loader) {
        if (!Config.resign) return;
        final ArchiveScope owner = ArchiveRuntime.current(activity);
        if (owner == null) return;
        synchronized (OWNERS) {
            if (OWNERS.containsKey(activity)) return;
            OWNERS.put(activity, owner);
        }
        ProfileCardSyncHelper.onProfileActivityCreated(activity, loader, owner);
        Handler main = new Handler(Looper.getMainLooper());
        for (long delay : new long[]{1500L, 3000L, 5000L, 8000L}) {
            HotReloadSafety.beginDelayedTask("profilecapture.scrape-delayed");
            main.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (ArchiveRuntime.isCurrent(owner)) ProfileCardSyncHelper.scrapeActivity(activity, owner);
                    } catch (Throwable error) {
                        Diag.once("读取资料卡页面失败: " + error.getClass().getSimpleName());
                    } finally {
                        HotReloadSafety.endDelayedTask("profilecapture.scrape-delayed");
                    }
                }
            }, delay);
        }
    }
}
