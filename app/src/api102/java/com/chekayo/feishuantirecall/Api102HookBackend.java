package com.chekayo.feishuantirecall;

import java.lang.reflect.Executable;
import java.lang.reflect.Member;

import io.github.libxposed.api.XposedInterface;

/**
 * libxposed API 102 后端实现：仅在 api102 变体中参与编译打包。
 * 将中立的 {@link HookBridge.Callback} 映射到 {@code module.hook(executable).setId(key).intercept(hooker)}。
 */
public final class Api102HookBackend implements HookBridge.Backend {

    public static final Api102HookBackend INSTANCE = new Api102HookBackend();

    private Api102HookBackend() {}

    @Override
    public String flavor() {
        return "api102";
    }

    @Override
    public void log(int priority, String tag, String message, Throwable t) {
        XposedInterface m = ModuleRuntime.module();
        if (m == null) return;
        try {
            if (t == null) {
                m.log(priority, tag, message != null ? message : "");
            } else {
                m.log(priority, tag, message != null ? message : "", t);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public HookBridge.Unhook installHook(final Member target, final String registryKey,
                                         final String logicalId, final HookBridge.Callback callback) {
        if (!(target instanceof Executable)) {
            throw new IllegalArgumentException("Api102HookBackend requires Executable, got: " + target);
        }
        final Executable exec = (Executable) target;
        XposedInterface module = ModuleRuntime.module();
        if (module == null) {
            throw new IllegalStateException("Api102HookBackend.installHook before ModuleRuntime.bind: " + logicalId);
        }
        final XposedInterface.HookHandle handle = module.hook(exec)
                .setId(registryKey)
                .intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object[] rawArgs = chain.getArgs().toArray();
                        Object[] snapshot = rawArgs.clone();
                        HookBridge.CallFrame frame = new HookBridge.CallFrame(exec, chain.getThisObject(), rawArgs);
                        callback.invokeBefore(frame);
                        if (frame.isReturnEarly()) {
                            if (frame.hasThrowable()) throw frame.getThrowable();
                            return frame.getResult();
                        }
                        boolean argsMutated = false;
                        for (int i = 0; i < rawArgs.length; i++) {
                            if (rawArgs[i] != snapshot[i]) {
                                argsMutated = true;
                                break;
                            }
                        }
                        try {
                            Object res = argsMutated ? chain.proceed(rawArgs) : chain.proceed();
                            frame.setNormalResult(res);
                        } catch (Throwable t) {
                            frame.setThrown(t);
                        }
                        callback.invokeAfter(frame);
                        if (frame.hasThrowable()) throw frame.getThrowable();
                        return frame.getResult();
                    }
                });
        return new HookBridge.Unhook() {
            @Override
            public void unhook() {
                if (handle != null) handle.unhook();
            }
        };
    }
}
