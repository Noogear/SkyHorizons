package dev.skyhorizons.core;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Managed ThreadLocal scratch pool with centralized shutdown cleanup.
 * Replaces 9 ad-hoc ThreadLocal pools and prevents native/off-heap leaks on plugin disable/reload.
 */
public final class ScratchPool<T> {
    private static final Set<ScratchPool<?>> REGISTRY = ConcurrentHashMap.newKeySet();

    private final ThreadLocal<T> local;
    private final Set<T> created;
    private final Consumer<T> closer;

    private ScratchPool(Supplier<T> factory, Consumer<T> closer) {
        this.closer = closer;
        this.created = closer != null ? ConcurrentHashMap.newKeySet() : null;
        this.local = ThreadLocal.withInitial(() -> {
            T instance = factory.get();
            if (this.created != null && instance != null) {
                this.created.add(instance);
            }
            return instance;
        });
        REGISTRY.add(this);
    }

    public static <T> ScratchPool<T> of(Supplier<T> factory) {
        return new ScratchPool<>(factory, null);
    }

    public static <T> ScratchPool<T> of(Supplier<T> factory, Consumer<T> closer) {
        return new ScratchPool<>(factory, closer);
    }

    public T get() {
        return local.get();
    }

    public void closePool() {
        if (closer != null && created != null) {
            for (T item : created) {
                try {
                    closer.accept(item);
                } catch (Throwable ignored) {
                }
            }
            created.clear();
        }
    }

    /** Closes all registered pools that hold native or closeable resources. */
    public static void closeAll() {
        for (ScratchPool<?> pool : REGISTRY) {
            pool.closePool();
        }
    }
}
