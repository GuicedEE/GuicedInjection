package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceConfig;
import com.guicedee.client.services.lifecycle.IGuiceConfigurator;
import com.guicedee.client.services.lifecycle.IGuicePreDestroy;
import com.guicedee.client.utils.ClassLoading;
import com.guicedee.guicedinjection.GuiceContext;
import com.guicedee.guicedinjection.ScanScope;
import io.github.classgraph.ClassGraph;
import java.lang.module.ModuleFinder;
import java.net.URLClassLoader;
import java.nio.file.*;
import java.util.*;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class ScanScopeTest {
    @TempDir
    Path temporary;

    Path api, app, noise;
    ModuleLayer layer;
    Class<?> anchor;

    @BeforeEach
    void fixtures() throws Exception {
        api = compile(
                "fixture.api",
                "exports fixture.api;",
                Map.of(
                        "fixture/api/Marker.java", "package fixture.api; public interface Marker {}",
                        "fixture/api/Base.java", "package fixture.api; public class Base implements Marker {}"));
        app = compile(
                "fixture.app",
                "requires fixture.api; exports fixture.app;",
                Map.of("fixture/app/Application.java", """
                    package fixture.app;
                    public class Application extends fixture.api.Base {
                        static { System.setProperty("scan.scope.initialized", "true"); }
                        @Deprecated private String value;
                        @Deprecated private void action() {}
                    }
                    """));
        noise = compile(
                "fixture.noise",
                "exports fixture.noise;",
                Map.of("fixture/noise/Noise.java", "package fixture.noise; public class Noise {}"));
        var configuration = ModuleLayer.boot()
                .configuration()
                .resolve(ModuleFinder.of(api, app, noise), ModuleFinder.of(), Set.of("fixture.app", "fixture.noise"));
        layer = ModuleLayer.boot().defineModulesWithOneLoader(configuration, ClassLoader.getSystemClassLoader());
        anchor = Class.forName(layer.findModule("fixture.app").orElseThrow(), "fixture.app.Application");
        Files.writeString(app.resolve("app.txt"), "application");
        Files.writeString(noise.resolve("noise.txt"), "unrelated");
    }

    private ClassGraph metadata(ClassGraph graph) {
        return graph.enableClassInfo()
                .enableAnnotationInfo()
                .enableFieldInfo()
                .ignoreFieldVisibility()
                .enableMethodInfo()
                .ignoreMethodVisibility();
    }

    @Test
    void onDemandScanUsesTheScannerSuppliedByAConfigurator() {
        var context = GuiceContext.instance();
        var customScanner = new ClassGraph();
        class Configurator implements IGuiceConfigurator<Configurator> {
            @Override
            public IGuiceConfig configure(IGuiceConfig config) {
                GuiceContext.setScanner(customScanner);
                return config;
            }
        }
        var services = IGuiceContext.getAllLoadedServices();
        services.put(IGuiceConfigurator.class, Set.of(new Configurator()));
        services.put(IGuicePreDestroy.class, Set.of());
        IGuiceContext.scanModules.add(anchor.getModule());
        String discoveryMode = System.getProperty("GUICEDEE_DISCOVERY_MODE");
        System.setProperty("GUICEDEE_DISCOVERY_MODE", "scan");
        try {
            assertNotNull(context.getScanResult());
            assertSame(customScanner, context.getScanner());
        } finally {
            IGuiceContext.scanModules.remove(anchor.getModule());
            if (discoveryMode == null) System.clearProperty("GUICEDEE_DISCOVERY_MODE");
            else System.setProperty("GUICEDEE_DISCOVERY_MODE", discoveryMode);
            context.destroy();
        }
    }

    @Test
    void registeredLayerScansOnlyApplicationAndRetainsAncestorMetadata() {
        var graph =
                ScanScope.configure(new ClassGraph(), Set.of(), List.of(anchor.getModule()), true);
        try (var scan = metadata(graph).scan(2)) {
            assertEquals(
                    List.of("fixture.app"),
                    scan.getModuleReferences().stream()
                            .map(m -> m.descriptor().name())
                            .toList());
            assertTrue(scan.getAllClassesImplementing("fixture.api.Marker")
                    .getNames()
                    .contains(anchor.getName()));
            assertNull(scan.getClassInfo("fixture.noise.Noise"));
            assertEquals(1, scan.getResourcesWithPath("app.txt").size());
            assertTrue(scan.getResourcesWithPath("noise.txt").isEmpty());
            assertTrue(scan.getClassInfo(anchor.getName())
                    .getFieldInfo("value")
                    .hasAnnotation(Deprecated.class.getName()));
            assertNull(System.getProperty("scan.scope.initialized"));
            assertSame(anchor, ClassLoading.loadClassFromLayer(scan.getClassInfo(anchor.getName()), layer));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ClassLoading.loadClassFromLayer(scan.getClassInfo(anchor.getName()), ModuleLayer.boot()));
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            try {
                Thread.currentThread().setContextClassLoader(anchor.getClassLoader());
                assertSame(anchor, ClassLoading.loadClass(scan.getClassInfo(anchor.getName())));
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
            IGuiceContext.scanModules.add(anchor.getModule());
            try {
                assertSame(anchor, ClassLoading.loadClass(scan.getClassInfo(anchor.getName())));
            } finally {
                IGuiceContext.scanModules.remove(anchor.getModule());
            }
            assertNull(System.getProperty("scan.scope.initialized"));
        }
    }

    @Test
    void explicitCompanionModulesAreIncludedWithoutOpeningUnrelatedModules() {
        var graph = ScanScope.configure(
                new ClassGraph(), Set.of("fixture.api"), List.of(anchor.getModule()), true);
        try (var scan = metadata(graph).scan(2)) {
            assertEquals(
                    Set.of("fixture.app", "fixture.api"),
                    new HashSet<>(scan.getModuleReferences().stream()
                            .map(m -> m.descriptor().name())
                            .toList()));
            assertNotNull(scan.getClassInfo("fixture.api.Base"));
            assertNull(scan.getClassInfo("fixture.noise.Noise"));
        }
    }

    @Test
    void independentLayersWithIdenticalModuleNamesRequireSeparateScans() {
        ModuleLayer other = ModuleLayer.boot()
                .defineModulesWithOneLoader(layer.configuration(), ClassLoader.getSystemClassLoader());
        Class<?> otherAnchor = Class.forName(other.findModule("fixture.app").orElseThrow(), anchor.getName());
        assertNotSame(anchor, otherAnchor);
        assertThrows(
                IllegalArgumentException.class,
                () -> ScanScope.configure(
                        new ClassGraph(), Set.of(), List.of(anchor.getModule(), otherAnchor.getModule()), true));
        try (var scan = metadata(ScanScope.configure(
                        new ClassGraph(), Set.of(), List.of(anchor.getModule()), true))
                .scan(2)) {
            IGuiceContext.scanModules.addAll(List.of(anchor.getModule(), otherAnchor.getModule()));
            try {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ClassLoading.loadClass(scan.getClassInfo(anchor.getName())));
            } finally {
                IGuiceContext.scanModules.removeAll(List.of(anchor.getModule(), otherAnchor.getModule()));
            }
            assertSame(anchor, ClassLoading.loadClassFromLayer(scan.getClassInfo(anchor.getName()), layer));
            assertSame(otherAnchor, ClassLoading.loadClassFromLayer(scan.getClassInfo(anchor.getName()), other));
        }
    }

    @Test
    void classpathAnchorCannotEnableDirectoryOrJarScanning() throws Exception {
        try (var loader = new URLClassLoader(new java.net.URL[] {app.toUri().toURL(), api.toUri().toURL()}, null)) {
            Class<?> unnamed = Class.forName(anchor.getName(), false, loader);
            assertThrows(IllegalArgumentException.class, () -> IGuiceContext.registerModule(unnamed));
            assertFalse(IGuiceContext.scanRoots.contains(unnamed));
        }
    }

    @Test
    void unrelatedModulesAndJarSelectorsCannotExpandScan() {
        for (String invalid : List.of("absent.module", "fixture.app.jar", app.toUri().toString()))
            assertThrows(IllegalArgumentException.class,
                    () -> ScanScope.configure(new ClassGraph(), Set.of(invalid), List.of(anchor.getModule()), true));
    }

    @Test
    void embeddedStartupRequiresAnExplicitModule() {
        String main = System.clearProperty("jdk.module.main");
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> ScanScope.configure(new ClassGraph(), Set.of(), List.of(), false));
        } finally {
            if (main != null) System.setProperty("jdk.module.main", main);
        }
    }

    private Path compile(String module, String directives, Map<String, String> classes) throws Exception {
        Path src = temporary.resolve(module + "-src"), out = temporary.resolve(module);
        Files.createDirectories(src);
        Files.createDirectories(out);
        Files.writeString(src.resolve("module-info.java"), "module " + module + " { " + directives + " }");
        List<String> args = new ArrayList<>(List.of("-d", out.toString()));
        if (api != null) args.addAll(List.of("--module-path", api.toString()));
        args.add(src.resolve("module-info.java").toString());
        for (var entry : classes.entrySet()) {
            Path path = src.resolve(entry.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, entry.getValue());
            args.add(path.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        return out;
    }
}
