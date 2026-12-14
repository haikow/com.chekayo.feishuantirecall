package com.chekayo.feishuantirecall;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * Legacy Xposed (API 82) 唯一入口（注册于 app/src/legacy/assets/xposed_init）。
 * 绑定 {@link LegacyHookBackend} 后将生命周期统一转发至 {@link ModuleDispatcher}。
 */
public final class LegacyXposedEntry implements IXposedHookZygoteInit, IXposedHookLoadPackage {

    @Override
    public void initZygote(StartupParam startupParam) {
        HookBridge.setBackend(LegacyHookBackend.INSTANCE);
        ModuleDispatcher.onModuleLoaded(null, startupParam != null ? startupParam.modulePath : null);
    }

    @Override
    public void handleLoadPackage(LoadPackageParam lpparam) {
        if (HookBridge.getBackend() == null) {
            HookBridge.setBackend(LegacyHookBackend.INSTANCE);
        }
        if (lpparam == null) return;
        ModuleDispatcher.onPackageReady(lpparam.packageName, lpparam.classLoader);
    }
}
