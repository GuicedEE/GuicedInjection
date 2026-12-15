package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.Environment;
import java.io.File;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CloudLoggingIT {
    @TempDir
    Path temporary;

    private static void assertMessages(Path output, Set<String> levels) throws Exception {
        List<String> lines = Files.readAllLines(output);
        for (String level : List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL"))
            assertEquals(
                    levels.contains(level) ? 1 : 0,
                    lines.stream()
                            .filter(line -> line.contains("CONSOLE_PROBE_" + level))
                            .count(),
                    output + " " + level);
    }

    @Test
    void managedConsoleKeepsSeveritySplitAndIndependentAppender() throws Exception {
        for (String mode : List.of("managed", "early", "reconfigured"))
            checkConsole(mode, true, Set.of("TRACE", "DEBUG", "INFO"), Set.of("WARN", "ERROR", "FATAL"));
        checkConsole("managed", false, Set.of("TRACE", "DEBUG", "INFO"), Set.of("WARN", "ERROR", "FATAL"));
    }

    @Test
    void unmanagedConsoleKeepsItsFirstThresholdAndPartialPairDoesNotSuppressIt() throws Exception {
        for (String mode : List.of("standalone", "lookalike"))
            checkConsole(mode, true, Set.of("WARN", "ERROR", "FATAL"), Set.of());
        checkConsole("partial", true, Set.of(), Set.of());
    }

    private void checkConsole(String mode, boolean cloud, Set<String> outLevels, Set<String> errLevels)
            throws Exception {
        Path directory = Files.createDirectory(temporary.resolve(mode + "-" + cloud));
        Path out = directory.resolve("stdout.log"), err = directory.resolve("stderr.log");
        var builder = JavaProbe.process(List.of(
                        Path.of(Environment.getSystemPropertyOrEnvironment("java.home", null), "bin/java")
                                .toString(),
                        "--module-path",
                        Environment.getSystemPropertyOrEnvironment("jdk.module.path", ""),
                        "--add-modules",
                        "ALL-MODULE-PATH",
                        "--module",
                        "guice.injection.tests/" + ConsoleLoggingProbe.class.getName(),
                        mode))
                .directory(directory.toFile())
                .redirectOutput(out.toFile())
                .redirectError(err.toFile());
        builder.environment()
                .keySet()
                .removeIf(key -> !Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP").contains(key.toUpperCase(Locale.ROOT)));
        builder.environment().put("CLOUD", Boolean.toString(cloud));
        builder.environment().put("GUICEDEE_LOG_LEVEL", "TRACE");
        var process = builder.start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Console probe timed out: " + mode);
            assertEquals(0, process.exitValue(), Files.readString(err));
            assertMessages(out, outLevels);
            assertMessages(err, errLevels);
            Path file = directory.resolve("logs/system.log");
            if (cloud) assertFalse(Files.exists(file));
            else assertMessages(file, Set.of("DEBUG", "INFO", "WARN", "ERROR", "FATAL"));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void packagedInjectStartsCloudJsonLoggingWithoutJackson() throws Exception {
        Path packaged = Path.of(Environment.getSystemPropertyOrEnvironment("inject.packaged.jar", null))
                .toAbsolutePath();
        assertTrue(Files.isRegularFile(packaged), "Package Inject before running this regression test");
        Path classes = Path.of("target/classes").toAbsolutePath().normalize();
        var modules = new ArrayList<String>();
        for (String entry : Environment.getSystemPropertyOrEnvironment("jdk.module.path", "")
                .split(File.pathSeparator)) {
            Path path = Path.of(entry).toAbsolutePath().normalize();
            modules.add(path.equals(classes) ? packaged.toString() : entry);
        }
        assertTrue(modules.contains(packaged.toString()), "The child must test the packaged artifact");
        Path output = temporary.resolve("cloud-logging.log");
        var builder = JavaProbe.process(List.of(
                        Path.of(Environment.getSystemPropertyOrEnvironment("java.home", null), "bin/java")
                                .toString(),
                        "--module-path",
                        String.join(File.pathSeparator, modules),
                        "--add-modules",
                        "ALL-MODULE-PATH",
                        "--module",
                        "guice.injection.tests/" + CloudLoggingProbe.class.getName(),
                        packaged.toString()))
                .directory(temporary.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile());
        builder.environment()
                .keySet()
                .removeIf(key -> !Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP").contains(key.toUpperCase(Locale.ROOT)));
        builder.environment().put("CLOUD", "true");
        var process = builder.start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "Cloud probe timed out: " + output);
            String log = Files.readString(output);
            assertEquals(0, process.exitValue(), log);
            assertTrue(log.contains("CLOUD_LOGGING_OK"), log);
            assertTrue(log.contains("\"message\":\"cloud-inject-probe\""), log);
            assertTrue(log.contains("\"message\":\"cloud-inject-warning\""), log);
            assertTrue(log.contains("cloud-test-failure"), log);
            assertFalse(log.contains("NoClassDefFoundError"), log);
            assertFalse(log.contains("ExceptionInInitializerError"), log);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
