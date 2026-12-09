package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.Environment;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Same-JVM destroy / re-initialize contract (GuicedInjection#7). Every scenario runs in a fresh
 * JVM on the module path (real JVM shutdown hook, real service discovery) against
 * {@link LifecycleResetProbe}; the probe holds the assertions, this class checks the process
 * outcome and the JVM-exit behaviour that only the parent can observe.
 */
class LifecycleResetContractTest {
    @TempDir
    Path temporary;

    @Test
    void configAThenConfigBInTheSameJvmUsesAFreshGenerationAndOnlyB() throws Exception {
        var lines = probe("swap", 20);
        assertEquals(1, count(lines, "EV destroy:B:b-first"));
    }

    @Test
    void repeatedCyclesNeverLeakStateBetweenGenerations() throws Exception {
        probe("cycles", 40);
    }

    @Test
    void lateCompletionOfADestroyedStartupCannotMutateTheNextGeneration() throws Exception {
        probe("stale-startup", 20);
    }

    @Test
    void destroyBeforeSetupIsIdempotentAndSetupStillWorks() throws Exception {
        var lines = probe("destroy-first", 20);
        assertEquals(1, count(lines, "EV destroy:A:h"), "JVM exit repeated cleanup");
        assertEquals(1, count(lines, "EV destroy:B:h"), "JVM exit repeated cleanup");
    }

    @Test
    void setupDuringTeardownBeforeSetupFailsFastAndLaterSetupSucceeds() throws Exception {
        probe("teardown-first", 20);
    }

    @Test
    void concurrentDestroyWaitsForTheSlowHookWithoutTimeoutOrRepeat() throws Exception {
        probe("teardown-started", 30);
    }

    @Test
    void concurrentSetupAfterDestroyProducesOneInjector() throws Exception {
        probe("inject-storm", 20);
    }

    @Test
    void failingHooksDoNotBlockTheRemainingHooksOrTheNextGeneration() throws Exception {
        probe("hook-failure", 20);
    }

    @Test
    void failedStartupIsCleanedOnceAndRetryNeedsNoExplicitDestroy() throws Exception {
        probe("retry-sync", 20);
    }

    @Test
    void asynchronousStartupFailureRequiresDestroyThenRetryStartsFresh() throws Exception {
        var lines = probe("retry-async", 20);
        // B was left running: the one JVM shutdown hook owns it; A (destroyed earlier) is not repeated.
        assertEquals(1, count(lines, "EV destroy:A:h"));
        assertEquals(1, count(lines, "EV destroy:B:h"));
    }

    @Test
    void destroyRequestedDuringStartupWaitsForTheInjectorBuildThenTearsItDown() throws Exception {
        probe("destroy-during-startup", 20);
    }

    @Test
    void callerOwnedRegistrationsOutliveDestroyUntilTheOwnerRemovesThem() throws Exception {
        probe("caller-registrations", 20);
    }

    @Test
    void jvmShutdownHookDestroysOnlyTheCurrentGenerationOnce()throws Exception {
        var lines = probe("exit-owner", 20);
        assertEquals(1, count(lines, "EV destroy:A:h"));
        assertEquals(1, count(lines, "EV destroy:B:h"));
        assertTrue(lines.indexOf("EV destroy:B:h") > lines.indexOf("PROBE_OK exit-owner"), "B cleaned by the exit hook");
        assertTrue(lines.indexOf("EV destroy:A:h") < lines.indexOf("PROBE_OK exit-owner"), "A cleaned by the caller");
    }

    @Test
    void jvmExitDuringACallersTeardownWaitsForItAndDoesNotRepeatIt() throws Exception {
        var lines = probe("exit-teardown", 20);
        assertEquals(1, count(lines, "EV destroy:A:block"));
        assertEquals(1, count(lines, "EV destroy-end:A:block"), "Exit did not wait for the running cleanup");
    }

    static long count(List<String> lines, String exact) {
        return Collections.frequency(lines, exact);
    }

    List<String> probe(String mode, int timeoutSeconds) throws Exception {
        Files.writeString(temporary.resolve(".env"), "GUICEDEE_LIFECYCLE_FIXTURE=true\n");
        Files.writeString(temporary.resolve(".env.local"), "GUICEDEE_LIFECYCLE_FIXTURE=true\n");
        Path output = Path.of("target/lifecycle-reset-" + mode + ".log").toAbsolutePath();
        Path logging = temporary.resolve("log4j2.xml");
        Files.writeString(logging, """
            <Configuration><Appenders><Console name="fixture"><PatternLayout pattern="%level %logger %msg%n"/></Console></Appenders>
            <Loggers><Root level="fatal"><AppenderRef ref="fixture"/></Root></Loggers></Configuration>
            """);
        var builder = new ProcessBuilder(List.of(
                        Path.of(Environment.getSystemPropertyOrEnvironment("java.home", null), "bin/java")
                                .toString(),
                        "-Dlog4j2.configurationFile=" + logging.toUri(),
                        "--module-path",
                        Environment.getSystemPropertyOrEnvironment("jdk.module.path", null),
                        "--add-modules",
                        "ALL-MODULE-PATH",
                        "--module",
                        "guice.injection.tests/" + LifecycleResetProbe.class.getName(),
                        mode))
                .directory(temporary.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile());
        builder.environment()
                .keySet()
                .removeIf(key -> !Set.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP").contains(key.toUpperCase(Locale.ROOT)));
        var process = builder.start();
        try {
            assertTrue(process.waitFor(timeoutSeconds, TimeUnit.SECONDS), "Probe hung (cleanup or exit never completed): " + output);
            var lines = Files.readAllLines(output);
            assertEquals(0, process.exitValue(), "Probe failed: " + output + "\n" + String.join("\n", lines));
            assertTrue(lines.contains("PROBE_OK " + mode), "Assertions not reached: " + output);
            return lines;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
