package com.chekayo.feishuantirecall;

import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.ArrayDeque;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Legacy Xposed (API 82) 后端实现：仅在 legacy 变体中参与编译打包。
 * 将中立的 {@link HookBridge.Callback} 1:1 映射到 {@link XposedBridge#hookMethod} 与 {@link XC_MethodHook}。
 */
public final class LegacyHookBackend implements HookBridge.Backend {

    public static final LegacyHookBackend INSTANCE = new LegacyHookBackend();

    private static final Method GET_THROWABLE;
    private static final Method SET_THROWABLE;
    private static final Method UNHOOK_METHOD;

    static {
        Method gt = null, st = null, uh = null;
        try { gt = XC_MethodHook.MethodHookParam.class.getMethod("getThrowable"); } catch (Throwable ignored) {}
        try { st = XC_MethodHook.MethodHookParam.class.getMethod("setThrowable", Throwable.class); } catch (Throwable ignored) {}
        try { uh = XC_MethodHook.Unhook.class.getMethod("unhook"); } catch (Throwable ignored) {}
        GET_THROWABLE = gt;
        SET_THROWABLE = st;
        UNHOOK_METHOD = uh;
    }

    private LegacyHookBackend() {}

    @Override
    public String flavor() {
        return "legacy";
    }

    @Override
    public void log(int priority, String tag, String message, Throwable t) {
        if (message != null && !message.isEmpty()) {
            XposedBridge.log(message);
        }
        if (t != null) {
            XposedBridge.log(t);
        }
    }

    private static final class FrameSlot {
        final XC_MethodHook.MethodHookParam param;
        final HookBridge.CallFrame frame;
        FrameSlot(XC_MethodHook.MethodHookParam param, HookBridge.CallFrame frame) {
            this.param = param;
            this.frame = frame;
        }
    }

    @Override
    public HookBridge.Unhook installHook(final Member target, String registryKey,
                                         String logicalId, final HookBridge.Callback callback) {
        final XC_MethodHook xcHook = new XC_MethodHook() {
            private final ThreadLocal<ArrayDeque<FrameSlot>> active = new ThreadLocal<ArrayDeque<FrameSlot>>();
            private final ThreadLocal<MethodHookParam> lastShortCircuit = new ThreadLocal<MethodHookParam>();

            @Override
            protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                lastShortCircuit.remove();
                Member m = p.method != null ? p.method : target;
                HookBridge.CallFrame frame = new HookBridge.CallFrame(m, p.thisObject, p.args);
                callback.invokeBefore(frame);
                if (frame.isReturnEarly()) {
                    lastShortCircuit.set(p);
                    if (frame.hasThrowable()) {
                        setParamThrowable(p, frame.getThrowable());
                    } else {
                        p.setResult(frame.getResult());
                    }
                    return;
                }
                ArrayDeque<FrameSlot> q = active.get();
                if (q == null) {
                    q = new ArrayDeque<FrameSlot>(2);
                    active.set(q);
                }
                q.push(new FrameSlot(p, frame));
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                if (lastShortCircuit.get() == p) {
                    lastShortCircuit.remove();
                    return;
                }
                ArrayDeque<FrameSlot> q = active.get();
                FrameSlot slot = (q != null && !q.isEmpty() && q.peek().param == p) ? q.pop() : null;
                if (q != null && q.isEmpty()) active.remove();

                HookBridge.CallFrame frame = slot != null
                        ? slot.frame
                        : new HookBridge.CallFrame(p.method != null ? p.method : target, p.thisObject, p.args);
                Throwable hostErr = getParamThrowable(p);
                if (hostErr != null) {
                    frame.setThrown(hostErr);
                } else {
                    frame.setNormalResult(p.getResult());
                }
                callback.invokeAfter(frame);
                if (frame.isReturnEarly()) {
                    if (frame.hasThrowable()) {
                        setParamThrowable(p, frame.getThrowable());
                    } else {
                        p.setResult(frame.getResult());
                    }
                }
            }
        };

        final XC_MethodHook.Unhook rawUnhook = XposedBridge.hookMethod(target, xcHook);
        return new HookBridge.Unhook() {
            @Override
            public void unhook() {
                if (rawUnhook != null && UNHOOK_METHOD != null) {
                    try { UNHOOK_METHOD.invoke(rawUnhook); } catch (Throwable ignored) {}
                }
            }
        };
    }

    private static Throwable getParamThrowable(XC_MethodHook.MethodHookParam p) {
        if (GET_THROWABLE == null) return null;
        try {
            Object t = GET_THROWABLE.invoke(p);
            return t instanceof Throwable ? (Throwable) t : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void setParamThrowable(XC_MethodHook.MethodHookParam p, Throwable t) {
        if (SET_THROWABLE != null) {
            try {
                SET_THROWABLE.invoke(p, t);
                return;
            } catch (Throwable ignored) {}
        }
        p.setResult(null);
    }
}
