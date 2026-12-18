package dev.skyhorizons.core;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Managed ThreadLocal scratch pool with centralized shutdown cleanup.
 * Replaces ad-hoc ThreadLocal pools and prevents native/off-heap and classloader leaks on plugin disable/reload.
 */
public final class ScratchPool<T> {
    private static final Set<ScratchPool<?>> REGISTRY = ConcurrentHashMap.newKeySet();

    private final Supplier<T> factory;
    private final Set<T> created;
    private final Consumer<T> closer;
    private volatile ThreadLocal<T> local = ThreadLocal.withInitial(this::create);

    private ScratchPool(Supplier<T> factory, Consumer<T> closer) {
        this.factory = factory;
        this.closer = closer;
        this.created = closer != null ? ConcurrentHashMap.newKeySet() : null;
        REGISTRY.add(this);
    }

    public static <T> ScratchPool<T> of(Supplier<T> factory) {
        return new ScratchPool<>(factory, null);
    }

    public static <T> ScratchPool<T> of(Supplier<T> factory, Consumer<T> closer) {
        return new ScratchPool<>(factory, closer);
    }

    private T create() {
        T instance = factory.get();
        if (created != null && instance != null) {
            created.add(instance);
        }
        return instance;
    }

    public T get() {
        return local.get();
    }

    public synchronized void closePool() {
        // Swap the ThreadLocal instance so old keys become unreachable and GC-collectable from long-lived Netty/Folia threads.
        this.local = ThreadLocal.withInitial(this::create);
        if (closer != null && created != null) {
            for (T item : created) {
                try {
                    closer.accept(item);
                } catch (Error e) {
                    throw e;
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
