package com.chekayo.feishuantirecall;

import android.content.pm.ApplicationInfo;

import java.lang.reflect.Executable;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;

/**
 * Direct regression test against the real compiled {@link FeishuKitModule}, {@link ModuleRuntime},
 * {@link Api102HookBackend}, and {@code api-102.0.0.aar} classes.
 */
public final class Api102BackendRegressionTest {
    private static int checks;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    public static String sampleTarget(String arg0, Integer arg1) {
        return arg0 + ":" + arg1;
    }

    static final class RecordedHook {
        String id;
        Executable target;
        XposedInterface.Hooker hooker;
        boolean unhooked;
    }

    static final class TestChain implements XposedInterface.Chain {
        final Executable executable;
        final Object receiver;
        final List<Object> initialArgs;
        final Object returnValue;
        final Throwable toThrow;
        int proceedNoArgCalls;
        int proceedWithArgsCalls;
        Object[] lastProceedArgs;

        TestChain(Executable executable, Object receiver, Object[] args, Object returnValue, Throwable toThrow) {
            this.executable = executable;
            this.receiver = receiver;
            this.initialArgs = Collections.unmodifiableList(Arrays.asList(args.clone()));
            this.returnValue = returnValue;
            this.toThrow = toThrow;
        }

        @Override public Executable getExecutable() { return executable; }
        @Override public Object getThisObject() { return receiver; }
        @Override public List<Object> getArgs() { return initialArgs; }
        @Override public Object getArg(int index) { return initialArgs.get(index); }

        @Override public Object proceed() throws Throwable {
            proceedNoArgCalls++;
            if (toThrow != null) throw toThrow;
            return returnValue;
        }

        @Override public Object proceed(Object[] args) throws Throwable {
            proceedWithArgsCalls++;
            lastProceedArgs = args;
            if (toThrow != null) throw toThrow;
            return returnValue;
        }

        @Override public Object proceedWith(Object thisObject) throws Throwable { return proceed(); }
        @Override public Object proceedWith(Object thisObject, Object[] args) throws Throwable { return proceed(args); }
    }

    public static void main(String[] args) throws Throwable {
        // 1. Verify flavor-generated ModuleBuild constants & DataViews update mirror routing
        check(ModuleBuild.VERSION.endsWith("-api102"),
                "api102 ModuleBuild.VERSION carries -api102 suffix: " + ModuleBuild.VERSION);
        check(ModuleBuild.VERSION_CODE > 1000,
                "api102 ModuleBuild.VERSION_CODE is 1000+base: " + ModuleBuild.VERSION_CODE);
        check(UpdateChecker.UPDATE_MIRRORS[0].endsWith("/version-api102.json"),
                "api102 UpdateChecker.UPDATE_MIRRORS routes to version-api102.json");

        // 2. Attach fake XposedInterface framework to real FeishuKitModule
        final Map<Executable, RecordedHook> installed = new HashMap<Executable, RecordedHook>();
        XposedInterface fakeFramework = (XposedInterface) Proxy.newProxyInstance(
                XposedInterface.class.getClassLoader(),
                new Class<?>[]{XposedInterface.class},
                new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method m, Object[] mArgs) {
                        String n = m.getName();
                        if ("getApiVersion".equals(n)) return Integer.valueOf(102);
                        if ("getFrameworkName".equals(n)) return "TestLibXposed";
                        if ("getFrameworkVersion".equals(n)) return "1.0";
                        if ("getFrameworkVersionCode".equals(n)) return Long.valueOf(102L);
                        if ("getFrameworkProperties".equals(n)) return Long.valueOf(0L);
                        if ("getModuleApplicationInfo".equals(n)) {
                            ApplicationInfo ai = new ApplicationInfo();
                            ai.sourceDir = "/data/app/com.chekayo.feishuantirecall/base.apk";
                            return ai;
                        }
                        if ("hook".equals(n)) {
                            final Executable target = (Executable) mArgs[0];
                            final RecordedHook rec = new RecordedHook();
                            rec.target = target;
                            return Proxy.newProxyInstance(
                                    XposedInterface.HookBuilder.class.getClassLoader(),
                                    new Class<?>[]{XposedInterface.HookBuilder.class},
                                    new InvocationHandler() {
                                        @Override public Object invoke(Object bp, Method bm, Object[] ba) {
                                            if ("setId".equals(bm.getName())) {
                                                rec.id = (String) ba[0];
                                                return bp;
                                            }
                                            if ("setPriority".equals(bm.getName()) || "setExceptionMode".equals(bm.getName())) {
                                                return bp;
                                            }
                                            if ("intercept".equals(bm.getName())) {
                                                rec.hooker = (XposedInterface.Hooker) ba[0];
                                                installed.put(target, rec);
                                                return new XposedInterface.HookHandle() {
                                                    @Override public Executable getExecutable() { return target; }
                                                    @Override public void unhook() { rec.unhooked = true; }
                                                    @Override public String getId() { return rec.id; }
                                                    @Override public XposedInterface.HookHandle replaceHook(XposedInterface.Hooker h) {
                                                        rec.hooker = h;
                                                        return this;
                                                    }
                                                };
                                            }
                                            return null;
                                        }
                                    });
                        }
                        return null;
                    }
                });

        FeishuKitModule module = new FeishuKitModule();
        module.attachFramework(fakeFramework, new Runnable() { @Override public void run() {} });
        ModuleLoadedParam loadedParam = new ModuleLoadedParam() {
            @Override public boolean isSystemServer() { return false; }
            @Override public String getProcessName() { return "com.ss.android.lark"; }
        };
        HookBridge.resetForTest();
        module.onModuleLoaded(loadedParam);

        check("api102".equals(HookBridge.getBackend().flavor()), "FeishuKitModule binds Api102HookBackend");
        check("/data/app/com.chekayo.feishuantirecall/base.apk".equals(AntiRecall.MODULE_PATH),
                "FeishuKitModule.onModuleLoaded populates AntiRecall.MODULE_PATH");
        check(!module.onHotReloading(null), "FeishuKitModule.onHotReloading fails closed");

        // 3. Test fast-path chain.proceed() vs mutated-args chain.proceed(Object[]) vs short-circuit vs after override
        Method sample = Api102BackendRegressionTest.class.getDeclaredMethod("sampleTarget", String.class, Integer.class);
        final boolean[] afterCalled = {false};
        HookBridge.hook(sample, "api102.test.sample", new HookBridge.Callback() {
            @Override protected void before(HookBridge.CallFrame f) {
                if ("SHORT".equals(f.args[0])) {
                    f.setResult("SHORT_CIRCUITED");
                    return;
                }
                if ("MUTATE".equals(f.args[0])) {
                    f.args[0] = "MUTATED_ARG";
                }
                f.setExtra("EXTRA_TOKEN");
            }
            @Override protected void after(HookBridge.CallFrame f) {
                afterCalled[0] = true;
                if ("EXTRA_TOKEN".equals(f.getExtra()) && "OVERRIDE_RET".equals(f.getResult())) {
                    f.setResult("OVERRIDDEN_BY_AFTER");
                }
            }
        });

        RecordedHook rec = installed.get(sample);
        check(rec != null && rec.id != null && rec.id.contains("api102.test.sample"),
                "Api102HookBackend registers deterministic hook ID with XposedInterface");

        // 3a. Non-mutated args -> calls chain.proceed() (no-arg)
        afterCalled[0] = false;
        TestChain c1 = new TestChain(sample, null, new Object[]{"KEEP", Integer.valueOf(1)}, "ORIG_RET", null);
        Object r1 = rec.hooker.intercept(c1);
        check("ORIG_RET".equals(r1) && c1.proceedNoArgCalls == 1 && c1.proceedWithArgsCalls == 0 && afterCalled[0],
                "unmodified args take fast-path chain.proceed() and run after()");

        // 3b. Mutated args -> calls chain.proceed(Object[]) with mutated array + after() overrides return
        afterCalled[0] = false;
        TestChain c2 = new TestChain(sample, null, new Object[]{"MUTATE", Integer.valueOf(2)}, "OVERRIDE_RET", null);
        Object r2 = rec.hooker.intercept(c2);
        check("OVERRIDDEN_BY_AFTER".equals(r2)
                        && c2.proceedNoArgCalls == 0
                        && c2.proceedWithArgsCalls == 1
                        && "MUTATED_ARG".equals(c2.lastProceedArgs[0])
                        && afterCalled[0],
                "mutated args invoke chain.proceed(newArgs) and preserve extra into after()");

        // 3c. Short-circuit in before() -> skips proceed() AND skips after()
        afterCalled[0] = false;
        TestChain c3 = new TestChain(sample, null, new Object[]{"SHORT", Integer.valueOf(3)}, "IGNORED", null);
        Object r3 = rec.hooker.intercept(c3);
        check("SHORT_CIRCUITED".equals(r3)
                        && c3.proceedNoArgCalls == 0
                        && c3.proceedWithArgsCalls == 0
                        && !afterCalled[0],
                "before() setResult short-circuits without calling proceed() or after()");

        // 4. KnCaptureHook exception survival on API 102 chain: if proceed() throws, CURRENT_KN is still restored!
        Method knTarget = Api102BackendRegressionTest.class.getDeclaredMethod("sampleTarget", String.class, Integer.class);
        HookBridge.resetForTest();
        installed.clear();
        HookBridge.hook(knTarget, "api102.test.kn", new AntiRecall.KnCaptureHook(knTarget));
        RecordedHook knRec = installed.get(knTarget);
        AntiRecall.CURRENT_KN.remove();
        RuntimeException boom = new RuntimeException("boom");
        TestChain c4 = new TestChain(knTarget, new Object(), new Object[]{"pkt", "cb"}, null, boom);
        boolean rethrown = false;
        try {
            knRec.hooker.intercept(c4);
        } catch (RuntimeException caught) {
            rethrown = (caught == boom);
        }
        check(rethrown && AntiRecall.CURRENT_KN.get() == null,
                "KnCaptureHook cleans up CURRENT_KN ThreadLocal even when API 102 chain.proceed() throws");

        System.out.println("PASS: " + checks + " real API 102 backend & FeishuKitModule checks");
    }
}
