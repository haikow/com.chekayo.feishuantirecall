package com.chekayo.feishuantirecall;

import android.view.View;
import android.widget.TextView;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Resolves the native time block through its view and layout contracts. */
final class BlueprintTimeAccess {
    private static final String BLOCK = "com.ss.android.lark.chat.chatwindow.chat.message.cellv2.block.MessageTimeBlock";
    private static final String SLOTS = "com.ss.android.lark.chat.open.message.IMMessageKeys$Slots";
    final Method binding;
    private final Method key, lookup, mount, getView, remove;
    private final Constructor<?> factory;
    private final Object bottom;
    private final Class<?> holder;

    BlueprintTimeAccess(ClassLoader loader) throws Exception {
        Class<?> block = loader.loadClass(BLOCK);
        key = block.getMethod("getKey");
        Class<?> keyType = key.getReturnType();

        Method foundBinding = null;
        Method foundLookup = null;
        for (Method candidate : block.getDeclaredMethods()) {
            Class<?>[] args = candidate.getParameterTypes();
            if (!instanceMethod(candidate) || candidate.getReturnType() != void.class
                    || args.length != 3 || !hasMessageIdentity(args[2])) continue;
            Method candidateLookup = findLookup(args[1], keyType);
            if (candidateLookup == null) continue;
            if (foundBinding != null) throw new NoSuchMethodException("ambiguous Blueprint time binding");
            foundBinding = candidate;
            foundLookup = candidateLookup;
        }
        if (foundBinding == null) throw new NoSuchMethodException("Blueprint time binding");
        binding = foundBinding;
        binding.setAccessible(true);
        lookup = foundLookup;
        Class<?> layout = binding.getParameterTypes()[1];
        Class<?> viewType = lookup.getReturnType();
        getView = viewType.getMethod("getView");
        holder = findHolder(block, viewType);

        Object slot = null;
        Method create = null, cleanup = null;
        Constructor<?> createFactory = null;
        try {
            slot = loader.loadClass(SLOTS).getField("BOTTOM").get(null);
            Class<?> function = loader.loadClass("kotlin.jvm.functions.Function1");
            for (Method method : layout.getMethods()) {
                Class<?>[] args = method.getParameterTypes();
                if (!instanceMethod(method) || args.length != 3 || args[0] != keyType
                        || !args[1].isInstance(slot) || args[2] != function
                        || !viewType.isAssignableFrom(method.getReturnType())) continue;
                if (create != null) throw new NoSuchMethodException("ambiguous Blueprint time mount");
                create = method;
            }
            if (create != null) {
                cleanup = findCleanup(block, layout, keyType, create.getParameterTypes()[1]);
                createFactory = findFactory(loader, block, function, holder);
            }
        } catch (Exception | LinkageError unavailable) {
            createFactory = null;
        }
        bottom = slot;
        mount = create;
        remove = cleanup;
        factory = createFactory;
    }

    private static boolean instanceMethod(Method method) {
        return !Modifier.isStatic(method.getModifiers()) && !method.isBridge() && !method.isSynthetic();
    }

    private static boolean hasMessageIdentity(Class<?> model) {
        try {
            return model.getMethod("getId").getReturnType() == String.class
                    && model.getMethod("getChatId").getReturnType() == String.class;
        } catch (NoSuchMethodException ignored) { return false; }
    }

    private static Method findLookup(Class<?> layout, Class<?> keyType) {
        Method result = null;
        for (Method candidate : layout.getMethods()) {
            Class<?>[] args = candidate.getParameterTypes();
            if (!instanceMethod(candidate) || args.length != 1 || args[0] != keyType) continue;
            try {
                if (!View.class.isAssignableFrom(candidate.getReturnType().getMethod("getView").getReturnType())) continue;
            } catch (NoSuchMethodException ignored) { continue; }
            if (result != null) return null;
            result = candidate;
        }
        return result;
    }

    private static Class<?> findHolder(Class<?> block, Class<?> viewType) throws Exception {
        Class<?> result = null;
        for (Class<?> nested : block.getDeclaredClasses()) {
            if (Modifier.isAbstract(nested.getModifiers()) || !viewType.isAssignableFrom(nested)) continue;
            if (result != null) throw new NoSuchMethodException("ambiguous Blueprint time holder");
            result = nested;
        }
        if (result == null) {
            // Some legacy builds omit the InnerClasses metadata from the time block.
            result = block.getClassLoader().loadClass(block.getName() + "$a");
            if (!viewType.isAssignableFrom(result)) throw new NoSuchMethodException("Blueprint time holder");
        }
        return result;
    }

    private static Method findCleanup(Class<?> block, Class<?> layout, Class<?> key, Class<?> slot) throws Exception {
        Method result = null;
        for (Class<?> parent = block.getSuperclass(); parent != null; parent = parent.getSuperclass()) {
            for (Method candidate : parent.getDeclaredMethods()) {
                if (!instanceMethod(candidate) || candidate.getReturnType() != void.class
                        || !java.util.Arrays.equals(candidate.getParameterTypes(), new Class<?>[] {layout, key, slot})) continue;
                if (result != null) throw new NoSuchMethodException("ambiguous Blueprint time cleanup");
                result = candidate;
            }
        }
        if (result == null) throw new NoSuchMethodException("Blueprint time cleanup");
        result.setAccessible(true);
        return result;
    }

    private static Constructor<?> findFactory(ClassLoader loader, Class<?> block, Class<?> function, Class<?> holder) throws Exception {
        Constructor<?> result = null;
        for (Class<?> nested : block.getDeclaredClasses()) {
            if (!function.isAssignableFrom(nested) || Modifier.isAbstract(nested.getModifiers())) continue;
            boolean returnsHolder = false;
            for (Method method : nested.getDeclaredMethods()) {
                if (instanceMethod(method) && method.getParameterTypes().length == 1
                        && holder.isAssignableFrom(method.getReturnType())) returnsHolder = true;
            }
            if (!returnsHolder) continue;
            Constructor<?> candidate;
            try { candidate = nested.getDeclaredConstructor(block); }
            catch (NoSuchMethodException ignored) { continue; }
            if (result != null) throw new NoSuchMethodException("ambiguous Blueprint time factory");
            result = candidate;
        }
        if (result == null) {
            Class<?> legacy = loader.loadClass(block.getName() + "$update$blockView$1");
            if (!function.isAssignableFrom(legacy)) throw new NoSuchMethodException("Blueprint time factory");
            result = legacy.getDeclaredConstructor(block);
        }
        result.setAccessible(true);
        return result;
    }

    TextView view(Object block, Object layout, boolean create) throws Exception {
        Object blockKey = key.invoke(block);
        Object value = lookup.invoke(layout, blockKey);
        if (value == null && create && factory != null) {
            value = mount.invoke(layout, blockKey, bottom, factory.newInstance(block));
        }
        if (value == null) return null;
        if (!holder.isInstance(value)) throw new IllegalStateException("Wrong Blueprint TIME holder");
        Object view = getView.invoke(value);
        if (!(view instanceof TextView)) throw new IllegalStateException("Wrong Blueprint TIME widget");
        return (TextView) view;
    }

    void remove(Object block, Object layout) throws Exception {
        if (factory != null) remove.invoke(block, layout, key.invoke(block), bottom);
    }
}
