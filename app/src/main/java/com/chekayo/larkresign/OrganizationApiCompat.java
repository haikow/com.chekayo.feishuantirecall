package com.chekayo.larkresign;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** SDK 兼容性判定只依赖公开协议语义；多个候选时拒绝猜测。 */
public final class OrganizationApiCompat {
    private OrganizationApiCompat() { }

    public static Object constant(Class<?> type, String name) throws Exception {
        Field field = type.getField(name);
        if (!Modifier.isStatic(field.getModifiers()) || !type.isAssignableFrom(field.getType()))
            throw new NoSuchFieldException("SDK constant shape mismatch");
        Object value = field.get(null);
        if (!type.isInstance(value)) throw new NoSuchFieldException("SDK constant unavailable");
        return value;
    }

    static Method setter(Class<?> type, String name, Object value) throws Exception {
        Method hit = findSetter(type, name, value);
        if (hit == null) throw new NoSuchMethodException("SDK setter unavailable: " + name);
        return hit;
    }

    private static Method findSetter(Class<?> type, String name, Object value) throws NoSuchMethodException {
        Method hit = null;
        for (Method method : type.getMethods()) {
            if (!method.getName().equals(name) || Modifier.isStatic(method.getModifiers())
                    || method.isBridge() || method.isSynthetic() || method.getParameterTypes().length != 1) continue;
            Class<?> parameter = wrap(method.getParameterTypes()[0]);
            if (value == null || parameter.isInstance(value)) {
                if (hit != null) throw new NoSuchMethodException("Ambiguous SDK setter");
                hit = method;
            }
        }
        return hit;
    }

    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Field>> BUILDER_FIELDS =
            new ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Field>>();
    private static final ConcurrentHashMap<Class<?>, SdkBinding> SDK_BINDINGS = new ConcurrentHashMap<>();

    public static SdkBinding sdk(ClassLoader loader) throws Exception {
        Class<?> sender = loader.loadClass("com.ss.android.lark.sdk.SdkSender");
        SdkBinding binding = SDK_BINDINGS.get(sender);
        if (binding != null) return binding;
        binding = resolveSdk(sender, loader.loadClass("com.bytedance.lark.pb.basic.v1.Command"),
                loader.loadClass("com.squareup.wire.Message$Builder"));
        SdkBinding existing = SDK_BINDINGS.putIfAbsent(sender, binding);
        return existing == null ? binding : existing;
    }

    public static SdkBinding resolveSdk(Class<?> sender, Class<?> command, Class<?> builder) throws NoSuchMethodException {
        SdkBinding named = null;
        SdkBinding structural = null;
        boolean ambiguous = false;
        for (Method candidate : sender.getDeclaredMethods()) {
            Class<?>[] p = candidate.getParameterTypes();
            if (!Modifier.isStatic(candidate.getModifiers()) || candidate.isSynthetic() || p.length != 4
                    || p[0] != command || p[1] != builder || !p[2].isInterface() || !p[3].isInterface()) continue;
            Method success = callbackMethod(p[2], true);
            Method error = callbackMethod(p[2], false);
            Method parser = parserMethod(p[3]);
            if (success == null || error == null || success.equals(error) || parser == null) continue;
            SdkBinding binding = new SdkBinding(candidate, success, error, parser);
            if ("asynSendRequestNonWrap".equals(candidate.getName())) {
                if (named != null) throw new NoSuchMethodException("Ambiguous named SDK sender");
                named = binding;
            } else if (candidate.getReturnType() == void.class) {
                ambiguous |= structural != null;
                structural = binding;
            }
        }
        if (named != null) return named;
        if (structural == null || ambiguous) throw new NoSuchMethodException("SDK sender is missing or ambiguous");
        return structural;
    }

    private static Method callbackMethod(Class<?> type, boolean success) {
        String name = success ? "onSuccess" : "onError";
        Method structural = null;
        boolean ambiguous = false;
        for (Method method : type.getMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (!Modifier.isAbstract(method.getModifiers()) || method.isBridge() || method.isSynthetic()
                    || method.getReturnType() != void.class || p.length != 1 || p[0].isPrimitive()) continue;
            if (name.equals(method.getName())) return method;
            if (success ? p[0] == Object.class : hasErrorCode(p[0])) {
                ambiguous |= structural != null;
                structural = method;
            }
        }
        return ambiguous ? null : structural;
    }

    private static boolean hasErrorCode(Class<?> type) {
        try {
            return Number.class.isAssignableFrom(wrap(type.getMethod("getErrorCode").getReturnType()));
        } catch (NoSuchMethodException ignored) { return false; }
    }

    private static Method parserMethod(Class<?> type) {
        Method result = null;
        for (Method method : type.getMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (!Modifier.isAbstract(method.getModifiers()) || method.isBridge() || method.isSynthetic()
                    || method.getReturnType().isPrimitive() || p.length != 1 || p[0] != byte[].class) continue;
            if (result != null) return null;
            result = method;
        }
        return result;
    }

    public static final class SdkBinding {
        private final Method sender;
        private final Method success;
        private final Method error;
        private final Method parser;
        private final Class<?>[] signature;

        private SdkBinding(Method sender, Method success, Method error, Method parser) {
            this.sender = sender;
            this.success = success;
            this.error = error;
            this.parser = parser;
            this.signature = sender.getParameterTypes();
            sender.setAccessible(true);
        }

        public Object command(String name) throws Exception { return constant(signature[0], name); }
        public Class<?> callbackType() { return signature[2]; }
        public boolean isSuccess(Method method) { return success.getName().equals(method.getName()); }
        public boolean isError(Method method) { return error.getName().equals(method.getName()); }

        public Object parser(final Class<?> response) throws Exception {
            final Object adapter = response.getField("ADAPTER").get(null);
            final Method decode = adapter.getClass().getMethod("decode", byte[].class);
            Class<?> type = signature[3];
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, new InvocationHandler() {
                @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                    if (method.equals(parser)) return decode.invoke(adapter, args[0]);
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    if ("toString".equals(method.getName())) return "OrganizationSdkParser";
                    return null;
                }
            });
        }

        public void send(Object command, RequestBuilder request, Object callback, Object decoder) throws Exception {
            sender.invoke(null, command, request.sdkBuilder(), callback, decoder);
        }
    }

    public static RequestBuilder newRequest(ClassLoader loader, String name) throws Exception {
        return new RequestBuilder(loader.loadClass(name));
    }

    public static final class RequestBuilder {
        private final Class<?> requestType;
        private final Constructor<?> constructor;
        private final Method build;
        private final Object builder;
        private final ConcurrentHashMap<String, Field> verifiedFields;

        private RequestBuilder(Class<?> requestType) throws Exception {
            this.requestType = requestType;
            // Wire 的具体返回类型会随宿主混淆同步更新。忽略返回 Message.Builder 的桥接方法。
            Class<?> builderType = null;
            for (Method method : requestType.getDeclaredMethods()) {
                if (!"newBuilder".equals(method.getName()) || method.getParameterTypes().length != 0
                        || method.isBridge() || method.isSynthetic() || Modifier.isStatic(method.getModifiers())
                        || Modifier.isAbstract(method.getReturnType().getModifiers())) continue;
                if (builderType != null) throw new NoSuchMethodException("Ambiguous newBuilder: " + requestType.getName());
                builderType = method.getReturnType();
            }
            if (builderType == null) throw new NoSuchMethodException("Missing newBuilder: " + requestType.getName());
            constructor = builderType.getDeclaredConstructor();
            constructor.setAccessible(true);
            build = builderType.getMethod("build");
            build.setAccessible(true);
            builder = constructor.newInstance();
            ConcurrentHashMap<String, Field> fields = BUILDER_FIELDS.get(builderType);
            if (fields == null) {
                fields = new ConcurrentHashMap<>();
                ConcurrentHashMap<String, Field> existing = BUILDER_FIELDS.putIfAbsent(builderType, fields);
                if (existing != null) fields = existing;
            }
            verifiedFields = fields;
        }

        public Object sdkBuilder() { return builder; }

        public void setIfPresent(String name, Object value) {
            try { set(name, value); } catch (Exception ignored) { }
        }

        public void set(String name, Object value) throws Exception {
            Field cached = verifiedFields.get(name);
            if (cached != null) {
                cached.set(builder, value);
                return;
            }
            Method setter = findSetter(builder.getClass(), name, value);
            if (setter != null) {
                setter.setAccessible(true);
                setter.invoke(builder, value);
                return;
            }
            Field resolved = resolveField(name, value);
            verifiedFields.putIfAbsent(name, resolved);
            resolved.set(builder, value);
        }

        private Field resolveField(String name, Object value) throws Exception {
            Field messageField = requestType.getField(name);
            messageField.setAccessible(true);
            Field[] fields = builder.getClass().getFields();
            Object baseline = messageField.get(build.invoke(probeBuilder(fields)));
            Object probe = Objects.equals(baseline, value) ? distinctProbe(baseline) : value;
            if (Objects.equals(baseline, probe)) throw new NoSuchFieldException("No distinct SDK probe: " + name);

            // 同类型字段可能有多个。只接受能改变指定消息字段的 Builder 字段。
            Field match = null;
            for (Field candidate : fields) {
                int modifiers = candidate.getModifiers();
                if (Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)
                        || wrap(candidate.getType()) != wrap(messageField.getType())) continue;
                candidate.setAccessible(true);
                Object scratch = probeBuilder(fields);
                candidate.set(scratch, probe);
                Object message = build.invoke(scratch);
                if (!Objects.equals(probe, messageField.get(message))) continue;
                if (match != null) throw new NoSuchFieldException("Ambiguous SDK builder field: " + name);
                match = candidate;
            }
            if (match == null) throw new NoSuchFieldException("SDK builder field unavailable: " + name);
            return match;
        }

        private Object probeBuilder(Field[] fields) throws Exception {
            Object scratch = constructor.newInstance();
            // 部门分页及成员详情的 Wire 消息有必填字段，空 Builder 无法构造消息。
            // 只在本地探测对象上补齐简单类型，实际请求仍由调用方填值。
            for (Field field : fields) {
                int modifiers = field.getModifiers();
                if (Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)
                        || field.getDeclaringClass() != scratch.getClass()) continue;
                field.setAccessible(true);
                if (field.get(scratch) != null) continue;
                Class<?> type = field.getType();
                if (type == String.class) field.set(scratch, "1");
                else if (type == Boolean.class) field.set(scratch, false);
                else if (type == Integer.class) field.set(scratch, 1);
                else if (type == Long.class) field.set(scratch, 1L);
                else if (type == List.class) field.set(scratch, Collections.emptyList());
                else if (type.isEnum()) {
                    Object[] values = type.getEnumConstants();
                    if (values.length > 0) field.set(scratch, values[0]);
                }
            }
            return scratch;
        }

        private static Object distinctProbe(Object value) {
            if (value instanceof Boolean) return !((Boolean) value);
            if (value instanceof Integer) return ((Integer) value) == 1 ? 2 : 1;
            if (value instanceof Long) return ((Long) value) == 1L ? 2L : 1L;
            if (value instanceof String) return "1".equals(value) ? "2" : "1";
            if (value instanceof List) return Collections.singletonList(
                    Collections.singletonList("1").equals(value) ? "2" : "1");
            if (value instanceof Enum) {
                for (Object candidate : ((Enum<?>) value).getDeclaringClass().getEnumConstants()) {
                    if (candidate != value) return candidate;
                }
            }
            return null;
        }
    }

    static boolean validId(String value) {
        if (value == null || !value.matches("[0-9]{1,19}")) return false;
        try { return Long.parseLong(value) > 0; } catch (NumberFormatException ignored) { return false; }
    }

    private static Class<?> wrap(Class<?> type) {
        if (type == boolean.class) return Boolean.class;
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        return type;
    }

    /** 成功、失败与超时只能认领一次，迟到回调不得继续旧分页。 */
    static final class RequestGate {
        private final AtomicBoolean done = new AtomicBoolean();
        boolean claim() { return done.compareAndSet(false, true); }
    }
}
