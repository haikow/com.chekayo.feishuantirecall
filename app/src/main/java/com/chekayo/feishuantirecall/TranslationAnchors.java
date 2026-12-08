package com.chekayo.feishuantirecall;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Ordinary chat clicks capture either the holder or its animation view, depending on host build. */
final class TranslationAnchors {
    static Method click(Class<?> block, Class<?> holder, Class<?> animation, Class<?> model, Class<?> view)
            throws NoSuchMethodException {
        Method found = null;
        for (Method method : block.getDeclaredMethods()) {
            Class<?>[] args = method.getParameterTypes();
            if (Modifier.isStatic(method.getModifiers()) || method.isBridge() || method.getReturnType() != void.class
                    || args.length != 3 || (args[0] != holder && args[0] != animation)
                    || args[1] != model || args[2] != view) continue;
            if (found != null) throw new NoSuchMethodException("ambiguous translation click in " + block.getName());
            found = method;
        }
        if (found == null) throw new NoSuchMethodException("translation click in " + block.getName());
        return found;
    }
    private TranslationAnchors() { }
}
