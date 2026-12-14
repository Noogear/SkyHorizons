package dev.skyhorizons.integration;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.logging.Logger;

// Zero-dependency Floodgate / Geyser Bedrock player detector via static MethodHandles.
public final class BedrockDetector {
    private BedrockDetector() {}

    public static Predicate<UUID> create(boolean enabled, Logger logger) {
        if (!enabled) return id -> false;
        return detector("org.geysermc.floodgate.api.FloodgateApi", "getInstance", "isFloodgatePlayer", logger)
            .or(detector("org.geysermc.geyser.api.GeyserApi", "api", "isBedrockPlayer", logger));
    }

    private static Predicate<UUID> detector(String className, String instanceMethod, String testMethod, Logger logger) {
        try {
            var type = Class.forName(className);
            var api = type.getMethod(instanceMethod).invoke(null);
            var test = MethodHandles.publicLookup().unreflect(type.getMethod(testMethod, UUID.class))
                .bindTo(api).asType(MethodType.methodType(boolean.class, UUID.class));
            return uuid -> {
                try {
                    return (boolean) test.invokeExact(uuid);
                } catch (Error e) {
                    throw e;
                } catch (Throwable e) {
                    logger.warning("Cannot check Bedrock player, keeping native distance: " + e);
                    return true;
                }
            };
        } catch (ClassNotFoundException absent) {
            return id -> false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logger.warning("Cannot initialize " + className + ", keeping native distance: " + e);
            return id -> true;
        }
    }
}
