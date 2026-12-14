package com.chekayo.feishuantirecall;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam;
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * libxposed API 102 唯一入口（注册于 META-INF/xposed/java_init.list）。
 * 绑定 {@link ModuleRuntime} 与 {@link Api102HookBackend} 后将生命周期统一转发至 {@link ModuleDispatcher}。
 */
public final class FeishuKitModule extends XposedModule {

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        HookBridge.setBackend(Api102HookBackend.INSTANCE);
        String proc = param != null ? param.getProcessName() : null;
        if (!ModuleRuntime.bind(this, proc)) {
            return;
        }
        String apkPath = ModuleRuntime.getModuleApkPath();
        HookBridge.log("ModuleRuntime: bound gen=" + ModuleRuntime.getGenerationId()
                + " process=" + proc + " apk=" + apkPath
                + " api=" + getApiVersion()
                + " framework=" + getFrameworkName() + " " + getFrameworkVersion());
        ModuleDispatcher.onModuleLoaded(proc, apkPath);
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        if (param != null) {
            HookBridge.log("onPackageLoaded: " + param.getPackageName());
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!ModuleRuntime.isBound() || param == null) {
            HookBridge.log("onPackageReady before onModuleLoaded, skip dispatch");
            return;
        }
        ModuleDispatcher.onPackageReady(param.getPackageName(), param.getClassLoader());
    }

    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        HookBridge.log("hot reload rejected: unconditional fail-closed"
                + " (generation transition unsupported); safety=" + HotReloadSafety.describe());
        return false;
    }

    @Override
    public void onHotReloaded(HotReloadedParam param) {
        HookBridge.setBackend(Api102HookBackend.INSTANCE);
        String proc = param != null ? param.getProcessName() : null;
        if (!ModuleRuntime.bind(this, proc)) {
            HookBridge.log("onHotReloaded: bind failed, stay fail-closed (no init)");
            super.onHotReloaded(param);
            return;
        }
        try {
            if (param != null) {
                for (XposedInterface.HookHandle h : param.getOldHookHandles()) {
                    HookBridge.log("onHotReloaded: old handle " + h.getId() + " -> " + h.getExecutable());
                }
            }
        } catch (Throwable t) {
            HookBridge.log("onHotReloaded: old handle dump failed", t);
        }
        super.onHotReloaded(param);
        ModuleDispatcher.onModuleLoaded(proc, ModuleRuntime.getModuleApkPath());
        HookBridge.log("onHotReloaded: new generation ready, safety=" + HotReloadSafety.describe());
    }
}
