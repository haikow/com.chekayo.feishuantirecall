package com.chekayo.larkresign;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;

/** SDK 兼容性判定只依赖公开协议语义；多个候选时拒绝猜测。 */
final class OrganizationApiCompat {
    private OrganizationApiCompat() { }

    static Object constant(Class<?> type, String name) throws Exception {
        Field field = type.getField(name);
        if (!Modifier.isStatic(field.getModifiers()) || !type.isAssignableFrom(field.getType()))
            throw new NoSuchFieldException("SDK constant shape mismatch");
        Object value = field.get(null);
        if (!type.isInstance(value)) throw new NoSuchFieldException("SDK constant unavailable");
        return value;
    }

    static Method setter(Class<?> type, String name, Object value) throws Exception {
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
        if (hit == null) throw new NoSuchMethodException("SDK setter unavailable");
        return hit;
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
