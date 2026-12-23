package com.chekayo.feishuantirecall;

import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;

/** 消息下方时间：使用绑定模型的 create_time（秒），不解析相对日期文案。 */
final class MessageTimeDisplay {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<TextView, State> VIEWS = new WeakHashMap<TextView, State>();
    private static boolean changing;
    private static volatile boolean installed;
    private static volatile String installStatus = "未扫描";
    static String status() { return installStatus; }
    private static volatile int timeViewId;
    private static final Map<TextView, BlueprintOwner> BLUEPRINT_FORCED = new WeakHashMap<TextView, BlueprintOwner>();
    private static final class BlueprintOwner {
        final BlueprintTimeAccess access;
        final java.lang.ref.WeakReference<Object> block, layout;
        BlueprintOwner(BlueprintTimeAccess access, Object block, Object layout) {
            this.access = access; this.block = new java.lang.ref.WeakReference<Object>(block);
            this.layout = new java.lang.ref.WeakReference<Object>(layout);
        }
        void remove() { try { if (block.get() != null && layout.get() != null) access.remove(block.get(), layout.get()); } catch (Throwable ignored) { } }
    }
    private static boolean reportedTimeView, reportedBindingError;
    private static final java.util.Set<Method> SEEN_BINDINGS = new java.util.HashSet<Method>();
    private static final Map<Class<?>, Method[]> TIMESTAMPS =
            new java.util.concurrent.ConcurrentHashMap<Class<?>, Method[]>();
    private static final Map<Class<?>, Field> HOLDER_ROOT_FIELDS =
            new java.util.concurrent.ConcurrentHashMap<Class<?>, Field>();
    private static final Object NO_ROOT_SENTINEL = new Object();
    private static final Field NO_ROOT_FIELD = resolveNoRootField();
    private static Field resolveNoRootField() {
        try { return MessageTimeDisplay.class.getDeclaredField("NO_ROOT_SENTINEL"); }
        catch (Throwable t) { throw new AssertionError(t); }
    }
    private static java.io.File anchorFile;
    private static String anchorIdentity;
    private static volatile boolean anchorConfirmed;
    private static final class State extends MessageTimeLabel {
        State(long seconds, TextView tv) { super(seconds, tv); }
    }

    /** 扫描只在后台线程执行，避免枚举宿主消息渲染类阻塞首屏。 */
    static void install(final ClassLoader loader) {
        // 早期检查：如果已安装，直接返回，避免创建不必要的线程
        if (installed) return;

        HotReloadSafety.markThread("message-time-anchor");
        Thread scanner = new Thread(new Runnable() {
            @Override public void run() { scanAndInstall(loader); }
        }, "message-time-anchor");
        scanner.setDaemon(true);
        scanner.start();
    }

    private static synchronized void scanAndInstall(ClassLoader loader) {
        if (installed) return;
        try {
            // 等 Application 就绪，使用当前用户的真实私有目录和宿主版本。
            android.content.Context context = null;
            for (int attempt = 0; attempt < 120 && context == null; attempt++) {
                context = Config.appContextForSync();
                if (context == null) Thread.sleep(100);
            }
            if (context == null) throw new IllegalStateException("Application 尚未就绪，下次启动重试");
            // 时间 UI 只由主进程适配；后台消息进程不扫描也不触发重启。
            String process = AntiRecall.currentProcessName();
            if (!context.getPackageName().equals(process)) { installStatus = "后台进程无需时间锚点"; return; }
            java.io.File cache = new java.io.File(context.getFilesDir(), "feishukit/anchors/time.properties");
            Diag.setFilesDir(context.getFilesDir());
            android.content.pm.PackageInfo host = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            Diag.w("时间锚点: 初始化 pkg=" + context.getPackageName() + " version=" + host.versionName
                    + " code=" + host.versionCode + " process=" + process + " rule=" + AnchorCache.SCHEMA);
            String identity = AnchorCache.identity(context);
            anchorFile = cache;
            anchorIdentity = identity;
            Method cached = AnchorCache.load(cache, identity, loader);
            if (cached != null) {
                try {
                    if (!hasMessageIdentity(cached.getParameterTypes()[1])) throw new NoSuchMethodException("消息身份锚点失效");
                    resolveTimestamp(cached.getParameterTypes()[1]);
                } catch (Throwable invalid) {
                    Diag.w("时间锚点: 缓存能力校验失败，重新扫描 " + invalid);
                    cached = null;
                }
            }
            boolean blueprintInstalled = installBlueprint(loader);
            final java.util.List<Method> bindings;
            if (cached == null) {
                Diag.w("时间锚点: 开始后台扫描");
                long scanStart = android.os.SystemClock.elapsedRealtime();
                bindings = findBindings(loader);
                Diag.w("时间锚点: 扫描结束 candidates=" + bindings.size() + " elapsedMs="
                        + (android.os.SystemClock.elapsedRealtime() - scanStart));
                if (bindings.isEmpty() && !blueprintInstalled) throw new NoSuchMethodException("没有可用的时间绑定候选");
            } else {
                bindings = java.util.Collections.singletonList(cached);
            }
            java.util.HashSet<Method> dispatches = new java.util.HashSet<Method>();
            for (final Method binding : bindings) {
                final Method dispatch = MessageBindingEntry.resolve(binding);
                if (!dispatches.add(dispatch)) continue;
                if (dispatch != binding) Diag.w("时间锚点: 使用泛型分发入口 " + dispatch.toGenericString());
                RecallHooks.hook(dispatch, "message.time.bind." + binding.getDeclaringClass().getName() + binding.getName()
                        + java.util.Arrays.toString(binding.getParameterTypes()), new HookBridge.Callback() {
                    @Override protected void before(HookBridge.CallFrame p) { beforeBind(p.args[0]); }
                    @Override protected void after(HookBridge.CallFrame p) { afterBind(binding, p.args[0], p.args[1]); }
                });
            }
            ViewHookHub.addSetVisibilityListener(new ViewHookHub.SetVisibilityListener() {
                @Override public int beforeSetVisibility(View view, int visibility) {
                    if (!Config.messageTimeAlways || changing || Looper.myLooper() != Looper.getMainLooper()
                            || !(view instanceof TextView)) return visibility;
                    State state = VIEWS.get((TextView) view);
                    if (state == null) return visibility;
                    state.visibility = visibility;
                    return state.seconds > 0 ? View.VISIBLE : visibility;
                }
            });
            installTimeClick();
            installed = true;
            installStatus = "候选已安装 " + bindings.size() + "，等待 time_tv 验证";
            Diag.w("时间锚点: hook 已安装 candidates=" + bindings.size());
            HookBridge.log("[fucklark] 消息时间候选 hook 已安装: " + installStatus);
        } catch (Throwable t) {
            installStatus = "扫描失败: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            Diag.w("时间锚点: " + installStatus);
            HookBridge.log("[fucklark] 消息时间锚点扫描失败: " + installStatus);
        }
    }

    /**
     * 从消息渲染 block 包中扫描二参绑定方法，不依赖混淆类名/方法名。
     * 通过工厂泛型找到被混淆的 footer holder，再按绑定签名定位；运行时用 time_tv 确认。
     */
    static java.util.List<Method> findBindings(ClassLoader loader) throws Throwable {
        java.util.LinkedHashSet<String> names = new java.util.LinkedHashSet<String>();
        Class<?> base = Class.forName("dalvik.system.BaseDexClassLoader");
        Field pathList = base.getDeclaredField("pathList"); pathList.setAccessible(true);
        Object dexPathList = pathList.get(loader);
        Field elements = dexPathList.getClass().getDeclaredField("dexElements"); elements.setAccessible(true);
        for (Object element : (Object[]) elements.get(dexPathList)) {
            Field dexField = element.getClass().getDeclaredField("dexFile"); dexField.setAccessible(true);
            Object dex = dexField.get(element);
            if (dex == null) continue;
            java.util.Enumeration<?> entries = (java.util.Enumeration<?>) dex.getClass().getMethod("entries").invoke(dex);
            while (entries.hasMoreElements()) {
                String name = String.valueOf(entries.nextElement());
                if (name.startsWith("com.ss.android.lark.chat.chatwindow.biz.component.messagelist.render.block.factory."))
                    names.add(name);
            }
        }
        java.util.LinkedHashSet<Method> candidates = new java.util.LinkedHashSet<Method>();
        for (String name : names) try {
            Class<?> factory = Class.forName(name, false, loader);
            for (java.lang.reflect.Type contract : factory.getGenericInterfaces()) {
                if (!(contract instanceof java.lang.reflect.ParameterizedType)) continue;
                java.lang.reflect.Type[] parameters = ((java.lang.reflect.ParameterizedType) contract).getActualTypeArguments();
                if (parameters.length != 2) continue;
                java.lang.reflect.Type holderType = parameters[1];
                if (holderType instanceof java.lang.reflect.ParameterizedType)
                    holderType = ((java.lang.reflect.ParameterizedType) holderType).getRawType();
                if (!(holderType instanceof Class)) continue;
                Class<?> holder = (Class<?>) holderType, block = holder.getEnclosingClass();
                if (block == null) continue;
                int texts = 0;
                for (Class<?> type = holder; type != null; type = type.getSuperclass())
                    for (Field field : type.getDeclaredFields())
                        if (TextView.class.isAssignableFrom(field.getType())) texts++;
                if (texts == 0) continue;
                for (Method method : block.getDeclaredMethods()) {
                    Class<?>[] args = method.getParameterTypes(); int flags = method.getModifiers();
                    if (args.length == 2 && args[0] == holder && method.getReturnType() == void.class
                            && !method.isBridge() && !method.isSynthetic()
                            && !java.lang.reflect.Modifier.isPrivate(flags) && !java.lang.reflect.Modifier.isStatic(flags)
                            && hasMessageIdentity(args[1]) && hasTimestamp(args[1])) candidates.add(method);
                }
            }
        } catch (Throwable error) {
            Diag.w("时间锚点: 跳过工厂 " + name + " " + error);
        }
        Diag.w("时间锚点: 工厂扫描完成 factories=" + names.size() + " candidates=" + candidates.size());
        for (Method candidate : candidates) Diag.w("时间锚点: 候选 " + candidate.toGenericString());
        for (Method candidate : candidates) candidate.setAccessible(true);
        return new java.util.ArrayList<Method>(candidates);
    }

    private static boolean hasMessageIdentity(Class<?> model) {
        try {
            return model.getMethod("getId").getReturnType() == String.class
                    && model.getMethod("getChatId").getReturnType() == String.class;
        } catch (Throwable ignored) { return false; }
    }

    private static boolean hasTimestamp(Class<?> model) {
        if (findUniqueLongGetter(model) != null) return true;
        try {
            Method getMessage = model.getMethod("getMessage");
            return findUniqueLongGetter(getMessage.getReturnType()) != null;
        } catch (Throwable ignored) { return false; }
    }

    private static boolean isLongGetter(Method method) {
        return method.getParameterTypes().length == 0 && method.getReturnType() == long.class
                && !java.lang.reflect.Modifier.isStatic(method.getModifiers())
                && !method.isBridge() && !method.isSynthetic();
    }

    private static Method findUniqueLongGetter(Class<?> type) {
        try {
            Method conventional = type.getMethod("getCreateTime");
            if (isLongGetter(conventional)) return conventional;
        } catch (NoSuchMethodException ignored) { }
        // 混淆方法名随宿主构建变化：从消息身份接口唯一的无参 long getter
        // 反查模型实现，不维护方法名或宿主版本对照表。
        java.util.LinkedHashSet<Method> contracts = new java.util.LinkedHashSet<Method>();
        collectTimestampContracts(type, type, contracts, new java.util.HashSet<Class<?>>());
        if (contracts.size() == 1) return contracts.iterator().next();
        if (contracts.size() > 1) return null;
        Method found = null;
        for (Method method : type.getMethods()) {
            if (!isLongGetter(method) || method.getDeclaringClass() == Object.class) continue;
            if (found != null) return null;
            found = method;
        }
        return found;
    }

    private static void collectTimestampContracts(Class<?> model, Class<?> type,
            java.util.Set<Method> found, java.util.Set<Class<?>> visited) {
        if (type == null || !visited.add(type)) return;
        if (type.isInterface() && hasMessageIdentity(type)) {
            Method unique = null;
            int count = 0;
            for (Method method : type.getMethods()) {
                if (isLongGetter(method)) { unique = method; count++; }
            }
            if (count == 1) try {
                found.add(model.getMethod(unique.getName()));
            } catch (NoSuchMethodException ignored) { }
        }
        for (Class<?> contract : type.getInterfaces())
            collectTimestampContracts(model, contract, found, visited);
        collectTimestampContracts(model, type.getSuperclass(), found, visited);
    }

    private static void resolveTimestamp(Class<?> model) throws NoSuchMethodException {
        if (TIMESTAMPS.containsKey(model)) return;
        Method direct = findUniqueLongGetter(model);
        if (direct != null) {
            Diag.w("时间锚点: 消息时间 getter " + direct.toGenericString());
            TIMESTAMPS.put(model, new Method[] { null, direct });
            return;
        }
        Method wrappedMessageMethod = model.getMethod("getMessage");
        Method messageTimestampMethod = findUniqueLongGetter(wrappedMessageMethod.getReturnType());
        if (messageTimestampMethod == null) throw new NoSuchMethodException("消息时间 getter 不唯一");
        TIMESTAMPS.put(model, new Method[] { wrappedMessageMethod, messageTimestampMethod });
    }

    private static long timestamp(Object model) throws Throwable {
        resolveTimestamp(model.getClass());
        Method[] accessors = TIMESTAMPS.get(model.getClass());
        Object owner = accessors[0] == null ? model : accessors[0].invoke(model);
        return ((Number) accessors[1].invoke(owner)).longValue();
    }

    private static boolean installBlueprint(ClassLoader loader) {
        try {
            final BlueprintTimeAccess access = new BlueprintTimeAccess(loader);
            Method dispatch = access.binding;
            for (Method method : dispatch.getDeclaringClass().getDeclaredMethods()) {
                Class<?>[] args = method.getParameterTypes();
                if (method.isBridge() && method.isSynthetic() && args.length == 3 && args[2] == Object.class
                        && args[0] == dispatch.getParameterTypes()[0] && args[1] == dispatch.getParameterTypes()[1]) {
                    dispatch = method; break;
                }
            }
            RecallHooks.hook(dispatch, "message.time.blueprint", new HookBridge.Callback() {
                @Override protected void before(HookBridge.CallFrame p) {
                    try { TextView view = access.view(p.thisObject, p.args[1], false);
                        if (view != null) {
                            State state = VIEWS.remove(view);
                            if (state != null) restore(view, state);
                            BlueprintOwner previous = BLUEPRINT_FORCED.remove(view);
                            if (previous != null) previous.remove();
                        }
                    } catch (Throwable ignored) { }
                }
                @Override protected void after(HookBridge.CallFrame p) {
                    if (!Config.messageTimeAlways && !Config.messageTimeFormatting) return;
                    try {
                        long seconds = timestamp(p.args[2]);
                        if (seconds <= 0) return;
                        TextView view = access.view(p.thisObject, p.args[1], false);
                        boolean exists = view != null;
                        if (!exists && Config.messageTimeAlways) view = access.view(p.thisObject, p.args[1], true);
                        if (view == null) return;
                        State state = new State(seconds, view); VIEWS.put(view, state); apply(view, state);
                        if (!exists && Config.messageTimeAlways) BLUEPRINT_FORCED.put(view, new BlueprintOwner(access, p.thisObject, p.args[1]));
                        installStatus = "已命中 Blueprint 消息时间";
                        Diag.once("时间锚点: Blueprint 原生时间控件实际绑定成功");
                    } catch (Throwable error) { Diag.once("Blueprint 时间绑定失败: " + error.getClass().getSimpleName()); }
                }
            });
            Diag.w("时间锚点: Blueprint 时间入口已安装 " + dispatch.toGenericString());
            return true;
        } catch (Throwable error) { Diag.once("Blueprint 时间入口不可用: " + error.getClass().getSimpleName()); return false; }
    }

    private static TextView findTime(Object holder) {
        // The footer holder can retain an unrelated root/slot in its base class.
        // Prefer its actual time TextView, checked by resource identity, over that root.
        if (holder != null) for (Class<?> type = holder.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || !TextView.class.isAssignableFrom(field.getType())) continue;
                try {
                    field.setAccessible(true); TextView view = (TextView) field.get(holder);
                    if (view != null && "time_tv".equals(view.getResources().getResourceEntryName(view.getId()))) {
                        timeViewId = view.getId(); return view;
                    }
                } catch (Throwable ignored) { }
            }
        }
        View root = holderRoot(holder);
        if (root == null) return null;
        int id = timeViewId;
        if (id != 0) {
            View cached = root.findViewById(id);
            if (cached instanceof TextView) return (TextView) cached;
        }
        if (!(root instanceof android.view.ViewGroup)) return null;
        java.util.ArrayDeque<View> pending = new java.util.ArrayDeque<View>();
        pending.add(root);
        while (!pending.isEmpty()) {
            View view = pending.removeFirst();
            if (view instanceof TextView) {
                try {
                    if ("time_tv".equals(view.getResources().getResourceEntryName(view.getId()))) {
                        timeViewId = view.getId();
                        return (TextView) view;
                    }
                } catch (Throwable ignored) { }
            }
            if (view instanceof android.view.ViewGroup) {
                android.view.ViewGroup group = (android.view.ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) pending.add(group.getChildAt(i));
            }
        }
        return null;
    }

    private static View holderRoot(Object holder) {
        if (holder == null) return null;
        Class<?> holderClass = holder.getClass();
        Field cached = HOLDER_ROOT_FIELDS.get(holderClass);
        if (cached == NO_ROOT_FIELD) return null;
        if (cached != null) {
            try { return (View) cached.get(holder); }
            catch (Throwable ignored) { return null; }
        }
        java.util.ArrayList<Class<?>> hierarchy = new java.util.ArrayList<Class<?>>();
        for (Class<?> type = holderClass; type != null; type = type.getSuperclass()) hierarchy.add(0, type);
        boolean hasViewField = false;
        for (Class<?> type : hierarchy) {
            for (Field field : type.getDeclaredFields()) {
                if (!View.class.isAssignableFrom(field.getType())) continue;
                hasViewField = true;
                try {
                    field.setAccessible(true);
                    View view = (View) field.get(holder);
                    if (view != null) {
                        HOLDER_ROOT_FIELDS.put(holderClass, field);
                        return view;
                    }
                } catch (Throwable ignored) { }
            }
        }
        if (!hasViewField) HOLDER_ROOT_FIELDS.put(holderClass, NO_ROOT_FIELD);
        return null;
    }

    private static void beforeBind(Object holder) {
        TextView tv = findTime(holder);
        if (tv == null) return;
        State state = VIEWS.remove(tv);
        if (state != null) restore(tv, state);
    }

    private static void afterBind(Method binding, Object holder, Object model) {
        if (!Config.messageTimeAlways && !Config.messageTimeFormatting) return;
        try {
            TextView tv = findTime(holder);
            if (Config.diaglog && SEEN_BINDINGS.add(binding))
                Diag.w("时间锚点: 候选实际调用 " + binding.toGenericString() + " timeView=" + (tv != null));
            if (tv == null) return;
            long seconds = timestamp(model);
            if (seconds <= 0) return;
            confirmAnchor(binding);
            State state = new State(seconds, tv);
            VIEWS.put(tv, state);
            apply(tv, state);
            installStatus = "已命中 " + binding.getDeclaringClass().getName() + "." + binding.getName();
            if (!reportedTimeView && Config.diaglog) {
                reportedTimeView = true;
                Diag.w("时间锚点: 首次绑定 time_tv 成功 " + binding.toGenericString()
                        + " always=" + Config.messageTimeAlways + " formatting=" + Config.messageTimeFormatting);
            }
        } catch (Throwable t) {
            if (!reportedBindingError && Config.diaglog) {
                reportedBindingError = true;
                Diag.w("时间锚点: 首次绑定失败 " + t);
            }
        }
    }

    /** 只有实际找到 time_tv 并成功读取消息时间，才发布映射。磁盘写入留在后台。 */
    private static synchronized void confirmAnchor(final Method binding) {
        if (anchorConfirmed || anchorFile == null || anchorIdentity == null) return;
        anchorConfirmed = true;
        Thread writer = new Thread(new Runnable() {
            @Override public void run() {
                try { AnchorCache.save(anchorFile, anchorIdentity, binding); }
                catch (Throwable error) {
                    anchorConfirmed = false;
                    Diag.w("时间锚点: 保存已验证映射失败 " + error);
                }
            }
        }, "message-time-cache");
        writer.setDaemon(true);
        writer.start();
    }

    private static void apply(TextView tv, State state) {
        changing = true;
        try {
            state.apply(tv, Config.messageTimeAlways, Config.messageTimeFormatting, Config.messageTimePattern);
        } finally { changing = false; }
    }
    private static void restore(TextView tv, State state) {
        changing = true;
        try { state.restore(tv); }
        finally { changing = false; }
    }

    private static void installTimeClick() {
        try {
            RecallHooks.hook(View.class.getMethod("performClick"), "message.time.click", new HookBridge.Callback() {
                @Override protected void before(HookBridge.CallFrame p) {
                    if (changing || Looper.myLooper() != Looper.getMainLooper()
                            || !(p.thisObject instanceof TextView)) return;
                    TextView tv = (TextView) p.thisObject;
                    State state = VIEWS.get(tv);
                    if (state == null) return;
                    MessageTimeLabel.Click click = state.beforeClick(tv);
                    if (click != null) p.setExtra(click);
                    else if (!state.ownsText(tv)) { VIEWS.remove(tv); restore(tv, state); }
                }
                @Override protected void after(HookBridge.CallFrame p) {
                    if (Looper.myLooper() != Looper.getMainLooper()) return;
                    Object extra = p.getExtra();
                    if (!(extra instanceof MessageTimeLabel.Click) || !(p.thisObject instanceof TextView)) return;
                    MessageTimeLabel.Click before = (MessageTimeLabel.Click) extra;
                    TextView tv = (TextView) p.thisObject;
                    State state = VIEWS.get(tv);
                    if (state == null || state != before.owner) return;
                    changing = true;
                    try {
                        if (state.afterClick(tv, before, Config.messageTimeAlways,
                                Config.messageTimeFormatting, Config.messageTimePattern)) {
                            p.setResult(Boolean.TRUE);
                            Diag.once("消息时间点击切换已命中");
                        } else {
                            VIEWS.remove(tv);
                            state.restore(tv);
                        }
                    } finally { changing = false; }
                }
            });
            Diag.once("消息时间点击切换入口已安装");
        } catch (Throwable ignored) {
            Diag.w("消息时间点击入口不可用，保留时间显示");
        }
    }

    static void onConfigChanged() {
        MAIN.post(new Runnable() {
            @Override public void run() {
                if (!Config.messageTimeAlways) {
                    for (TextView view : new ArrayList<TextView>(BLUEPRINT_FORCED.keySet())) {
                        BlueprintOwner owner = BLUEPRINT_FORCED.remove(view); if (owner != null) owner.remove();
                        State state = VIEWS.remove(view); if (state != null && view != null) restore(view, state);
                    }
                }
                if (!Config.messageTimeAlways && !Config.messageTimeFormatting) {
                    for (TextView tv : new ArrayList<TextView>(VIEWS.keySet())) {
                        State state = VIEWS.get(tv);
                        if (tv != null && state != null) restore(tv, state);
                    }
                    VIEWS.clear();
                    return;
                }
                for (TextView tv : new ArrayList<TextView>(VIEWS.keySet())) {
                    State state = VIEWS.get(tv);
                    if (tv != null && state != null) apply(tv, state);
                }
            }
        });
    }
    private MessageTimeDisplay() {}
}
