package com.chekayo.feishuantirecall;

import android.content.pm.ApplicationInfo;

import java.util.UUID;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * libxposed API 102 运行时状态持有者（仅在 api102 变体中编译）。
 */
public final class ModuleRuntime {

    private static volatile XposedModule sModule;
    private static volatile String sGenerationId;
    private static volatile String sProcessName;
    private static volatile String sModuleApkPath;

    private ModuleRuntime() {}

    public static synchronized boolean bind(XposedModule module, String processName) {
        if (module == null) return false;
        if (sModule != null) {
            if (sModule == module) return true;
            HookBridge.log("ModuleRuntime: refuse cross-generation re-bind (gen=" + sGenerationId + ")");
            return false;
        }
        sModule = module;
        sGenerationId = UUID.randomUUID().toString();
        sProcessName = processName;
        sModuleApkPath = resolveModuleApkPath(module);
        return true;
    }

    public static boolean isBound() { return sModule != null; }
    public static XposedInterface module() { return sModule; }
    public static String getGenerationId() { return sGenerationId; }
    public static String getProcessName() { return sProcessName; }
    public static String getModuleApkPath() { return sModuleApkPath; }

    public static String resolveModuleApkPath(XposedInterface module) {
        if (module == null) return null;
        try {
            ApplicationInfo ai = module.getModuleApplicationInfo();
            if (ai == null) return null;
            String p = ai.sourceDir;
            return (p == null || p.isEmpty()) ? null : p;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
