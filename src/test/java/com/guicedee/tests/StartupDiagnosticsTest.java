package com.guicedee.tests;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.guicedinjection.GuiceApplication;
import com.guicedee.guicedinjection.GuiceContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StartupDiagnosticsTest {
    @TempDir
    Path temporary;

    @Test
    void recordsSuccessfulStartupWithScanAndInjectorInventories() throws Exception {
        String log = runProbe("scan", "30", 0);
        assertTrue(log.contains("PROBE_READY"), log);
        var report = readReport();
        assertTrue(report.contains("\"schemaVersion\":1"));
        assertTrue(report.contains("\"instrumented\":true"));
        assertTrue(report.contains("\"performed\":true"));
        assertTrue(report.contains("\"classes\":[{"));
        assertTrue(report.contains("\"available\":true"));
        assertTrue(report.contains("\"bindings\":[{"));
        assertEvent(report, "application-startup", true);
        assertEvent(report, "application-preparation", true);
    }

    @Test
    void recordsPreparationFailureWithoutExposingTheExceptionOrReportingReadiness() throws Exception {
        String log = runProbe("failure", "30", 1);
        assertTrue(log.contains("Application startup failed during application preparation"), log);
        assertFalse(log.contains("fixture exception detail"), log);
        assertFalse(log.contains("PROBE_READY"), log);
        var report = readReport();
        assertTrue(report.contains("\"performed\":false"));
        assertTrue(report.contains("\"available\":false"));
        assertEvent(report, "application-startup", false);
        assertEvent(report, "application-preparation", false);
    }

    @Test
    void timesOutBlockedPreparation() throws Exception {
        String log = runProbe("blocked", "1", 1);
        assertTrue(log.contains("Application startup failed during startup deadline exceeded"), log);
        assertFalse(log.contains("PROBE_READY"), log);
        assertEvent(readReport(), "application-startup", false);
    }

    @Test
    void rejectsInvalidDeadlineBeforeStartingTheContext() throws Exception {
        String log = runProbe("scan", "7201", 1);
        assertTrue(log.contains("Application startup failed during deadline configuration"), log);
        assertFalse(Files.exists(temporary.resolve("startup.json")));
    }

    private String runProbe(String mode, String timeout, int expectedExit) throws Exception {
        Path output = temporary.resolve("probe.log");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var builder = JavaProbe.process(List.of(java,
                        "-DGUICEDEE_DISCOVERY_MODE=scan",
                        "-DGUICEDEE_DIAGNOSTICS_DIR=" + temporary,
                        "-DGUICEDEE_STARTUP_TIMEOUT_SECONDS=" + timeout,
                        "--module-path", System.getProperty("jdk.module.path"),
                        "--add-modules", "ALL-MODULE-PATH",
                        "--module", "guice.injection.tests/" + Probe.class.getName(), mode))
                .directory(temporary.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile());
        builder.environment().keySet().removeIf(
                key -> !Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP").contains(key.toUpperCase(Locale.ROOT)));
        var process = builder.start();
        try {
            assertTrue(process.waitFor(35, SECONDS), "Startup diagnostics probe timed out: " + output);
            String log = Files.readString(output);
            assertEquals(expectedExit, process.exitValue(), log);
            return log;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, SECONDS);
            }
        }
    }

    private String readReport() throws Exception {
        return Files.readString(temporary.resolve("startup.json"));
    }

    private static void assertEvent(String report, String phase, boolean succeeded) {
        var event = Pattern.compile("\\{[^{}]*\"phase\":\"" + Pattern.quote(phase) + "\"[^{}]*}").matcher(report);
        assertTrue(event.find(), "Missing " + phase + " event");
        assertTrue(event.group().contains("\"success\":" + succeeded), event.group());
    }

    public static final class Probe {
        public static void main(String[] args) {
            GuiceApplication.run(Probe.class, () -> {
                switch (args[0]) {
                    case "failure" -> throw new IllegalStateException("fixture exception detail");
                    case "blocked" -> awaitInterruption();
                    case "scan" -> GuiceContext.instance().getConfig().setClasspathScanning(true);
                    default -> throw new IllegalArgumentException(args[0]);
                }
            });
            if (GuiceContext.instance().existingInjector().isEmpty()) {
                throw new AssertionError("Startup returned without an injector");
            }
            GuiceContext.instance().destroy();
            System.out.println("PROBE_READY");
        }

        private static void awaitInterruption() {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
    }
}
