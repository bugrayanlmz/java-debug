package com.microsoft.java.debug.core.adapter.tracing;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The user's class filters for one recording. Fixed while the recording runs.
 */
public final class TracingConfiguration {
    // Allowed characters of a class or package name.
    private static final Pattern NAME = Pattern.compile("[\\p{javaJavaIdentifierPart}.]+");

    private final List<String> includes;
    private final List<String> excludes;

    private TracingConfiguration(List<String> includes, List<String> excludes) {
        this.includes = includes;
        this.excludes = excludes;
    }

    /**
     * Checks the filters and builds a configuration.
     *
     * @throws IllegalArgumentException if a filter is invalid or no include filter is given.
     */
    public static TracingConfiguration of(String[] includeFilters, String[] excludeFilters) {
        List<String> includes = clean(includeFilters, "classIncludeFilters");
        List<String> excludes = clean(excludeFilters, "classExcludeFilters");
        if (includes.isEmpty()) {
            throw new IllegalArgumentException("At least one class include filter is required.");
        }
        return new TracingConfiguration(includes, excludes);
    }

    private static List<String> clean(String[] filters, String fieldName) {
        // LinkedHashSet removes duplicates and keeps the order.
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (filters != null) {
            for (String filter : filters) {
                String trimmed = filter == null ? "" : filter.trim();
                if (!isValidPattern(trimmed)) {
                    throw new IllegalArgumentException("Invalid filter in " + fieldName + ": '" + filter + "'");
                }
                result.add(trimmed);
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(result));
    }

    /**
     * JDI accepts an exact class name, or a pattern with one '*' at the start or at the end,
     * e.g. "com.example.*" or "*Service". A single "*" is not allowed (no JVM-wide tracing).
     */
    static boolean isValidPattern(String pattern) {
        String name = pattern;
        if (name.startsWith("*")) {
            name = name.substring(1);
        } else if (name.endsWith("*")) {
            name = name.substring(0, name.length() - 1);
        }
        return !name.isEmpty() && NAME.matcher(name).matches();
    }

    /**
     * Returns true if the method events of this class are recorded. The rules are those of the JDI class filters.
     *
     * @param className the name as JDI returns it, e.g. com.example.Outer$Inner.
     */
    boolean matches(String className) {
        return includes.stream().anyMatch(pattern -> matches(pattern, className))
                && excludes.stream().noneMatch(pattern -> matches(pattern, className));
    }

    private static boolean matches(String pattern, String className) {
        if (pattern.startsWith("*")) {
            return className.endsWith(pattern.substring(1));
        }
        if (pattern.endsWith("*")) {
            return className.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        return className.equals(pattern);
    }

    public List<String> getIncludes() {
        return includes;
    }

    public List<String> getExcludes() {
        return excludes;
    }
}
