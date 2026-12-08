package com.chekayo.feishuantirecall;

import android.view.View;
import android.widget.TextView;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Verified native TIME block contract; never searches arbitrary text or changes message flags. */
final class BlueprintTimeAccess {
    private static final String PREFIX = "com.ss.android.lark.chat.chatwindow.chat.message.cellv2.block.MessageTimeBlock";
    final Method binding;
    private final Method key, lookup, mount, getView, remove;
    private final Constructor<?> factory;
    private final Object bottom;
    private final Class<?> holder;

    BlueprintTimeAccess(ClassLoader loader) throws Exception {
        Class<?> block = loader.loadClass(PREFIX), layout = loader.loadClass("com.ss.android.lark.blueprint.o");
        Class<?> context = loader.loadClass("com.ss.android.lark.blueprint.k");
        Class<?> keyType = loader.loadClass("com.ss.android.lark.blueprint.h");
        Class<?> slot = loader.loadClass("com.ss.android.lark.blueprint.t");
        Class<?> viewType = loader.loadClass("com.ss.android.lark.blueprint.i");
        Class<?> function = loader.loadClass("kotlin.jvm.functions.Function1");
        holder = loader.loadClass(PREFIX + "$a");
        Method found = null;
        for (Method candidate : block.getDeclaredMethods()) {
            Class<?>[] args = candidate.getParameterTypes();
            if (Modifier.isStatic(candidate.getModifiers()) || candidate.isBridge() || candidate.isSynthetic()
                    || candidate.getReturnType() != void.class || args.length != 3 || args[0] != context || args[1] != layout) continue;
            try {
                if (args[2].getMethod("getId").getReturnType() != String.class
                        || args[2].getMethod("getChatId").getReturnType() != String.class) continue;
            } catch (NoSuchMethodException ignored) { continue; }
            if (found != null) throw new NoSuchMethodException("ambiguous Blueprint time update");
            found = candidate;
        }
        if (found == null) throw new NoSuchMethodException("Blueprint time update");
        binding = found; binding.setAccessible(true);
        key = block.getMethod("getKey");
        lookup = layout.getMethod("e", keyType);
        mount = layout.getMethod("f", keyType, slot, function);
        getView = viewType.getMethod("getView");
        if (getView.getReturnType() != View.class || !viewType.isAssignableFrom(holder))
            throw new NoSuchMethodException("Blueprint time view contract");
        factory = loader.loadClass(PREFIX + "$update$blockView$1").getDeclaredConstructor(block);
        factory.setAccessible(true);
        bottom = loader.loadClass("com.ss.android.lark.chat.open.message.IMMessageKeys$Slots").getField("BOTTOM").get(null);
        if (!slot.isInstance(bottom)) throw new NoSuchFieldException("Blueprint bottom slot");
        Method cleanup = null;
        for (Class<?> parent = block.getSuperclass(); parent != null; parent = parent.getSuperclass()) {
            for (Method candidate : parent.getDeclaredMethods()) {
                if (candidate.getReturnType() != void.class || Modifier.isStatic(candidate.getModifiers())
                        || !java.util.Arrays.equals(candidate.getParameterTypes(), new Class<?>[] {layout, keyType, slot})) continue;
                if (cleanup != null) throw new NoSuchMethodException("ambiguous Blueprint time cleanup");
                cleanup = candidate;
            }
        }
        if (cleanup == null) throw new NoSuchMethodException("Blueprint time cleanup");
        remove = cleanup; remove.setAccessible(true);
    }

    TextView view(Object block, Object layout, boolean create) throws Exception {
        Object value = create ? mount.invoke(layout, key.invoke(block), bottom, factory.newInstance(block))
                : lookup.invoke(layout, key.invoke(block));
        if (value == null) return null;
        if (!holder.isInstance(value)) throw new IllegalStateException("Wrong Blueprint TIME holder");
        Object view = getView.invoke(value);
        if (!(view instanceof TextView)) throw new IllegalStateException("Wrong Blueprint TIME widget");
        return (TextView) view;
    }
    void remove(Object block, Object layout) throws Exception { remove.invoke(block, layout, key.invoke(block), bottom); }
}
