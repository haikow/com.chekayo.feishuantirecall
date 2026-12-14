package com.chekayo.feishuantirecall;

import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 框架中立 Hook 与日志桥接中心（单主干双构建变体共用）：
 * - 公共业务代码（app/src/main/java）只依赖本类与 {@link Reflect}，零 de.robv / 零 io.github.libxposed 引用；
 * - legacy 变体由 LegacyHookBackend 映射到 XposedBridge + XC_MethodHook（API 82）；
 * - api102 变体由 Api102HookBackend 映射到 libxposed XposedInterface 拦截器链（API 102）；
 * - 统一提供 process + package + ClassLoader identity + logicalId 幂等防重复安装与 ID 冲突检测（审计 F5）。
 */
public final class HookBridge {

    public static final String LOG_TAG = "FeishuKit";

    private static final ConcurrentHashMap<String, InstalledHook> REGISTRY =
            new ConcurrentHashMap<String, InstalledHook>();
    private static final Object INSTALL_LOCK = new Object();
    private static final AtomicLong AUTO_SEQ = new AtomicLong(0);

    private static volatile Backend sBackend;
    private static volatile String sProcessName = "";
    private static volatile String sModuleApkPath;
    private static volatile String sPackageName = "";
    private static volatile ClassLoader sClassLoader;

    private HookBridge() {}

    public interface Unhook {
        void unhook();
    }

    public interface Backend {
        String flavor();
        void log(int priority, String tag, String message, Throwable t);
        Unhook installHook(Member target, String registryKey, String logicalId, Callback callback);
    }

    /** 单次被 Hook 方法/构造器调用的上下文帧（同一次调用在 before 与 after 中传入同一实例）。 */
    public static final class CallFrame {
        public final Member method;
        public final Object thisObject;
        public final Object[] args;

        private Object result;
        private Throwable throwable;
        private boolean returnEarly;
        private Object extra;

        public CallFrame(Member method, Object thisObject, Object[] args) {
            this.method = method;
            this.thisObject = thisObject;
            this.args = args != null ? args : new Object[0];
        }

        public Object getResult() { return result; }

        /**
         * 在 before 中调用表示短路原方法并直接返回 result（不再执行本回调的 after）；
         * 在 after 中调用表示替换返回值为 result（并清除原方法抛出的异常）。
         */
        public void setResult(Object result) {
            this.result = result;
            this.throwable = null;
            this.returnEarly = true;
        }

        public Throwable getThrowable() { return throwable; }

        public boolean hasThrowable() { return throwable != null; }

        public void setThrowable(Throwable t) {
            this.throwable = t;
            this.result = null;
            this.returnEarly = true;
        }

        public boolean isReturnEarly() { return returnEarly; }

        /** 供后端在原方法正常返回后、调用 after 前写入返回值。 */
        public void setNormalResult(Object result) {
            this.result = result;
            this.throwable = null;
            this.returnEarly = false;
        }

        /** 供后端在原方法抛异常后、调用 after 前写入异常。 */
        public void setThrown(Throwable t) {
            this.throwable = t;
            this.result = null;
            this.returnEarly = false;
        }

        /** 同一次调用跨 before → after 传递附加状态（无需外部 WeakHashMap）。 */
        public void setExtra(Object extra) { this.extra = extra; }

        public Object getExtra() { return extra; }
    }

    /** 框架中立的 before / after 回调基类。 */
    public static abstract class Callback {
        protected void before(CallFrame frame) throws Throwable {}
        protected void after(CallFrame frame) throws Throwable {}

        public final void invokeBefore(CallFrame frame) throws Throwable { before(frame); }
        public final void invokeAfter(CallFrame frame) throws Throwable { after(frame); }
    }

    public static final class InstalledHook {
        private final String registryKey;
        private final String logicalId;
        private final Member target;
        private final String signature;
        private final long installedAtMillis;
        private volatile Unhook handle;

        InstalledHook(String registryKey, String logicalId, Member target, Unhook handle) {
            this.registryKey = registryKey;
            this.logicalId = logicalId;
            this.target = target;
            this.signature = sig(target);
            this.installedAtMillis = System.currentTimeMillis();
            this.handle = handle;
        }

        public String getRegistryKey() { return registryKey; }
        public String getLogicalId() { return logicalId; }
        public Member getTarget() { return target; }
        public String getSignature() { return signature; }
        public long getInstalledAtMillis() { return installedAtMillis; }

        public synchronized void unhook() {
            Unhook h = handle;
            if (h == null) return;
            handle = null;
            REGISTRY.remove(registryKey, this);
            try { h.unhook(); }
            catch (Throwable t) { log("HookBridge: unhook failed " + logicalId, t); }
        }
    }

    public static void setBackend(Backend backend) {
        sBackend = backend;
    }

    public static Backend getBackend() {
        return sBackend;
    }

    public static void setProcessContext(String processName, String moduleApkPath) {
        if (processName != null && !processName.isEmpty()) sProcessName = processName;
        if (moduleApkPath != null && !moduleApkPath.isEmpty()) sModuleApkPath = moduleApkPath;
    }

    public static void setTargetPackage(String packageName, ClassLoader classLoader) {
        sPackageName = packageName != null ? packageName : "";
        sClassLoader = classLoader;
    }

    public static String getProcessName() { return sProcessName; }
    public static String getModuleApkPath() { return sModuleApkPath; }
    public static String getPackageName() { return sPackageName; }
    public static ClassLoader getClassLoader() { return sClassLoader; }

    /** 仅供 JVM 单元测试重置状态。 */
    static void resetForTest() {
        synchronized (INSTALL_LOCK) {
            REGISTRY.clear();
        }
    }

    // ── 统一日志 ────────────────────────────────────────────────────────

    public static void log(String message) {
        log(Log.INFO, message, null);
    }

    public static void log(String message, Throwable t) {
        log(Log.INFO, message, t);
    }

    public static void log(int priority, String message, Throwable t) {
        if (message == null && t == null) return;
        Backend b = sBackend;
        if (b == null) return;
        try {
            b.log(priority, LOG_TAG, message != null ? message : "", t);
        } catch (Throwable ignored) {}
    }

    // ── 核心 Hook 注册与登记 ───────────────────────────────────────────

    /**
     * 按显式 logicalId 安装幂等 Hook：
     * - 同一 process+package+ClassLoader+logicalId 且目标 Member 相同 → 跳过重复安装并返回 false；
     * - 同键但目标 Member 不同 → 抛 IllegalStateException 暴露 ID 冲突（审计 F5）；
     * - 首次安装成功返回 true。
     */
    public static boolean hook(Member target, String logicalId, Callback callback) {
        if (target == null) throw new IllegalArgumentException("HookBridge.hook: target is null (" + logicalId + ")");
        if (callback == null) throw new IllegalArgumentException("HookBridge.hook: callback is null (" + logicalId + ")");
        Backend b = sBackend;
        if (b == null) {
            throw new IllegalStateException("HookBridge.hook before backend bound: " + logicalId);
        }
        final String id = (logicalId == null || logicalId.isEmpty())
                ? ("auto." + sig(target) + "#" + AUTO_SEQ.incrementAndGet())
                : logicalId;
        final String key = dedupeKey(id);
        synchronized (INSTALL_LOCK) {
            InstalledHook prev = REGISTRY.get(key);
            if (prev != null) {
                if (!prev.getTarget().equals(target)) {
                    throw new IllegalStateException("HookBridge: id conflict " + id
                            + " already bound to " + prev.getSignature()
                            + ", refusing " + sig(target));
                }
                return false;
            }
            HotReloadSafety.markJavaHook("installed-java-hooks");
            Unhook handle = b.installHook(target, key, id, callback);
            InstalledHook rec = new InstalledHook(key, id, target, handle);
            REGISTRY.put(key, rec);
            return true;
        }
    }

    /** 自动分配唯一 logicalId 的便捷重载。 */
    public static boolean hook(Member target, Callback callback) {
        return hook(target, null, callback);
    }

    public static boolean isInstalled(String logicalId) {
        if (logicalId == null || logicalId.isEmpty()) return false;
        return REGISTRY.containsKey(dedupeKey(logicalId));
    }

    public static List<InstalledHook> snapshot() {
        return new ArrayList<InstalledHook>(REGISTRY.values());
    }

    // ── 便捷查找并安装重载 ─────────────────────────────────────────────

    public static boolean hookMethod(Class<?> clazz, String methodName, Class<?>[] parameterTypes,
                                     String logicalId, Callback callback) {
        try {
            Method m = Reflect.findMethodExact(clazz, methodName, parameterTypes);
            return hook(m, logicalId, callback);
        } catch (NoSuchMethodException e) {
            NoSuchMethodError err = new NoSuchMethodError("HookBridge.hookMethod: " + e.getMessage()
                    + " (id=" + logicalId + ")");
            err.initCause(e);
            throw err;
        }
    }

    public static boolean findAndHookMethod(String className, ClassLoader classLoader, String methodName,
                                            Class<?>[] parameterTypes, String logicalId, Callback callback) {
        return hookMethod(Reflect.findClass(className, classLoader), methodName, parameterTypes, logicalId, callback);
    }

    public static int hookAllMethods(Class<?> clazz, String methodName,
                                     String logicalIdPrefix, Callback callback) {
        List<Method> found = Reflect.findDeclaredMethods(clazz, methodName);
        int count = 0;
        String prefix = (logicalIdPrefix == null || logicalIdPrefix.isEmpty())
                ? ("allm." + clazz.getName() + "#" + methodName)
                : logicalIdPrefix;
        for (int i = 0; i < found.size(); i++) {
            if (hook(found.get(i), prefix + "#" + i, callback)) count++;
        }
        return count;
    }

    public static int hookAllConstructors(Class<?> clazz, String logicalIdPrefix, Callback callback) {
        List<Constructor<?>> found = Reflect.findDeclaredConstructors(clazz);
        int count = 0;
        String prefix = (logicalIdPrefix == null || logicalIdPrefix.isEmpty())
                ? ("allc." + clazz.getName())
                : logicalIdPrefix;
        for (int i = 0; i < found.size(); i++) {
            if (hook(found.get(i), prefix + "#" + i, callback)) count++;
        }
        return count;
    }

    private static String dedupeKey(String logicalId) {
        ClassLoader cl = sClassLoader;
        return sProcessName + "|" + sPackageName + "|" + System.identityHashCode(cl) + "|" + logicalId;
    }

    public static String sig(Member e) {
        StringBuilder sb = new StringBuilder(e.getDeclaringClass().getName()).append('#');
        Class<?>[] ps;
        if (e instanceof Method) {
            sb.append(((Method) e).getName());
            ps = ((Method) e).getParameterTypes();
        } else if (e instanceof Constructor) {
            sb.append("<init>");
            ps = ((Constructor<?>) e).getParameterTypes();
        } else {
            sb.append(e.getName());
            ps = new Class<?>[0];
        }
        sb.append('(');
        for (int i = 0; i < ps.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(ps[i].getName());
        }
        return sb.append(')').toString();
    }
}
