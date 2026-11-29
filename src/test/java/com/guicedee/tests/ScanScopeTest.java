package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.utils.ClassLoading;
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
    void registeredLayerScansOnlyApplicationAndRetainsAncestorMetadata() {
        var graph =
                ScanScope.configure(new ClassGraph(), "registered", true, Set.of(), Set.of(), List.of(anchor), true);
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
            IGuiceContext.scanRoots.add(anchor);
            try {
                assertSame(anchor, ClassLoading.loadClass(scan.getClassInfo(anchor.getName())));
            } finally {
                IGuiceContext.scanRoots.remove(anchor);
            }
            assertNull(System.getProperty("scan.scope.initialized"));
        }
    }

    @Test
    void explicitCompanionModulesAreIncludedWithoutOpeningUnrelatedModules() {
        var graph = ScanScope.configure(
                new ClassGraph(), "registered", true, Set.of("fixture.api"), Set.of(), List.of(anchor), true);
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
    void classpathAnchorSelectsExactDirectoryAndDoesNotExpandManifestDependencies() throws Exception {
        Files.createDirectories(app.resolve("META-INF"));
        Files.writeString(
                app.resolve("META-INF/MANIFEST.MF"), "Manifest-Version: 1.0\nClass-Path: " + noise.toUri() + "\n\n");
        try (var loader = new URLClassLoader(
                new java.net.URL[] {
                    app.toUri().toURL(), api.toUri().toURL(), noise.toUri().toURL()
                },
                null)) {
            Class<?> classpathAnchor = Class.forName(anchor.getName(), false, loader);
            var graph = ScanScope.configure(
                    new ClassGraph(), "registered", true, Set.of(), Set.of(), List.of(classpathAnchor), false);
            try (var scan = metadata(graph).scan(2)) {
                assertEquals(List.of(app.toUri()), scan.getClasspathURIs());
                assertNotNull(scan.getClassInfo(anchor.getName()));
                assertNull(scan.getClassInfo("fixture.noise.Noise"));
                assertSame(classpathAnchor, ClassLoading.loadClass(scan.getClassInfo(anchor.getName()), loader));
                IGuiceContext.scanRoots.add(classpathAnchor);
                try {
                    assertSame(classpathAnchor, ClassLoading.loadClass(scan.getClassInfo(anchor.getName())));
                    try (var otherLoader = new URLClassLoader(
                            new java.net.URL[] {app.toUri().toURL(), api.toUri().toURL()}, null)) {
                        Class<?> otherAnchor = Class.forName(anchor.getName(), false, otherLoader);
                        assertThrows(
                                IllegalArgumentException.class,
                                () -> ScanScope.configure(
                                        new ClassGraph(),
                                        "registered",
                                        true,
                                        Set.of(),
                                        Set.of(),
                                        List.of(classpathAnchor, otherAnchor),
                                        false));
                        IGuiceContext.scanRoots.add(otherAnchor);
                        try {
                            assertThrows(
                                    IllegalArgumentException.class,
                                    () -> ClassLoading.loadClass(scan.getClassInfo(anchor.getName())));
                        } finally {
                            IGuiceContext.scanRoots.remove(otherAnchor);
                        }
                    }
                } finally {
                    IGuiceContext.scanRoots.remove(classpathAnchor);
                }
                assertNull(System.getProperty("scan.scope.initialized"));
            }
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
                        new ClassGraph(), "registered", true, Set.of(), Set.of(), List.of(anchor, otherAnchor), true));
        try (var scan = metadata(ScanScope.configure(
                        new ClassGraph(), "registered", true, Set.of(), Set.of(), List.of(anchor), true))
                .scan(2)) {
            IGuiceContext.scanRoots.addAll(List.of(anchor, otherAnchor));
            try {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ClassLoading.loadClass(scan.getClassInfo(anchor.getName())));
            } finally {
                IGuiceContext.scanRoots.removeAll(List.of(anchor, otherAnchor));
            }
            assertSame(anchor, ClassLoading.loadClassFromLayer(scan.getClassInfo(anchor.getName()), layer));
            assertSame(otherAnchor, ClassLoading.loadClassFromLayer(scan.getClassInfo(anchor.getName()), other));
        }
    }

    @Test
    void classpathModuleNameRegistrationUsesDescriptorsRatherThanScanningEveryEntry() throws Exception {
        Path legacyJar = temporary.resolve("1.jar"); // Invalid automatic-module name, but a valid classpath JAR.
        try (var output = new java.util.jar.JarOutputStream(Files.newOutputStream(legacyJar))) {
            output.putNextEntry(new java.util.jar.JarEntry("legacy.txt"));
            output.write(new byte[] {1});
            output.closeEntry();
        }
        try (var loader = new URLClassLoader(
                new java.net.URL[] {
                    app.toUri().toURL(),
                    api.toUri().toURL(),
                    noise.toUri().toURL(),
                    legacyJar.toUri().toURL()
                },
                null)) {
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try {
                var graph = ScanScope.configure(
                        new ClassGraph(),
                        "registered",
                        true,
                        Set.of("fixture.app", "fixture.api"),
                        Set.of(),
                        List.of(),
                        false);
                try (var scan = metadata(graph).scan(2)) {
                    assertEquals(Set.of(app.toUri(), api.toUri()), Set.copyOf(scan.getClasspathURIs()));
                    assertTrue(scan.getAllClassesImplementing("fixture.api.Marker")
                            .getNames()
                            .contains(anchor.getName()));
                    assertNull(scan.getClassInfo("fixture.noise.Noise"));
                }
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    @Test
    void classpathModuleGlobsKeepClassGraphSegmentSemantics() throws Exception {
        try (var loader = new URLClassLoader(
                new java.net.URL[] {
                    app.toUri().toURL(), api.toUri().toURL(), noise.toUri().toURL()
                },
                null)) {
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try {
                for (String pattern : List.of("fixture.a*", "**.app", "fixture.**")) {
                    try (var scan = metadata(ScanScope.configure(
                                    new ClassGraph(), "registered", true, Set.of(pattern), Set.of(), List.of(), false))
                            .scan(2)) {
                        Set<java.net.URI> expected = pattern.equals("**.app")
                                ? Set.of(app.toUri())
                                : pattern.equals("fixture.a*")
                                        ? Set.of(app.toUri(), api.toUri())
                                        : Set.of(app.toUri(), api.toUri(), noise.toUri());
                        assertEquals(expected, Set.copyOf(scan.getClasspathURIs()), pattern);
                    }
                }
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    @Test
    void applicationScopeRequiresUnambiguousEntryPointAndAllOverrideRemainsAvailable() {
        String old = System.getProperty("jdk.module.main");
        try {
            System.clearProperty("jdk.module.main");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ScanScope.configure(
                            new ClassGraph(), "application", false, Set.of(), Set.of(), List.of(), false));
            var graph = ScanScope.configure(
                    new ClassGraph(), "all", true, Set.of("missing.module"), Set.of(), List.of(anchor), false);
            try (var scan = metadata(graph).scan(2)) {
                assertNotNull(scan.getClassInfo(IGuiceContext.class.getName()));
                assertNotNull(scan.getClassInfo(anchor.getName()));
                assertNotNull(scan.getClassInfo("fixture.noise.Noise"));
            }
        } finally {
            if (old == null) System.clearProperty("jdk.module.main");
            else System.setProperty("jdk.module.main", old);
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
