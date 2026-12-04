package com.mindtravel.reduction.buildlogic;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipFile;

/** Inspect the JARs on disk, including runtime artifacts added by distribution assembly. */
public final class DistributionResources {
    private DistributionResources() {}

    public static Map<String, Object> inspect(String platform, File library, Set<String> expected, Set<String> required)
            throws IOException {
        List<String> archives;
        try (var files = Files.list(library.toPath())) {
            archives = files.filter(Files::isRegularFile).map(p -> p.getFileName().toString())
                .filter(name -> name.endsWith(".jar")).sorted().toList();
        }
        var resources = new TreeMap<String, List<String>>();
        var services = new TreeMap<String, List<String>>();
        for (String name : archives) {
            try (var zip = new ZipFile(new File(library, name))) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    var entry = entries.nextElement();
                    String path = entry.getName();
                    if (entry.isDirectory() || path.equals("META-INF/MANIFEST.MF")) continue;
                    resources.computeIfAbsent(path, k -> new ArrayList<>()).add(name);
                    if (path.startsWith("META-INF/services/")) {
                        var providers = services.computeIfAbsent(path.substring("META-INF/services/".length()), k -> new ArrayList<>());
                        try (var reader = new BufferedReader(new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
                            reader.lines().map(line -> line.split("#", 2)[0].trim()).filter(line -> !line.isEmpty())
                                .forEach(providers::add);
                        }
                    }
                }
            }
        }
        var missingArchives = new TreeSet<>(expected);
        missingArchives.removeAll(archives);
        var duplicates = new TreeMap<String, List<String>>();
        var archiveMetadata = new TreeMap<String, List<String>>();
        for (var resource : resources.entrySet()) {
            if (resource.getValue().size() < 2) continue;
            String name = resource.getKey();
            // Plugin JARs each register their own providers under META-INF/services. The service and
            // provider checks below still inspect them; they are not duplicate packaged resources.
            if (name.startsWith("META-INF/services/")) continue;
            // A dependency's JPMS descriptor and licensing notices describe that individual JAR.
            boolean metadata = name.equals("module-info.class") || name.matches("META-INF/versions/[0-9]+/module-info[.]class")
                || name.matches("(?i)META-INF/(LICENSE|NOTICE|DEPENDENCIES)([.]txt)?");
            var result = metadata && resource.getValue().stream().noneMatch(expected::contains) ? archiveMetadata : duplicates;
            result.put(name, resource.getValue());
        }
        var missingServices = new TreeSet<String>();
        for (String service : required) {
            if (services.getOrDefault(service, List.of()).size() != 1) missingServices.add(service);
        }
        var missingClasses = new TreeSet<String>();
        var repeatedProviders = new TreeMap<String, Set<String>>();
        services.forEach((service, providers) -> {
            var seen = new HashSet<String>();
            for (String provider : providers) {
                if (!resources.containsKey(provider.replace('.', '/') + ".class")) missingClasses.add(provider);
                if (!seen.add(provider)) repeatedProviders.computeIfAbsent(service, k -> new TreeSet<>()).add(provider);
            }
        });
        boolean passed = !archives.isEmpty() && missingArchives.isEmpty() && duplicates.isEmpty() && missingServices.isEmpty()
            && missingClasses.isEmpty() && repeatedProviders.isEmpty();
        return Map.of("platform", platform, "archives", archives, "missingArchives", missingArchives,
            "duplicates", duplicates, "archiveMetadata", archiveMetadata, "services", services, "missingServices", missingServices,
            "missingClasses", missingClasses, "repeatedProviders", repeatedProviders, "passed", passed);
    }
}
