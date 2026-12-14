package dev.skyhorizons.integration;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;

// Zero-dependency reflective LuckPerms event-bus bridge with automatic polling fallback.
public final class PermissionTracker implements AutoCloseable {
    private static final String LP = "net.luckperms.api.";
    private final Plugin plugin;
    private final Consumer<UUID> onPlayerChanged;
    private final Runnable onGroupsChanged;
    private final List<AutoCloseable> subscriptions = new ArrayList<>();
    private volatile boolean eventDriven;

    public PermissionTracker(Plugin plugin, Consumer<UUID> onPlayerChanged, Runnable onGroupsChanged) {
        this.plugin = plugin;
        this.onPlayerChanged = onPlayerChanged;
        this.onGroupsChanged = onGroupsChanged;
    }

    public boolean eventDriven() {
        return eventDriven;
    }

    public synchronized void refreshProvider(boolean available) {
        unsubscribeAll();
        if (!available) return;
        try {
            var lookup = MethodHandles.publicLookup();
            Class<?> provider = Class.forName(LP + "LuckPermsProvider");
            Object api = provider.getMethod("get").invoke(null);
            Object bus = api.getClass().getMethod("getEventBus").invoke(api);
            MethodHandle subscribe = lookup.unreflect(
                bus.getClass().getMethod("subscribe", Object.class, Class.class, Consumer.class)
            ).bindTo(bus);

            Class<?> userRecalc = Class.forName(LP + "event.user.UserDataRecalculateEvent");
            MethodHandle getUser = lookup.unreflect(userRecalc.getMethod("getUser"))
                .asType(MethodType.methodType(Object.class, Object.class));
            Class<?> userType = Class.forName(LP + "model.user.User");
            MethodHandle getUniqueId = lookup.unreflect(userType.getMethod("getUniqueId"))
                .asType(MethodType.methodType(UUID.class, Object.class));

            Class<?> nodeMutate = Class.forName(LP + "event.node.NodeMutateEvent");
            MethodHandle isGroup = lookup.unreflect(nodeMutate.getMethod("isGroup"))
                .asType(MethodType.methodType(boolean.class, Object.class));

            Class<?> groupRecalc = Class.forName(LP + "event.group.GroupDataRecalculateEvent");

            Class<?> contextUpdate = Class.forName(LP + "event.context.ContextUpdateEvent");
            MethodHandle getSubject = lookup.unreflect(contextUpdate.getMethod("getSubject"))
                .asType(MethodType.methodType(Object.class, Object.class));

            add(subscribe, userRecalc, event -> {
                try {
                    UUID id = (UUID) getUniqueId.invokeExact(getUser.invokeExact(event));
                    if (id != null) onPlayerChanged.accept(id);
                } catch (Throwable ignored) {}
            });
            add(subscribe, nodeMutate, event -> {
                try {
                    if ((boolean) isGroup.invokeExact(event)) onGroupsChanged.run();
                } catch (Throwable ignored) {}
            });
            add(subscribe, groupRecalc, event -> onGroupsChanged.run());
            add(subscribe, contextUpdate, event -> {
                try {
                    if (getSubject.invokeExact(event) instanceof Player player) {
                        onPlayerChanged.accept(player.getUniqueId());
                    }
                } catch (Throwable ignored) {}
            });
            eventDriven = true;
        } catch (ClassNotFoundException absent) {
            unsubscribeAll();
        } catch (Throwable e) {
            unsubscribeAll();
            plugin.getLogger().log(Level.WARNING, "Cannot observe LuckPerms changes; using 5s staggered polling", e);
        }
    }

    private void add(MethodHandle subscribe, Class<?> eventType, Consumer<Object> handler) throws Throwable {
        Object sub = subscribe.invoke(plugin, eventType, handler);
        if (sub instanceof AutoCloseable closeable) subscriptions.add(closeable);
    }

    private void unsubscribeAll() {
        eventDriven = false;
        for (var sub : subscriptions) {
            try {
                sub.close();
            } catch (Exception ignored) {}
        }
        subscriptions.clear();
    }

    @Override
    public synchronized void close() {
        unsubscribeAll();
    }
}
