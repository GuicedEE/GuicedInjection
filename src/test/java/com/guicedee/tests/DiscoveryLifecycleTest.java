package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.Environment;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiscoveryLifecycleTest {
    @TempDir
    Path temporary;

    @Test
    void spiRegistersClassMethodPublisherAndPackageWithoutScanning() throws Exception {
        probe("spi");
    }

    @Test
    void scanningFallbackPreservesApplicationDiscoveryAndDeduplicates() throws Exception {
        probe("scan");
    }

    @Test
    void brokenProviderRejectsReadiness() throws Exception {
        probe("failure");
    }

    @Test
    void classpathServicesMatchModularLifecycleWithoutScanning() throws Exception {
        probe("spi", true);
    }

    @Test
    void applicationScopeUsesTheLaunchedModule() throws Exception {
        probe("application");
    }

    @Test
    void registeredModuleLimitsActualStartupSources() throws Exception {
        probe("registered");
    }

    @Test
    void classpathRegistrationLimitsActualStartupSources() throws Exception {
        probe("registered", true);
    }

    @Test
    void invalidModuleBoundaryRejectsReadiness() throws Exception {
        probe("missing");
    }

    @Test
    void readinessWaitsForEveryAsyncHook() throws Exception {
        probe("readiness");
    }

    @Test
    void classpathReadinessWaitsForEveryAsyncHook() throws Exception {
        probe("readiness", true);
    }

    @Test
    void asyncHookFailureRejectsReadiness() throws Exception {
        probe("readiness-failure");
    }

    void probe(String mode) throws Exception {
        probe(mode, false);
    }

    void probe(String mode, boolean classpath) throws Exception {
        Path output = Path.of("target/discovery-" + mode + (classpath ? "-classpath" : "") + ".log")
                .toAbsolutePath();
        Files.writeString(temporary.resolve(".env"), "GUICEDEE_DISCOVERY_FIXTURE=true\n");
        Files.writeString(temporary.resolve(".env.local"), "GUICEDEE_DISCOVERY_FIXTURE=true\n");
        List<String> arguments = new ArrayList<>();
        arguments.add(Path.of(Environment.getSystemPropertyOrEnvironment("java.home", null), "bin/java")
                .toString());
        arguments.add(classpath ? "-cp" : "--module-path");
        arguments.add(Environment.getSystemPropertyOrEnvironment("jdk.module.path", null));
        if (!classpath) arguments.addAll(List.of("--add-modules", "ALL-MODULE-PATH", "--module"));
        arguments.add(
                (classpath ? "" : "guice.injection.tests/") + "com.guicedee.tests.discovery.DiscoveryLifecycleProbe");
        arguments.add(mode);
        var builder = new ProcessBuilder(arguments)
                .directory(temporary.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile());
        builder.environment()
                .keySet()
                .removeIf(key -> !Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP").contains(key.toUpperCase(Locale.ROOT)));
        var process = builder.start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Probe timed out: " + output);
            assertEquals(0, process.exitValue(), "Probe failed: " + output);
            assertTrue(Files.readString(output).contains("DISCOVERY_OK " + mode));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
