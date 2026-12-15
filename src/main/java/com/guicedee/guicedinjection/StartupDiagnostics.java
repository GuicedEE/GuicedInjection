package com.guicedee.guicedinjection;

import com.google.inject.AbstractModule;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.matcher.Matchers;
import com.google.inject.spi.ConstructorBinding;
import com.google.inject.spi.HasDependencies;
import com.google.inject.spi.ProvisionListener;
import com.guicedee.client.Environment;
import io.github.classgraph.ScanResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** Opt-in, bounded startup diagnostics. No extra scan, binding resolution or instance creation. */
final class StartupDiagnostics {
    private static final String DIRECTORY = Environment.getSystemPropertyOrEnvironment("GUICEDEE_DIAGNOSTICS_DIR", "");
    private static final long ORIGIN = System.nanoTime();
    private static final int LIMIT = 10000;
    private static final Queue<Map<String, Object>> EVENTS = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger COUNT = new AtomicInteger();
    private static volatile boolean finished;

    private StartupDiagnostics() {}

    static boolean enabled() {
        return !DIRECTORY.isBlank();
    }

    static long begin() {
        return enabled() && !finished ? System.nanoTime() : 0;
    }

    static void end(String phase, long start, boolean success) {
        if (start == 0 || finished) return;
        long end = System.nanoTime();
        if (COUNT.getAndIncrement() < LIMIT)
            EVENTS.add(Map.of(
                    "phase",
                    phase,
                    "startNs",
                    start - ORIGIN,
                    "durationNs",
                    end - start,
                    "success",
                    success,
                    "thread",
                    Thread.currentThread().getName()));
    }

    static <T> T measure(String phase, java.util.function.Supplier<T> action) {
        long start = begin();
        boolean success = false;
        try {
            T result = action.get();
            success = true;
            return result;
        } finally {
            end(phase, start, success);
        }
    }

    static com.google.inject.Module provisionModule() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bindListener(Matchers.any(), new ProvisionListener() {
                    @Override
                    public <T> void onProvision(ProvisionInvocation<T> invocation) {
                        if (finished) {
                            invocation.provision();
                            return;
                        }
                        measure(
                                "provision:" + invocation.getBinding().getKey().getTypeLiteral(),
                                invocation::provision);
                    }
                });
            }
        };
    }

    static void write(Injector injector, ScanResult scan, Collection<String> registeredModules) {
        if (!enabled() || finished) return;
        finished = true;
        // Snapshotting and file output happen after the startup completion barrier.
        // Never let a diagnostics I/O error change the application's lifecycle outcome.
        try {
            var result = new LinkedHashMap<String, Object>();
            result.put("schemaVersion", 1);
            result.put("instrumented", true);
            result.put("performanceComparison", false);
            result.put("clock", "System.nanoTime relative to diagnostics initialization; not process launch");
            result.put(
                    "timingScope", "Inclusive spans can overlap; provisioning includes nested dependency construction");
            result.put("droppedEvents", Math.max(0, COUNT.get() - LIMIT));
            result.put(
                    "events",
                    EVENTS.stream()
                            .sorted(Comparator.comparingLong(e -> (Long) e.get("startNs")))
                            .toList());
            result.put("registeredModules", new TreeSet<>(registeredModules));
            result.put("scan", scanInventory(scan));
            result.put("injector", bindingInventory(injector));
            Path directory = Path.of(DIRECTORY);
            Files.createDirectories(directory);
            Files.writeString(directory.resolve("startup.json"), json(result) + "\n", StandardOpenOption.CREATE_NEW);
        } catch (Exception failure) {
            org.apache.logging.log4j.LogManager.getLogger(StartupDiagnostics.class)
                    .warn("Guiced startup diagnostics could not be written: {}", failure.getClass().getSimpleName());
        } finally {
            EVENTS.clear();
        }
    }

    private static Object scanInventory(ScanResult scan) {
        if (scan == null)
            return Map.of("performed", false, "reason", "No live scan was created; diagnostics do not start one");
        var classes = new ArrayList<Object>();
        for (var info : scan.getAllClasses()) {
            classes.add(Map.of(
                    "name",
                    info.getName(),
                    "module",
                    info.getModuleInfo() == null ? "" : info.getModuleInfo().getName(),
                    "origin",
                    String.valueOf(info.getClasspathElementURI()),
                    "external",
                    info.isExternalClass()));
        }
        var resourcesByOrigin = new TreeMap<String, Integer>();
        for (var resource : scan.getAllResources()) {
            resourcesByOrigin.merge(String.valueOf(resource.getClasspathElementURI()), 1, Integer::sum);
        }
        return Map.of(
                "performed",
                true,
                "classCount",
                classes.size(),
                "classes",
                classes,
                "resourceCount",
                scan.getAllResources().size(),
                "resourcesByOrigin",
                resourcesByOrigin,
                "moduleSources",
                scan.getModuleReferences().stream()
                        .map(r -> Map.of(
                                "name",
                                r.descriptor().name(),
                                "location",
                                r.location().map(Object::toString).orElse("")))
                        .toList(),
                "classpathSources",
                scan.getClasspathURIs().stream().map(Object::toString).toList(),
                "note",
                "Accepted results and source inventory; superclass/annotation metadata may also be read outside"
                        + " acceptance filters");
    }

    private static Object bindingInventory(Injector injector) {
        if (injector == null) return Map.of("available", false);
        var all = injector.getAllBindings();
        var explicit = injector.getBindings();
        var ids = new LinkedHashMap<Key<?>, String>();
        for (var key : all.keySet()) ids.put(key, "binding-" + ids.size());
        var bindings = new ArrayList<Object>();
        for (var entry : all.entrySet()) {
            var key = entry.getKey();
            var binding = entry.getValue();
            var item = new LinkedHashMap<String, Object>();
            item.put("id", ids.get(key));
            item.put("type", key.getTypeLiteral().toString());
            item.put(
                    "qualifierType",
                    key.getAnnotationType() == null
                            ? ""
                            : key.getAnnotationType().getName());
            item.put(
                    "module",
                    Objects.toString(
                            key.getTypeLiteral().getRawType().getModule().getName(), ""));
            item.put("explicit", explicit.containsKey(key));
            item.put("bindingKind", binding.getClass().getSimpleName());
            if (binding instanceof HasDependencies dependencies)
                item.put(
                        "dependencies",
                        dependencies.getDependencies().stream()
                                .map(d -> Map.of(
                                        "type",
                                        d.getKey().getTypeLiteral().toString(),
                                        "bindingId",
                                        ids.getOrDefault(d.getKey(), "not-in-snapshot")))
                                .toList());
            if (binding instanceof ConstructorBinding<?> constructor) {
                item.put(
                        "constructorType",
                        constructor.getConstructor().getDeclaringType().toString());
                item.put(
                        "interceptedMethods",
                        constructor.getMethodInterceptors().entrySet().stream()
                                .map(e -> Map.of(
                                        "method",
                                        e.getKey().getName(),
                                        "interceptors",
                                        e.getValue().stream()
                                                .map(i -> i.getClass().getName())
                                                .toList()))
                                .toList());
            }
            bindings.add(item);
        }
        return Map.of(
                "available",
                true,
                "bindingCount",
                all.size(),
                "explicitBindingCount",
                explicit.size(),
                "bindings",
                bindings,
                "note",
                "Snapshot only; no provider.get/getInstance calls, no unused-code proof, no instance or qualifier"
                        + " values");
    }

    private static String json(Object value) {
        if (value instanceof String s) {
            var escaped = new StringBuilder("\"");
            for (char c : s.toCharArray()) {
                if (c == '"' || c == '\\') escaped.append('\\').append(c);
                else if (c < 32) escaped.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                else escaped.append(c);
            }
            return escaped.append('"').toString();
        }
        if (value instanceof Map<?, ?> map)
            return "{"
                    + String.join(
                            ",",
                            map.entrySet().stream()
                                    .map(e -> json(e.getKey().toString()) + ":" + json(e.getValue()))
                                    .toList())
                    + "}";
        if (value instanceof Collection<?> list)
            return "["
                    + String.join(
                            ",", list.stream().map(StartupDiagnostics::json).toList()) + "]";
        return String.valueOf(value);
    }
}
