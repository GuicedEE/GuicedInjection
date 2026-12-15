package com.guicedee.guicedinjection;

import com.guicedee.client.Environment;
import io.github.classgraph.ClassGraph;
import java.util.*;

/** Selects named JPMS modules before any application bytecode is scanned. */
public final class ScanScope {
    private ScanScope() {}

    public static ClassGraph configure(ClassGraph graph, Collection<String> includedModules,
            Collection<Module> modules, boolean ignoreParents) {
        Set<String> names = new LinkedHashSet<>(includedModules);
        Set<ModuleLayer> layers = new LinkedHashSet<>();
        for (Module module : modules) {
            if (module.getLayer() == null)
                throw new IllegalArgumentException("Scan root must belong to a named module in a layer: " + module);
            names.add(module.getName());
            layers.add(module.getLayer());
        }
        includeMainModuleIfEmpty(names);
        if (layers.isEmpty()) layers.add(ModuleLayer.boot());
        Set<ModuleLayer> visible = new LinkedHashSet<>();
        for (ModuleLayer layer : layers) collectLayers(layer, ignoreParents, visible);
        validateModuleOwners(names, visible);
        graph.enableNonSystemModules().enableModuleLayers(layers.toArray(ModuleLayer[]::new))
                .acceptModules(names.toArray(String[]::new));
        if (ignoreParents) graph.ignoreParentModuleLayers();
        return graph;
    }

    private static void includeMainModuleIfEmpty(Set<String> names) {
        if (names.isEmpty()) {
            String main = Environment.getSystemPropertyOrEnvironment("jdk.module.main", "");
            if (main.isBlank())
                throw new IllegalArgumentException("No scan sources matched. Register a named application module before injection.");
            names.add(main);
        }
    }

    private static void validateModuleOwners(Set<String> names, Set<ModuleLayer> visible) {
        Map<String, Module> owners = new HashMap<>();
        for (ModuleLayer layer : visible) {
            for (Module module : layer.modules()) {
                if (!names.contains(module.getName())) continue;
                Module previous = owners.putIfAbsent(module.getName(), module);
                if (previous != null && previous != module)
                    throw new IllegalArgumentException("Independent layers contain the same module " + module.getName());
            }
        }
        if (!owners.keySet().containsAll(names)) {
            names.removeAll(owners.keySet());
            throw new IllegalArgumentException("No scan sources matched module names " + names);
        }
    }

    private static void collectLayers(ModuleLayer layer, boolean ignoreParents, Set<ModuleLayer> result) {
        if (!result.add(layer) || ignoreParents) return;
        for (ModuleLayer parent : layer.parents()) collectLayers(parent, false, result);
    }
}
