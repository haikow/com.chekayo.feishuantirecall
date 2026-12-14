package com.chekayo.feishuantirecall;

import android.app.Activity;
import android.os.Bundle;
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

        int hookedActivities = 0;
        for (final String actName : ProfileCardSyncHelper.PROFILE_ACTIVITIES) {
            try {
                HookBridge.findAndHookMethod(actName, classLoader, "onCreate", new Class<?>[]{Bundle.class},
                        "profilecapture.onCreate." + actName, new HookBridge.Callback() {
                    @Override protected void after(HookBridge.CallFrame param) {
                        final Activity act = (Activity) param.thisObject;
                        final ArchiveScope owner = ArchiveRuntime.current(act);
                        synchronized (OWNERS) { OWNERS.put(act, owner); }
                        ProfileCardSyncHelper.onProfileActivityCreated(act, classLoader, owner);
                        Handler h = new Handler(Looper.getMainLooper());
                        for (long d : new long[]{1500L, 3000L, 5000L, 8000L}) {
                            HotReloadSafety.beginDelayedTask("profilecapture.scrape-delayed");
                            h.postDelayed(new Runnable() {
                                @Override public void run() {
                                    try {
                                        if (act.isFinishing() || act.isDestroyed()) return;
                                        ArchiveScope savedOwner;
                                        synchronized (OWNERS) { savedOwner = OWNERS.get(act); }
                                        ProfileCardSyncHelper.scrapeActivity(act, savedOwner);
                                    } catch (Throwable t) {
                                        HookBridge.log("[fucklark] scrape err " + t);
                                    } finally {
                                        HotReloadSafety.endDelayedTask("profilecapture.scrape-delayed");
                                    }
                                }
                            }, d);
                        }
                    }
                });
                hookedActivities++;
                HookBridge.log("[fucklark] ProfileCapture hooked " + actName + ".onCreate");
            } catch (Throwable ignored) { }
        }
        if (hookedActivities == 0) {
            HookBridge.log("[fucklark] ProfileCapture 未找到资料页 Activity (V4/V3)");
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
}
