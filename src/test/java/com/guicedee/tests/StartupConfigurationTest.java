package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.guicedinjection.*;
import org.apache.logging.log4j.*;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.ConsoleAppender;
import org.junit.jupiter.api.Test;

public class StartupConfigurationTest {
    @Test
    void packageBoundaryPreservesInheritedServicesAndPrivateMetadata() {
        try (var scan = new io.github.classgraph.ClassGraph()
                .enableClasspath()
                .enableNonSystemModules()
                .acceptPackages("com.guicedee.tests")
                .enableClassInfo()
                .enableAnnotationInfo()
                .enableFieldInfo()
                .ignoreFieldVisibility()
                .enableMethodInfo()
                .ignoreMethodVisibility()
                .scan(2)) {
            assertTrue(scan.getAllClassesImplementing(Marker.class.getName())
                    .getNames()
                    .contains(Child.class.getName()));
            var child = scan.getClassInfo(Child.class.getName());
            assertTrue(child.getFieldInfo("field").hasAnnotation(Deprecated.class.getName()));
            assertTrue(child.getMethodInfo("method").getFirst().hasAnnotation(Deprecated.class.getName()));
        }
    }

    @Test
    void disablingServiceDiscoveryDoesNotEnableMetadata() {
        GuiceConfig<?> config = new GuiceConfig<>();
        config.setServiceLoadWithClassPath(false);
        assertFalse(config.isMethodInfo());
        assertFalse(config.isFieldInfo());
        assertFalse(config.isClasspathScanning());
        config.setMethodInfo(true);
        config.setServiceLoadWithClassPath(false);
        assertTrue(config.isMethodInfo());
    }

    @Test
    void oneConsoleAppenderPerStreamAndTraceCanBeEnabled() {
        GuiceContext.instance();
        var root = ((LoggerContext) LogManager.getContext(false))
                .getConfiguration()
                .getRootLogger();
        var consoles = root.getAppenders().values().stream()
                .filter(a -> a instanceof ConsoleAppender)
                .map(a -> (ConsoleAppender) a)
                .toList();
        assertEquals(
                1,
                consoles.stream()
                        .filter(a -> a.getTarget() == ConsoleAppender.Target.SYSTEM_OUT)
                        .count());
        assertEquals(
                1,
                consoles.stream()
                        .filter(a -> a.getTarget() == ConsoleAppender.Target.SYSTEM_ERR)
                        .count());
        Level old = GuiceContext.getDefaultLogLevel();
        try {
            GuiceContext.setDefaultLogLevel(Level.TRACE);
            assertTrue(LogManager.getLogger(getClass()).isTraceEnabled());
        } finally {
            GuiceContext.setDefaultLogLevel(old);
        }
    }

    public interface Marker {}

    public static class Parent implements Marker {}

    public static class Child extends Parent {
        @Deprecated
        private String field;

        @Deprecated
        private void method() {}
    }
}
