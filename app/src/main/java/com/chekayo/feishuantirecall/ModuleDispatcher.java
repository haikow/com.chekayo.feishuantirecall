package com.chekayo.feishuantirecall;

import com.chekayo.larkresign.ResignTracker;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 双构建变体（Legacy API 82 / libxposed API 102）共用的统一模块生命周期分发器：
 * - {@link #onModuleLoaded}：进程级初始化，回写模块 APK 路径（供签名自校验与 native 提取读取）；
 * - {@link #onPackageReady}：幂等过滤目标飞书/Lark/白标定制版进程并按固定顺序分发四大业务模块。
 */
public final class ModuleDispatcher {

    private static final ConcurrentHashMap<String, Boolean> DISPATCHED =
            new ConcurrentHashMap<String, Boolean>();

    private ModuleDispatcher() {}

    public static void onModuleLoaded(String processName, String moduleApkPath) {
        String proc = (processName != null && !processName.isEmpty())
                ? processName : AntiRecall.currentProcessName();
        HookBridge.setProcessContext(proc, moduleApkPath);
        if (moduleApkPath != null && !moduleApkPath.isEmpty()) {
            AntiRecall.setModulePath(moduleApkPath);
            ResignTracker.setModulePath(moduleApkPath);
        }
    }

    public static void onPackageReady(String pkg, ClassLoader cl) {
        if (pkg == null || cl == null) return;
        String proc = HookBridge.getProcessName();
        if (proc == null || proc.isEmpty()) {
            proc = AntiRecall.currentProcessName();
            HookBridge.setProcessContext(proc, HookBridge.getModuleApkPath());
        }

        HotReloadSafety.markJavaHook("dispatch-begun");

        // 跨进程配置桥（幂等）：仅在确认目标飞书系包后再锁定 PKG 与完整分发，但若宿主是白标包也能通过 isLarkApp 识别
        if (!AntiRecall.isLarkFamily(pkg) && !AntiRecall.isLarkApp(cl)) {
            return;
        }

        String key = proc + "|" + pkg + "|" + System.identityHashCode(cl);
        if (DISPATCHED.putIfAbsent(key, Boolean.TRUE) != null) {
            HookBridge.log("[fucklark] ModuleDispatcher: skip duplicate dispatch " + pkg + " (" + key + ")");
            return;
        }

        HookBridge.setTargetPackage(pkg, cl);

        AntiRecall.install(pkg, cl);
        ResignTracker.install(pkg, cl);
        FuckLarkSettings.install(pkg, cl);
        ProfileCapture.install(pkg, cl);
    }
}
