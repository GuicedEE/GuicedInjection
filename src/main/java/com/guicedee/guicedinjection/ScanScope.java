package com.guicedee.guicedinjection;

import com.guicedee.client.Environment;
import io.github.classgraph.ClassGraph;
import java.lang.module.ModuleFinder;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** Selects discovery sources before any application bytecode is scanned. */
public final class ScanScope {
    private ScanScope() {}

    public static String mode() {
        String value = Environment.getSystemPropertyOrEnvironment("GUICEDEE_SCAN_SCOPE", "registered")
                .trim()
                .toLowerCase(Locale.ROOT);
        if (!Set.of("registered", "application", "all").contains(value))
            throw new IllegalArgumentException("GUICEDEE_SCAN_SCOPE must be registered, application or all");
        return value;
    }

    /** Apply sources to a fresh graph. Metadata flags and exclusions remain the caller's responsibility. */
    public static ClassGraph configure(
            ClassGraph graph,
            String mode,
            boolean inclusionsEnabled,
            Collection<String> modules,
            Collection<String> jars,
            Collection<Class<?>> anchors,
            boolean ignoreParents) {
        if (!Set.of("registered", "application", "all").contains(mode))
            throw new IllegalArgumentException("Unknown scan scope: " + mode);
        if (mode.equals("all") || (mode.equals("registered") && !inclusionsEnabled))
            return unrestricted(graph, ignoreParents, anchors);

        Set<String> names = new LinkedHashSet<>(modules);
        Set<ModuleLayer> layers = new LinkedHashSet<>();
        Set<String> locations = new LinkedHashSet<>();
        Map<String, ClassLoader> classpathOwners = new HashMap<>();
        for (Class<?> anchor : anchors) {
            Module module = anchor.getModule();
            if (module.isNamed()) {
                if (module.getLayer() == null)
                    throw new IllegalArgumentException("Scan root has no module layer: " + anchor.getName());
                names.add(module.getName());
                layers.add(module.getLayer());
            } else {
                var source = anchor.getProtectionDomain().getCodeSource();
                if (source == null)
                    throw new IllegalArgumentException("Scan root has no code source: " + anchor.getName());
                String location = normalize(source.getLocation().toExternalForm());
                if (classpathOwners.containsKey(location) && classpathOwners.get(location) != anchor.getClassLoader())
                    throw new IllegalArgumentException("Independent classloaders contain the same source " + location
                            + "; use separate scans per namespace");
                classpathOwners.put(location, anchor.getClassLoader());
                locations.add(location);
            }
        }
        if (mode.equals("application")) {
            String mainModule = Environment.getSystemPropertyOrEnvironment("jdk.module.main", "");
            if (!mainModule.isBlank()) {
                names.add(mainModule);
                layers.add(ModuleLayer.boot());
            } else if (anchors.isEmpty()) {
                throw new IllegalArgumentException(
                        "Application scan scope requires registerModule(Main.class) for a classpath or embedded"
                                + " launch");
            }
        }
        // An enabled but empty legacy inclusion list never meant 'scan nothing'.
        if (names.isEmpty() && jars.isEmpty() && locations.isEmpty())
            return unrestricted(graph, ignoreParents, anchors);

        if (layers.isEmpty()) layers.add(ModuleLayer.boot());
        Set<ModuleLayer> visible = new LinkedHashSet<>();
        for (ModuleLayer layer : layers) collectLayers(layer, ignoreParents, visible);
        Set<String> visibleNames = new HashSet<>();
        Map<String, Module> owners = new HashMap<>();
        List<Pattern> requestedPatterns =
                names.stream().map(ScanScope::modulePattern).toList();
        for (ModuleLayer layer : visible)
            for (Module module : layer.modules()) {
                visibleNames.add(module.getName());
                if (requestedPatterns.stream()
                        .noneMatch(pattern -> pattern.matcher(module.getName()).matches())) continue;
                Module previous = owners.putIfAbsent(module.getName(), module);
                if (previous != null && previous != module)
                    throw new IllegalArgumentException("Independent layers contain the same module " + module.getName()
                            + "; use separate scans per namespace or exclude parent layers");
            }

        // Module acceptance does not filter classpath entries. Only enable the latter when requested.
        List<String> classpathNames = names.stream()
                .filter(name -> name.contains("*") || name.contains("?") || !visibleNames.contains(name))
                .toList();
        if (!names.isEmpty()) {
            graph.enableNonSystemModules()
                    .enableModuleLayers(layers.toArray(ModuleLayer[]::new))
                    .acceptModules(names.toArray(String[]::new));
            if (ignoreParents) graph.ignoreParentModuleLayers();
        }
        if (!locations.isEmpty() || !classpathNames.isEmpty() || !jars.isEmpty()) {
            List<Pattern> modulePatterns =
                    classpathNames.stream().map(ScanScope::modulePattern).toList();
            List<Pattern> jarPatterns = jars.stream().map(ScanScope::jarPattern).toList();
            Map<String, Boolean> accepted = new ConcurrentHashMap<>();
            if (!locations.isEmpty()) graph.enableClasspathEntries(locations);
            if (!classpathNames.isEmpty() || !jars.isEmpty()) graph.enableClasspath();
            graph.filterClasspathElements(raw -> accepted.computeIfAbsent(raw, entry -> {
                String path = normalize(entry);
                if (locations.contains(path)) return true;
                String leaf = path.substring(path.lastIndexOf('/') + 1);
                if (jarPatterns.stream()
                        .anyMatch(pattern -> pattern.matcher(leaf).matches())) return true;
                if (modulePatterns.isEmpty()) return false;
                try {
                    // Descriptor inspection only; no classpath bytecode scan or class loading.
                    return ModuleFinder.of(Path.of(path)).findAll().stream()
                            .anyMatch(reference -> modulePatterns.stream()
                                    .anyMatch(pattern -> pattern.matcher(
                                                    reference.descriptor().name())
                                            .matches()));
                } catch (java.lang.module.FindException | java.nio.file.InvalidPathException unnamedEntry) {
                    // An unrelated legacy classpath entry need not be a valid JPMS module.
                    // Explicit anchors/JAR patterns above still support such entries.
                    return false;
                }
            }));
        }
        return graph;
    }

    private static ClassGraph unrestricted(ClassGraph graph, boolean ignoreParents, Collection<Class<?>> anchors) {
        graph.enableClasspath().enableNonSystemModules();
        Set<ModuleLayer> layers = new LinkedHashSet<>();
        for (Class<?> anchor : anchors) {
            if (anchor.getModule().getLayer() != null)
                layers.add(anchor.getModule().getLayer());
            else if (anchor.getProtectionDomain().getCodeSource() != null)
                graph.enableClasspathEntries(
                        anchor.getProtectionDomain().getCodeSource().getLocation());
        }
        if (!layers.isEmpty())
            graph.enableModuleLayers(layers.toArray(ModuleLayer[]::new)).enableDetectedModuleLayers();
        if (ignoreParents) graph.ignoreParentModuleLayers();
        return graph;
    }

    private static void collectLayers(ModuleLayer layer, boolean ignoreParents, Set<ModuleLayer> result) {
        if (!result.add(layer) || ignoreParents) return;
        for (ModuleLayer parent : layer.parents()) collectLayers(parent, false, result);
    }

    private static String normalize(String value) {
        String path = value;
        while (path.startsWith("jar:")) path = path.substring(4);
        if (path.startsWith("file:")) path = Path.of(URI.create(path)).toString();
        path = path.replace('\\', '/');
        while (path.endsWith("/") && path.length() > 1) path = path.substring(0, path.length() - 1);
        return path;
    }

    private static Pattern jarPattern(String glob) {
        StringBuilder regex = new StringBuilder();
        for (char c : glob.toCharArray())
            regex.append(c == '*' ? ".*" : c == '?' ? "." : Pattern.quote(String.valueOf(c)));
        return Pattern.compile(regex.toString());
    }

    /** ClassGraph 6 module globs: * stays inside a segment; ** matches whole segments. */
    private static Pattern modulePattern(String glob) {
        String[] parts = glob.split("\\.", -1);
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].equals("**")) {
                if (i == parts.length - 1) regex.append(i == 0 ? ".*" : "(?:\\.[^.]+)*");
                else regex.append("(?:[^.]+\\.)*");
            } else {
                if (i > 0 && !parts[i - 1].equals("**")) regex.append("\\.");
                for (char c : parts[i].toCharArray())
                    regex.append(c == '*' ? "[^.]*" : c == '?' ? "[^.]" : Pattern.quote(String.valueOf(c)));
                if (i + 1 < parts.length - 1 && parts[i + 1].equals("**")) regex.append("\\.");
            }
        }
        return Pattern.compile(regex.toString());
    }
}
