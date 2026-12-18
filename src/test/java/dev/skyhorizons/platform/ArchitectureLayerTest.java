package dev.skyhorizons.platform;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Automated architectural guardrail test enforcing the strict 9-layer DAG (L0 -> L8)
 * with zero circular dependencies and strict upward-import prohibition.
 */
final class ArchitectureLayerTest {
    private static final Map<String, Integer> LAYER_ORDER = Map.of(
        "core", 0,
        "nms", 1,
        "codec", 2,
        "storage", 3,
        "synth", 4,
        "chunk", 5,
        "stream", 6,
        "farplayer", 7,
        "platform", 8
    );

    private static final Pattern IMPORT_PATTERN = Pattern.compile("^\\s*import\\s+(?:static\\s+)?dev\\.skyhorizons\\.([a-z]+)\\.");

    @Test
    void enforceStrictAcyclicNineLayerDependencies() throws IOException {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.isDirectory(dir.resolve("src/main/java/dev/skyhorizons"))) {
            dir = dir.getParent();
        }
        assertTrue(dir != null, "Could not locate project root from " + Path.of("").toAbsolutePath());
        Path srcRoot = dir.resolve("src/main/java/dev/skyhorizons");
        List<String> violations = new ArrayList<>();

        try (var stream = Files.walk(srcRoot)) {
            for (Path file : stream.filter(p -> p.toString().endsWith(".java")).toList()) {
                Path rel = srcRoot.relativize(file);
                String pkg = rel.getName(0).toString();
                Integer fromLayer = LAYER_ORDER.get(pkg);
                if (fromLayer == null) {
                    violations.add("Unknown package layer: " + rel);
                    continue;
                }
                for (String line : Files.readAllLines(file)) {
                    Matcher m = IMPORT_PATTERN.matcher(line);
                    if (m.find()) {
                        String targetPkg = m.group(1);
                        Integer toLayer = LAYER_ORDER.get(targetPkg);
                        if (toLayer == null) {
                            violations.add(rel + " imports unknown package: " + targetPkg);
                        } else if (toLayer > fromLayer) {
                            violations.add(rel + " (L" + fromLayer + " " + pkg + ") illegally imports upward layer L"
                                + toLayer + " " + targetPkg + ": " + line.trim());
                        }
                    }
                }
            }
        }

        assertTrue(violations.isEmpty(), "Layer architecture violations found:\n" + String.join("\n", violations));
    }
}
