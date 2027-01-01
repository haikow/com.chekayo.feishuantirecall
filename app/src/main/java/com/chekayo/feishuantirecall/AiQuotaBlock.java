package com.chekayo.feishuantirecall;

import android.content.Context;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * 屏蔽聊天侧 AI 额度用完提示（「额度已用完，如果需要可升级解锁更多权益」）。
 *
 * 飞书 8.1.12 确认两处入口（按方法签名定位，抗 R8 方法名混淆）：
 *   1) com.ss.android.lark.aismartreply.AISmartReplyContentRepository -> (Context, String) -> void
 *   2) com.ss.android.lark.atknowledgeai.AtKnowledgeAiRepository      -> (Context, String) -> void
 * 同时兜底拦截对应 Kotlin 协程类 *$showUsageOverDialog$1#invokeSuspend。
 */
public final class AiQuotaBlock {
    private static final String[] REPO_CLASSES = {
            "com.ss.android.lark.aismartreply.AISmartReplyContentRepository",
            "com.ss.android.lark.atknowledgeai.AtKnowledgeAiRepository"
    };
    private static final String[] COROUTINE_CLASSES = {
            "com.ss.android.lark.aismartreply.AISmartReplyContentRepository$showUsageOverDialog$1",
            "com.ss.android.lark.atknowledgeai.AtKnowledgeAiRepository$showUsageOverDialog$1"
    };

    private static volatile boolean installed;
    private static volatile long lastLogAt;

    private AiQuotaBlock() { }

    public static synchronized void install(ClassLoader cl) {
        if (installed || cl == null) return;
        installed = true;
        int hooked = 0;
        for (String clsName : REPO_CLASSES) {
            hooked += hookUsageOverMethod(cl, clsName);
        }
        for (String clsName : COROUTINE_CLASSES) {
            hooked += hookUsageOverCoroutine(cl, clsName);
        }
        HookBridge.log("[fucklark] AI额度提示屏蔽: 已挂接 " + hooked + " 处入口");
    }

    private static int hookUsageOverMethod(ClassLoader cl, String className) {
        int count = 0;
        try {
            Class<?> repoClass = Reflect.findClass(className, cl);
            for (Method m : repoClass.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) continue;
                if (m.getReturnType() != void.class) continue;
                Class<?>[] params = m.getParameterTypes();
                if (params.length != 2 || params[0] != Context.class || params[1] != String.class) continue;
                HookBridge.hook(m, "aiquota." + repoClass.getSimpleName() + "." + m.getName(),
                        new HookBridge.Callback() {
                            @Override protected void before(HookBridge.CallFrame p) {
                                if (!Config.suppressAiQuotaToast) return;
                                p.setResult(null);
                                logBlocked(repoClass.getSimpleName(), p.args.length > 1 ? String.valueOf(p.args[1]) : "");
                            }
                        });
                count++;
            }
        } catch (Throwable ignored) { }
        return count;
    }

    private static int hookUsageOverCoroutine(ClassLoader cl, String className) {
        try {
            Class<?> corClass = Reflect.findClass(className, cl);
            final Object unit = readKotlinUnit(cl);
            Method m = Reflect.findMethodExact(corClass, "invokeSuspend", Object.class);
            HookBridge.hook(m, "aiquota." + corClass.getSimpleName() + ".invokeSuspend",
                    new HookBridge.Callback() {
                        @Override protected void before(HookBridge.CallFrame p) {
                            if (!Config.suppressAiQuotaToast) return;
                            p.setResult(unit);
                            logBlocked(corClass.getSimpleName(), "");
                        }
                    });
            return 1;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static Object readKotlinUnit(ClassLoader cl) {
        try {
            Class<?> unitClass = Reflect.findClass("kotlin.Unit", cl);
            return Reflect.getStaticObjectField(unitClass, "INSTANCE");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void logBlocked(String source, String msg) {
        long now = System.currentTimeMillis();
        if (now - lastLogAt < 800) return;
        lastLogAt = now;
        HookBridge.log("[fucklark] AI额度提示已屏蔽 source=" + source);
        try {
            Context c = Config.appContextForSync();
            if (c != null) {
                BlockLog.record("AI额度提示", new android.view.View(c), source,
                        msg != null && !"null".equals(msg) ? msg : "额度已用完提示");
            }
        } catch (Throwable ignored) { }
    }
}
