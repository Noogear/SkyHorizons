package dev.skyhorizons.nms;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;

/** Centralized reflection and MethodHandle/VarHandle lookup utility. */
public final class ReflectionKit {
    private static final MethodHandles.Lookup PUBLIC = MethodHandles.publicLookup();
    private static final MethodHandles.Lookup PRIVATE_BASE = MethodHandles.lookup();

    private ReflectionKit() {}

    public static Class<?> findClass(String... fqcnCandidates) {
        for (String name : fqcnCandidates) {
            try { return Class.forName(name); } catch (ClassNotFoundException | LinkageError ignored) {}
        }
        return null;
    }

    public static MethodHandle findVirtual(Class<?> owner, MethodType type, String... names) {
        if (owner == null) return null;
        for (String name : names) {
            try { return PUBLIC.findVirtual(owner, name, type); } catch (ReflectiveOperationException ignored) {}
        }
        return null;
    }

    public static MethodHandle findVirtualAs(Class<?> owner, MethodType exact, MethodType adapted, String... names) {
        MethodHandle mh = findVirtual(owner, exact, names);
        return mh == null ? null : mh.asType(adapted);
    }

    public static MethodHandle findStatic(Class<?> owner, MethodType type, String... names) {
        if (owner == null) return null;
        for (String name : names) {
            try { return PUBLIC.findStatic(owner, name, type); } catch (ReflectiveOperationException ignored) {}
        }
        return null;
    }

    public static MethodHandle findStaticAs(Class<?> owner, MethodType exact, MethodType adapted, String... names) {
        MethodHandle mh = findStatic(owner, exact, names);
        return mh == null ? null : mh.asType(adapted);
    }

    public static MethodHandle findConstructor(Class<?> owner, MethodType... signatures) {
        if (owner == null) return null;
        for (MethodType sig : signatures) {
            try { return PUBLIC.findConstructor(owner, sig); } catch (ReflectiveOperationException ignored) {}
        }
        return null;
    }

    public static MethodHandle findConstructorAs(Class<?> owner, MethodType exact, MethodType adapted) {
        MethodHandle mh = findConstructor(owner, exact);
        return mh == null ? null : mh.asType(adapted);
    }

    public static MethodHandle findPrivateConstructor(Class<?> owner, MethodType sig) {
        if (owner == null) return null;
        try {
            return MethodHandles.privateLookupIn(owner, PRIVATE_BASE).findConstructor(owner, sig);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    public static VarHandle findPrivateField(Class<?> owner, Class<?> fieldType, String... names) {
        if (owner == null) return null;
        try {
            var lookup = MethodHandles.privateLookupIn(owner, PRIVATE_BASE);
            for (String name : names) {
                try { return lookup.findVarHandle(owner, name, fieldType); } catch (ReflectiveOperationException ignored) {}
            }
        } catch (IllegalAccessException | RuntimeException ignored) {}
        return null;
    }

    public static Object readStaticField(Class<?> owner, String... names) {
        if (owner == null) return null;
        for (String name : names) {
            try {
                var field = owner.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(null);
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return null;
    }
}
