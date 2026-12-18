package dev.skyhorizons.platform;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Optional reflective bridges to third-party plugins (LuckPerms event-driven permissions, Floodgate/Geyser Bedrock detection).
 */
public final class ExternalHooks {
    private ExternalHooks() {}

    public static final class Permissions {
        private final Object[] subs;
        private final Method closeMethod;
        public final boolean eventDriven;

        private Permissions(Object[] subs, Method closeMethod, boolean eventDriven) {
            this.subs = subs;
            this.closeMethod = closeMethod;
            this.eventDriven = eventDriven;
        }

        public static Permissions hook(Consumer<UUID> onUserDirty, Runnable onAllDirty, Logger logger) {
            try {
                Object lp = Class.forName("net.luckperms.api.LuckPermsProvider").getMethod("get").invoke(null);
                Object bus = lp.getClass().getMethod("getEventBus").invoke(lp);
                Class<?> userEv = Class.forName("net.luckperms.api.event.user.UserDataRecalculateEvent");
                Class<?> groupEv = Class.forName("net.luckperms.api.event.group.GroupDataRecalculateEvent");
                Method getUser = userEv.getMethod("getUser");
                Method getUuid = Class.forName("net.luckperms.api.model.user.User").getMethod("getUniqueId");
                Method subscribe = bus.getClass().getMethod("subscribe", Class.class, Consumer.class);

                Object userSub = subscribe.invoke(bus, userEv, proxyConsumer(e -> {
                    UUID id = (UUID) getUuid.invoke(getUser.invoke(e));
                    if (id != null) onUserDirty.accept(id);
                }));
                Object groupSub = subscribe.invoke(bus, groupEv, proxyConsumer(e -> onAllDirty.run()));
                logger.info("LuckPerms detected; using event-driven permission updates.");
                return new Permissions(new Object[]{userSub, groupSub}, userSub.getClass().getMethod("close"), true);
            } catch (Throwable ignored) {
                return new Permissions(null, null, false);
            }
        }

        @FunctionalInterface
        private interface ThrowingConsumer { void accept(Object arg) throws Throwable; }

        private static Object proxyConsumer(ThrowingConsumer fn) {
            return Proxy.newProxyInstance(Consumer.class.getClassLoader(), new Class<?>[]{Consumer.class}, (p, m, args) -> {
                if ("accept".equals(m.getName()) && args != null && args.length == 1) fn.accept(args[0]);
                return null;
            });
        }

        public void close() {
            if (subs == null || closeMethod == null) return;
            for (Object sub : subs) {
                if (sub != null) try { closeMethod.invoke(sub); } catch (Throwable ignored) {}
            }
        }
    }

    public static final class Bedrock {
        private static final Bedrock DISABLED = new Bedrock(false, null, null, null, null);
        private final boolean enabled;
        private final Object fgApi, gApi;
        private final Method fgCheck, gCheck;

        private Bedrock(boolean enabled, Object fgApi, Method fgCheck, Object gApi, Method gCheck) {
            this.enabled = enabled;
            this.fgApi = fgApi;
            this.fgCheck = fgCheck;
            this.gApi = gApi;
            this.gCheck = gCheck;
        }

        public static Bedrock create(boolean skipEnabled, Logger logger) {
            if (!skipEnabled) return DISABLED;
            Object fgApi = null, gApi = null;
            Method fgCheck = null, gCheck = null;
            try {
                Class<?> c = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
                fgApi = c.getMethod("getInstance").invoke(null);
                fgCheck = c.getMethod("isFloodgatePlayer", UUID.class);
            } catch (Throwable ignored) {}
            try {
                Class<?> c = Class.forName("org.geysermc.geyser.api.GeyserApi");
                gApi = c.getMethod("api").invoke(null);
                gCheck = c.getMethod("isBedrockPlayer", UUID.class);
            } catch (Throwable ignored) {}
            if (fgApi != null || gApi != null) {
                logger.info("Bedrock skip active (" + (fgApi != null ? "Floodgate" : "")
                    + (fgApi != null && gApi != null ? "+" : "") + (gApi != null ? "Geyser" : "") + ").");
            }
            return new Bedrock(true, fgApi, fgCheck, gApi, gCheck);
        }

        public boolean isBedrock(UUID uuid) {
            if (!enabled || uuid == null) return false;
            try { if (fgApi != null && Boolean.TRUE.equals(fgCheck.invoke(fgApi, uuid))) return true; } catch (Throwable ignored) {}
            try { if (gApi != null && Boolean.TRUE.equals(gCheck.invoke(gApi, uuid))) return true; } catch (Throwable ignored) {}
            return false;
        }
    }
}
