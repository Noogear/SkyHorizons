package dev.skyhorizons.platform;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Optional reflective bridges to third-party plugins (LuckPerms event-driven permissions, Floodgate/Geyser Bedrock detection).
 */
public final class ExternalHooks {
    private ExternalHooks() {}

    public static final class Permissions implements AutoCloseable {
        private static final String LP = "net.luckperms.api.";
        private final List<AutoCloseable> subs;
        public final boolean eventDriven;

        private Permissions(List<AutoCloseable> subs, boolean eventDriven) {
            this.subs = subs;
            this.eventDriven = eventDriven;
        }

        public static Permissions polling() { return new Permissions(null, false); }

        public static Permissions hook(Plugin plugin, Consumer<UUID> onUserDirty, Runnable onAllDirty, Logger logger) {
            List<AutoCloseable> subscriptions = new ArrayList<>(4);
            try {
                Object lp = Class.forName(LP + "LuckPermsProvider").getMethod("get").invoke(null);
                Object bus = lp.getClass().getMethod("getEventBus").invoke(lp);
                Method subscribe = bus.getClass().getMethod("subscribe", Object.class, Class.class, Consumer.class);

                Class<?> userEv = Class.forName(LP + "event.user.UserDataRecalculateEvent");
                Method getUser = userEv.getMethod("getUser");
                Method getUuid = Class.forName(LP + "model.user.User").getMethod("getUniqueId");

                Class<?> nodeEv = Class.forName(LP + "event.node.NodeMutateEvent");
                Method isGroup = nodeEv.getMethod("isGroup");

                Class<?> groupEv = Class.forName(LP + "event.group.GroupDataRecalculateEvent");

                Class<?> contextEv = Class.forName(LP + "event.context.ContextUpdateEvent");
                Method getSubject = contextEv.getMethod("getSubject");

                addSub(subscriptions, subscribe.invoke(bus, plugin, userEv, proxyConsumer(e -> {
                    UUID id = (UUID) getUuid.invoke(getUser.invoke(e));
                    if (id != null) onUserDirty.accept(id);
                })));
                addSub(subscriptions, subscribe.invoke(bus, plugin, nodeEv, proxyConsumer(e -> {
                    if (Boolean.TRUE.equals(isGroup.invoke(e))) onAllDirty.run();
                })));
                addSub(subscriptions, subscribe.invoke(bus, plugin, groupEv, proxyConsumer(e -> onAllDirty.run())));
                addSub(subscriptions, subscribe.invoke(bus, plugin, contextEv, proxyConsumer(e -> {
                    if (getSubject.invoke(e) instanceof Player player) {
                        onUserDirty.accept(player.getUniqueId());
                    }
                })));

                logger.info("LuckPerms detected; using event-driven permission updates.");
                return new Permissions(subscriptions, true);
            } catch (ClassNotFoundException absent) {
                closeQuietly(subscriptions);
                return new Permissions(null, false);
            } catch (Throwable e) {
                closeQuietly(subscriptions);
                logger.log(Level.WARNING, "Cannot observe LuckPerms changes; using 5s staggered polling", e);
                return new Permissions(null, false);
            }
        }

        private static void addSub(List<AutoCloseable> subscriptions, Object sub) {
            if (sub instanceof AutoCloseable closeable) subscriptions.add(closeable);
        }

        private static void closeQuietly(List<AutoCloseable> subscriptions) {
            if (subscriptions == null) return;
            for (AutoCloseable sub : subscriptions) {
                if (sub != null) {
                    try { sub.close(); } catch (Exception ignored) {}
                }
            }
            subscriptions.clear();
        }

        @FunctionalInterface
        private interface ThrowingConsumer { void accept(Object arg) throws Throwable; }

        private static Object proxyConsumer(ThrowingConsumer fn) {
            return Proxy.newProxyInstance(Consumer.class.getClassLoader(), new Class<?>[]{Consumer.class}, (p, m, args) -> {
                if (m.getDeclaringClass() == Object.class) {
                    return switch (m.getName()) {
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> args != null && args.length == 1 && p == args[0];
                        case "toString" -> "SkyHorizonsLuckPermsConsumer@" + Integer.toHexString(System.identityHashCode(p));
                        default -> null;
                    };
                }
                if ("accept".equals(m.getName()) && args != null && args.length == 1) {
                    try { fn.accept(args[0]); } catch (Error e) { throw e; } catch (Throwable ignored) {}
                }
                return null;
            });
        }

        @Override
        public void close() {
            closeQuietly(subs);
        }
    }

    public static final class Bedrock {
        private static final Bedrock DISABLED = new Bedrock(false, false, null, null, null, null, null);
        private final boolean enabled;
        private final boolean failSafe;
        private final Object fgApi, gApi;
        private final Method fgCheck, gCheck;
        private final Logger logger;

        private Bedrock(boolean enabled, boolean failSafe, Object fgApi, Method fgCheck, Object gApi, Method gCheck, Logger logger) {
            this.enabled = enabled;
            this.failSafe = failSafe;
            this.fgApi = fgApi;
            this.fgCheck = fgCheck;
            this.gApi = gApi;
            this.gCheck = gCheck;
            this.logger = logger;
        }

        public static Bedrock create(boolean skipEnabled, Logger logger) {
            if (!skipEnabled) return DISABLED;
            Object fgApi = null, gApi = null;
            Method fgCheck = null, gCheck = null;
            boolean failSafe = false;
            try {
                Class<?> c = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
                fgApi = c.getMethod("getInstance").invoke(null);
                fgCheck = c.getMethod("isFloodgatePlayer", UUID.class);
            } catch (ClassNotFoundException ignored) {
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                logger.warning("Cannot initialize org.geysermc.floodgate.api.FloodgateApi, keeping native distance: " + e);
                failSafe = true;
            }
            try {
                Class<?> c = Class.forName("org.geysermc.geyser.api.GeyserApi");
                gApi = c.getMethod("api").invoke(null);
                gCheck = c.getMethod("isBedrockPlayer", UUID.class);
            } catch (ClassNotFoundException ignored) {
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                logger.warning("Cannot initialize org.geysermc.geyser.api.GeyserApi, keeping native distance: " + e);
                failSafe = true;
            }
            if (fgApi != null || gApi != null) {
                logger.info("Bedrock skip active (" + (fgApi != null ? "Floodgate" : "")
                    + (fgApi != null && gApi != null ? "+" : "") + (gApi != null ? "Geyser" : "") + ").");
            }
            return new Bedrock(true, failSafe, fgApi, fgCheck, gApi, gCheck, logger);
        }

        public boolean isBedrock(UUID uuid) {
            if (!enabled || uuid == null) return false;
            if (failSafe) return true;
            if (fgApi != null) {
                try {
                    if (Boolean.TRUE.equals(fgCheck.invoke(fgApi, uuid))) return true;
                } catch (Error e) {
                    throw e;
                } catch (Throwable e) {
                    if (logger != null) logger.warning("Cannot check Bedrock player, keeping native distance: " + e);
                    return true;
                }
            }
            if (gApi != null) {
                try {
                    if (Boolean.TRUE.equals(gCheck.invoke(gApi, uuid))) return true;
                } catch (Error e) {
                    throw e;
                } catch (Throwable e) {
                    if (logger != null) logger.warning("Cannot check Bedrock player, keeping native distance: " + e);
                    return true;
                }
            }
            return false;
        }
    }
}
