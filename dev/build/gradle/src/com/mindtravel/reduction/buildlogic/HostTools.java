package com.mindtravel.reduction.buildlogic;

import java.util.Locale;

/** Host command names and cache keys for build tools. */
public final class HostTools {
    private static final String OS = System.getProperty("os.name").toLowerCase(Locale.ROOT);

    public static String npm() { return OS.startsWith("windows") ? "npm.cmd" : "npm"; }
    public static String python() { return OS.startsWith("windows") ? "python" : "python3"; }
    public static String cacheKey() {
        return OS.replaceAll("[^a-z0-9]+", "-") + "-" + System.getProperty("os.arch");
    }

    private HostTools() {}
}
