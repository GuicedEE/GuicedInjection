package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.services.config.*;
import com.guicedee.guicedinjection.GuiceConfig;
import io.github.classgraph.*;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import org.junit.jupiter.api.Test;

public class DefaultScanExclusionsTest {
    private IGuiceScanJarExclusions<?> jars() {
        return ServiceLoader.load(IGuiceScanJarExclusions.class).stream()
                .filter(p -> p.type().getSimpleName().equals("GuiceDefaultModuleExclusions"))
                .findFirst()
                .orElseThrow()
                .get();
    }

    private IGuiceScanModuleExclusions<?> modules() {
        return ServiceLoader.load(IGuiceScanModuleExclusions.class).stream()
                .filter(p -> p.type().getSimpleName().equals("GuiceDefaultModuleExclusions"))
                .findFirst()
                .orElseThrow()
                .get();
    }

    private ClassGraph filtered(ClassGraph graph) {
        return graph.enableClassInfo()
                .enableAnnotationInfo()
                .enableMethodInfo()
                .ignoreMethodVisibility()
                .enableFieldInfo()
                .ignoreFieldVisibility()
                .rejectJars(jars().excludeJars().toArray(String[]::new))
                .rejectModules(modules().excludeModules().toArray(String[]::new));
    }

    @Test
    void defaultsAndResetEnableExclusionsButCallerCanDisable() {
        GuiceConfig<?> config = new GuiceConfig<>();
        assertTrue(config.isExcludeModulesAndJars());
        config.setExcludeModulesAndJars(false);
        assertFalse(config.isExcludeModulesAndJars());
        config.reset();
        assertTrue(config.isExcludeModulesAndJars());
    }

    @Test
    void infrastructureIsExcludedButApplicationMetadataRemains() {
        try (var scan = filtered(new ClassGraph().enableClasspath().enableNonSystemModules())
                .scan(2)) {
            assertFalse(scan.getAllClasses().getNames().contains("com.google.inject.Guice"));
            assertTrue(scan.getAllClassesImplementing(Marker.class.getName())
                    .getNames()
                    .contains(Child.class.getName()));
            var child = scan.getClassInfo(Child.class.getName());
            assertTrue(child.getFieldInfo("field").hasAnnotation(Deprecated.class.getName()));
            assertTrue(child.getFieldInfo("field").hasAnnotation("com.google.inject.Inject"));
            assertTrue(child.getMethodInfo("method").getFirst().hasAnnotation(Deprecated.class.getName()));
        }
    }

    @Test
    void individualOverridesRestoreActualDiscovery() throws Exception {
        withProperty(
                "GUICEDEE_SCAN_INCLUDE_ARTIFACTS",
                "guice",
                () -> withProperty("GUICEDEE_SCAN_INCLUDE_MODULES", "com.google.guice", () -> {
                    try (var scan = filtered(new ClassGraph().enableClasspath().enableNonSystemModules())
                            .scan(2)) {
                        assertTrue(scan.getAllClasses().getNames().contains("com.google.inject.Guice"));
                    }
                }));
    }

    @Test
    void globalOverrideDisablesOnlyBuiltInList() throws Exception {
        withProperty("GUICEDEE_SCAN_DEFAULT_EXCLUSIONS", "false", () -> {
            assertTrue(jars().excludeJars().isEmpty());
            assertTrue(modules().excludeModules().isEmpty());
        });
    }

    @Test
    void applicationJarsAndResourcesAreNotCaughtByEnginePatterns() throws Exception {
        Path directory = Files.createTempDirectory("scan-exclusion-test");
        try {
            Path app = jar(directory.resolve("core-business-1.0.jar"), Marker.class, Parent.class, Child.class);
            Path sibling = jar(directory.resolve("guice-orders-1.0.jar"), Marker.class, Parent.class, Child.class);
            Path engine = jar(directory.resolve("guice-7.0.jar"), EngineOnly.class);
            try (var full = new ClassGraph()
                    .enableClasspathEntries(app, sibling, engine)
                    .enableClassInfo()
                    .scan(2)) {
                assertTrue(full.getAllClasses().getNames().contains(EngineOnly.class.getName()));
            }
            try (var scan = filtered(new ClassGraph().enableClasspathEntries(app, sibling, engine))
                    .scan(2)) {
                assertFalse(scan.getAllClasses().getNames().contains(EngineOnly.class.getName()));
                assertTrue(scan.getAllClassesImplementing(Marker.class.getName())
                        .getNames()
                        .contains(Child.class.getName()));
                assertEquals(2, scan.getResourcesWithPath("application.txt").size());
            }
        } finally {
            try (var files = Files.list(directory)) {
                for (Path file : files.toList()) Files.delete(file);
            }
            Files.delete(directory);
        }
    }

    private Path jar(Path path, Class<?>... classes) throws Exception {
        try (var jar = new JarOutputStream(Files.newOutputStream(path))) {
            for (var type : classes) {
                String resource = type.getName().replace('.', '/') + ".class";
                jar.putNextEntry(new JarEntry(resource));
                try (var bytes = type.getResourceAsStream("/" + resource)) {
                    jar.write(bytes.readAllBytes());
                }
                jar.closeEntry();
            }
            jar.putNextEntry(new JarEntry("application.txt"));
            jar.write(new byte[] {42});
            jar.closeEntry();
        }
        return path;
    }

    public interface Marker {}

    public static class Parent implements Marker {}

    public static class Child extends Parent {
        @Deprecated
        @com.google.inject.Inject
        private String field;

        @Deprecated
        private void method() {}
    }

    public static class EngineOnly {}

    @FunctionalInterface
    interface Checked {
        void run() throws Exception;
    }

    private void withProperty(String name, String value, Checked action) throws Exception {
        String previous = System.getProperty(name);
        try {
            System.setProperty(name, value);
            action.run();
        } finally {
            if (previous == null) System.clearProperty(name);
            else System.setProperty(name, previous);
        }
    }
}
