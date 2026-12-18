package dev.skyhorizons.nms;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;

/** Minimal MethodHandle/VarHandle helper strictly for non-public NMS/Netty members. */
public final class ReflectionKit {
    private static final MethodHandles.Lookup PRIVATE_BASE = MethodHandles.lookup();

    private ReflectionKit() {}

    public static Class<?> findClass(String... fqcnCandidates) {
        for (String name : fqcnCandidates) {
            try { return Class.forName(name, false, ReflectionKit.class.getClassLoader()); } catch (ClassNotFoundException | LinkageError ignored) {}
        }
        return null;
    }

    public static MethodHandle findPrivateMethod(Class<?> owner, MethodType type, String... names) {
        if (owner == null) return null;
        Class<?>[] params = type.parameterArray();
        for (String name : names) {
            try {
                var m = owner.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return PRIVATE_BASE.unreflect(m);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        }
        return null;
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
