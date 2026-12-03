package com.mindtravel.reduction.buildlogic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Mutate isolated installed JARs and check the exact production distribution scanner. */
public final class DistributionResourceCases {
    private static final String SERVICE = "META-INF/services/fixture.Platform";
    private static final String PLUGIN_SERVICE = "META-INF/services/fixture.Plugin";

    public static void main(String[] args) throws IOException {
        Path lib = Files.createTempDirectory("distribution-resource-cases-");
        try {
            var good = Map.of(SERVICE, "fixture.Windows\n", PLUGIN_SERVICE, "fixture.Windows\n",
                "fixture/Windows.class", "fixture", "catalog.json", "{}");
            jar(lib.resolve("platform.jar"), good);
            verify(lib, true, null);
            jar(lib.resolve("copied.jar"), Map.of("fixture/Windows.class", "shadowed"));
            verify(lib, false, "duplicates");
            jar(lib.resolve("copied.jar"), Map.of("catalog.json", "[]"));
            verify(lib, false, "duplicates");
            // Each plugin JAR carries its own META-INF/services registration file; that is not a duplicate resource.
            jar(lib.resolve("copied.jar"), Map.of(PLUGIN_SERVICE, "fixture.Second\n", "fixture/Second.class", "fixture"));
            verify(lib, true, null);
            Files.delete(lib.resolve("copied.jar"));
            jar(lib.resolve("platform.jar"), Map.of(SERVICE, "fixture.Gone\n"));
            verify(lib, false, "missingClasses");
            jar(lib.resolve("platform.jar"), Map.of(SERVICE, "fixture.Windows\nfixture.Windows # again\n", "fixture/Windows.class", "fixture"));
            verify(lib, false, "repeatedProviders");
            jar(lib.resolve("platform.jar"), Map.of("fixture/Windows.class", "fixture"));
            verify(lib, false, "missingServices");
            Files.delete(lib.resolve("platform.jar"));
            verify(lib, false, "missingArchives");
        } finally {
            try (var entries = Files.walk(lib)) {
                for (var entry : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
            }
        }
    }

    private static void verify(Path lib, boolean expected, String issue) throws IOException {
        var report = DistributionResources.inspect("fixture", lib.toFile(), Set.of("platform.jar"), Set.of("fixture.Platform"));
        if (!report.get("passed").equals(expected)) throw new AssertionError(report);
        if (issue != null && (report.get(issue) instanceof Map<?, ?> m ? m.isEmpty() : ((Set<?>) report.get(issue)).isEmpty())) {
            throw new AssertionError("Expected " + issue + " in " + report);
        }
    }

    private static void jar(Path path, Map<String, String> entries) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }
}
