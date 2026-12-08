package com.chekayo.feishuantirecall;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Prefer the actual erased dispatch entry when a compiler-generated wrapper calls the typed bind. */
final class MessageBindingEntry {
    static Method resolve(Method typed) {
        Method found = null;
        Class<?>[] wanted = typed.getParameterTypes();
        for (Method method : typed.getDeclaringClass().getDeclaredMethods()) {
            Class<?>[] args = method.getParameterTypes();
            if (!method.isBridge() || !method.isSynthetic() || Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != void.class || args.length != 2
                    || !args[0].isAssignableFrom(wanted[0]) || !args[1].isAssignableFrom(wanted[1])) continue;
            if (found != null) return typed;
            found = method;
        }
        return found == null ? typed : found;
    }
    private MessageBindingEntry() { }
}
