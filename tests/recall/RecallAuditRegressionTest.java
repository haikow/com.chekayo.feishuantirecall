package com.chekayo.feishuantirecall;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.*;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Initialization, UI-thread IO, and dual-flavor HookBridge (Legacy API 82 + Modern Interceptor Chain)
 * probes using production installers and stores.
 */
public final class RecallAuditRegressionTest {
    static int checks, passportReads;
    static String uid = "1001";

    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    public interface Passport { String getUserId(); }

    public static final class ApiUtils {
        public static Passport getApi(Class<?> ignored) {
            passportReads++;
            return new Passport() { public String getUserId() { return uid; } };
        }
    }

    public static final class Info {
        final RecallBehaviorTest.Message message;
        Info(RecallBehaviorTest.Message message) { this.message = message; }
        public RecallBehaviorTest.Message getMessage() { return message; }
    }

    public static final class ThreadModel {
        public Info getMessageInfoById(String id) {
            RecallBehaviorTest.Message message = new RecallBehaviorTest.Message(); message.id = id;
            return new Info(message);
        }
        public String getChatId() { return "50"; }
        public void addReaction(String messageId, String reactionType) {}
        public void deleteReaction(String messageId, String reactionType) {}
    }

    public static final class CapturedClick {
        public RecallBehaviorTest.Message b;
        CapturedClick(RecallBehaviorTest.Message message) { b = message; }
    }

    static final class HostLoader extends ClassLoader {
        HostLoader() { super(RecallAuditRegressionTest.class.getClassLoader()); }
        @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
            if (name.equals("com.ss.android.lark.passport_api.IPassportApi")) return Passport.class;
            if (name.equals("com.ss.android.lark.utils.ApiUtils")) return ApiUtils.class;
            if (name.equals("com.ss.android.lark.chat.entity.message.MessageInfo")) return Info.class;
            if (name.equals("com.ss.android.lark.chat.entity.message.Message")) return RecallBehaviorTest.Message.class;
            if (name.equals("com.ss.android.lark.replyinthread.pages.normal.ReplyInThreadViewModel")) return ThreadModel.class;
            return super.loadClass(name);
        }
    }

    static RecallBehaviorTest.HookCall runLegacyXcHook(XC_MethodHook hook, Object receiver, Object[] args, Object originalResult) throws Throwable {
        RecallBehaviorTest.HookCall call = new RecallBehaviorTest.HookCall();
        XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
        param.thisObject = receiver;
        param.args = args == null ? new Object[0] : args;
        hook.invokeBefore(param);
        if (!param.returnEarly) {
            call.proceedCount = 1;
            param.setResult(originalResult);
            param.returnEarly = false;
            hook.invokeAfter(param);
        }
        call.result = param.getResult();
        return call;
    }

    /** Simulates API 102 around-interceptor Chain execution against HookBridge.Callback. */
    static final class SimulatedApi102Backend implements HookBridge.Backend {
        final Map<Member, HookBridge.Callback> hooks = new ConcurrentHashMap<Member, HookBridge.Callback>();
        @Override public String flavor() { return "api102-sim"; }
        @Override public void log(int priority, String tag, String message, Throwable t) {}
        @Override public HookBridge.Unhook installHook(final Member target, String key, String id, HookBridge.Callback cb) {
            hooks.put(target, cb);
            return new HookBridge.Unhook() {
                @Override public void unhook() { hooks.remove(target); }
            };
        }
        RecallBehaviorTest.HookCall invokeChain(Member target, Object receiver, Object[] args, Object originalResult) throws Throwable {
            HookBridge.Callback cb = hooks.get(target);
            RecallBehaviorTest.HookCall call = new RecallBehaviorTest.HookCall();
            Object[] rawArgs = args == null ? new Object[0] : args.clone();
            HookBridge.CallFrame frame = new HookBridge.CallFrame(target, receiver, rawArgs);
            call.frame = frame;
            cb.invokeBefore(frame);
            if (frame.isReturnEarly()) {
                if (frame.hasThrowable()) throw frame.getThrowable();
                call.result = frame.getResult();
                return call;
            }
            call.proceedCount = 1;
            frame.setNormalResult(originalResult);
            cb.invokeAfter(frame);
            if (frame.hasThrowable()) throw frame.getThrowable();
            call.result = frame.getResult();
            return call;
        }
    }

    static void startupAndThreadLegacyBackend() throws Throwable {
        XposedBridge.clearHooks();
        HookBridge.resetForTest();
        RecallMessages.resetHooksForTest();
        HookBridge.setBackend(LegacyHookBackend.INSTANCE);
        passportReads = 0;
        uid = "1001";

        HostLoader loader = new HostLoader();
        RecallMessages.accountReader = null;
        RecallMessages.applicationReady = false;
        File markerDir = new File("build/recall-audit-marks-" + System.nanoTime());
        RecallMessages.markerStore = new RecallMarkStore(markerDir);
        String prevModulePath = AntiRecall.MODULE_PATH;
        boolean prevNativeStarted = AntiRecall.NATIVE_STARTED;
        try {
            AntiRecall.MODULE_PATH = null;
            AntiRecall.NATIVE_STARTED = false;
            AntiRecall.installRecall(loader);
            check(RecallMessages.accountReader != null, "identity installed before native loading");
            check(passportReads == 0, "native failure does not initialize Passport prematurely");
            check(RecallMessages.account().isEmpty() && passportReads == 0, "Application readiness gate retained");

            RecallMessages.applicationReady = true;
            Config.antirecall = true;
            AntiRecall.TAMPER = 1;
            RecallBehaviorTest.Message other = new RecallBehaviorTest.Message(); other.id = "60";
            Object content = other.content;
            RecallMessages.prepare(other);
            Method contentGetter = RecallBehaviorTest.Message.class.getMethod("getContent");
            XC_MethodHook contentHook = XposedBridge.HOOKS.get(contentGetter);
            check(contentHook != null, "dynamic message content getter hook installed on first model (legacy)");
            other.recall();
            RecallBehaviorTest.HookCall getterCall = runLegacyXcHook(contentHook, other, new Object[0], other.getContent());
            check(getterCall.result == content && other.content == content && !other.isRecalled(),
                    "real installation keeps Java fallback alive after native failure (legacy)");

            RecallBehaviorTest.Message self = new RecallBehaviorTest.Message();
            self.id = "61"; self.sender = uid; self.self = true;
            RecallMessages.prepare(self); self.recall(); RecallMessages.prepare(self);
            check(self.content == null && self.isRecalled(), "fallback still allows self recall");

            for (String name : new String[]{"addReaction", "deleteReaction"}) {
                Method method = ThreadModel.class.getMethod(name, String.class, String.class);
                XC_MethodHook hook = XposedBridge.HOOKS.get(method);
                check(hook != null, "thread entry installed despite native failure: " + name);
                ThreadModel receiver = new ThreadModel();
                RecallBehaviorTest.HookCall normal = runLegacyXcHook(hook, receiver, new Object[]{"70", "60"}, null);
                check(normal.proceedCount == 1, "ordinary thread reaction proceeds once; reactionType is not messageId");
                RecallBehaviorTest.HookCall recalled = runLegacyXcHook(hook, receiver, new Object[]{"60", "OK"}, null);
                check(recalled.proceedCount == 0, "thread reaction blocks before request and read receipt side effects");
                uid = "3003";
                RecallBehaviorTest.HookCall switched = runLegacyXcHook(hook, receiver, new Object[]{"60", "OK"}, null);
                check(switched.proceedCount == 1, "thread reaction account isolation");
                uid = "1001";
            }

            RecallTranslationUi.CapturedTarget target = new RecallTranslationUi.CapturedTarget(CapturedClick.class.getField("b"));
            check(target.blocked(new CapturedClick(other), Arrays.<Object>asList(new Object())),
                    "thread translation stale click uses captured model, not recycled anchor");
            check(!target.blocked(new CapturedClick(self), Collections.emptyList()),
                    "ordinary thread translation click unaffected");
        } finally {
            AntiRecall.MODULE_PATH = prevModulePath;
            AntiRecall.NATIVE_STARTED = prevNativeStarted;
            RecallMessages.markerStore.closeForTest();
            RecallBehaviorTest.deleteTree(markerDir);
        }
    }

    static void startupAndBridgeParityApi102() throws Throwable {
        HookBridge.resetForTest();
        RecallMessages.resetHooksForTest();
        SimulatedApi102Backend api102 = new SimulatedApi102Backend();
        HookBridge.setBackend(api102);
        uid = "1001";

        HostLoader loader = new HostLoader();
        File markerDir = new File("build/recall-audit-api102-" + System.nanoTime());
        RecallMessages.markerStore = new RecallMarkStore(markerDir);
        String prevModulePath = AntiRecall.MODULE_PATH;
        boolean prevNativeStarted = AntiRecall.NATIVE_STARTED;
        try {
            AntiRecall.MODULE_PATH = null;
            AntiRecall.NATIVE_STARTED = false;
            AntiRecall.installRecall(loader);
            RecallMessages.applicationReady = true;
            Config.antirecall = true;

            RecallBehaviorTest.Message other = new RecallBehaviorTest.Message(); other.id = "88";
            Object content = other.content;
            RecallMessages.prepare(other);
            Method contentGetter = RecallBehaviorTest.Message.class.getMethod("getContent");
            check(api102.hooks.containsKey(contentGetter), "api102 backend installs dynamic content getter hook");
            other.recall();
            RecallBehaviorTest.HookCall getterCall = api102.invokeChain(contentGetter, other, new Object[0], other.getContent());
            check(getterCall.result == content && !other.isRecalled(), "api102 chain restores recalled message identically");

            Method addReaction = ThreadModel.class.getMethod("addReaction", String.class, String.class);
            ThreadModel receiver = new ThreadModel();
            RecallBehaviorTest.HookCall blocked = api102.invokeChain(addReaction, receiver, new Object[]{"88", "OK"}, null);
            check(blocked.proceedCount == 0, "api102 chain short-circuits blocked reaction");

            // Verify HookBridge idempotency and ID conflict detection (Audit F5)
            Method m1 = Object.class.getMethod("toString");
            Method m2 = Object.class.getMethod("hashCode");
            HookBridge.Callback noop = new HookBridge.Callback() {};
            check(HookBridge.hook(m1, "test.idempotent", noop), "first HookBridge install returns true");
            check(!HookBridge.hook(m1, "test.idempotent", noop), "duplicate HookBridge install returns false without error");
            boolean conflictCaught = false;
            try {
                HookBridge.hook(m2, "test.idempotent", noop);
            } catch (IllegalStateException expected) {
                conflictCaught = true;
            }
            check(conflictCaught, "HookBridge detects logicalId target conflict (Audit F5)");
        } finally {
            AntiRecall.MODULE_PATH = prevModulePath;
            AntiRecall.NATIVE_STARTED = prevNativeStarted;
            RecallMessages.markerStore.closeForTest();
            RecallBehaviorTest.deleteTree(markerDir);
        }
    }

    static final class Disk implements RecallMarkStore.Disk {
        final CountDownLatch reading = new CountDownLatch(1), release = new CountDownLatch(1);
        final Thread caller = Thread.currentThread();
        volatile boolean wrongThread;
        volatile int writes;
        volatile boolean failWrite;
        Set<String> saved = new HashSet<String>();
        public String[] accounts(File dir) { wrongThread |= Thread.currentThread() == caller; return new String[]{"1001"}; }
        public Set<String> read(File dir, String account) throws IOException {
            wrongThread |= Thread.currentThread() == caller;
            reading.countDown();
            try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test read timeout"); }
            catch (InterruptedException e) { throw new IOException(e); }
            return new HashSet<String>(Arrays.asList("50:1"));
        }
        public void write(File dir, String account, Set<String> marks) throws IOException {
            wrongThread |= Thread.currentThread() == caller; writes++;
            if (failWrite) { failWrite = false; throw new IOException("synthetic disk failure"); }
            saved = marks;
        }
    }

    static void asynchronousStore() throws Exception {
        Disk disk = new Disk();
        RecallMarkStore store = new RecallMarkStore(new File("unused-test-disk"), disk);
        check(disk.reading.await(5, TimeUnit.SECONDS), "background load started");
        try {
            check(!store.contains("1001", "50", "1"), "query returns immediately while disk load is blocked");
            for (int i = 2; i <= 501; i++) {
                store.add("1001", "50", String.valueOf(i));
                if (!store.contains("1001", "50", String.valueOf(i)) || !store.containsMessage("1001", String.valueOf(i)))
                    throw new AssertionError("mark not immediately visible");
            }
            check(disk.writes == 0 && !disk.wrongThread, "500 hot-path marks do not read/write disk on caller thread");
        } finally { disk.release.countDown(); }
        store.awaitIdle();
        check(store.contains("1001", "50", "1"), "async load merged with new memory marks");
        check(disk.saved.size() == 501, "flush preserves preexisting and newly added marks");
        check(disk.writes == 1 && !disk.wrongThread, "batch coalesced into one background write");
        disk.failWrite = true; store.add("1001", "50", "502"); store.awaitIdle();
        check(store.contains("1001", "50", "502"), "disk error keeps memory state");
        store.awaitIdle();
        check(disk.saved.size() == 502, "failed write retried without dropping earlier marks");
        check(!store.contains("2002", "50", "502") && !store.contains("1001", "51", "502"),
                "async index account/chat isolation");
        store.closeForTest();
    }

    public static void main(String[] args) throws Throwable {
        startupAndThreadLegacyBackend();
        startupAndBridgeParityApi102();
        asynchronousStore();
        System.out.println("PASS: " + checks + " recall audit & dual-bridge regression checks");
    }
}
