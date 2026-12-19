package com.guicedee.guicedinjection;

import com.guicedee.client.Environment;
import com.guicedee.client.IGuiceContext;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.apache.logging.log4j.LogManager;

/** Process entry boundary. Returns after startup; failed startup cleans up and exits unsuccessfully. */
public final class GuiceApplication {
    private GuiceApplication() {}

    /**
     * Starts Guiced using the configured discovery providers without additional preparation.
     * Use {@link #run(Class)} to apply application annotation defaults and register its module.
     */
    public static void run() {
        run(() -> {});
    }

    /** Applies application annotation defaults before context discovery, then registers and starts it. */
    public static void run(Class<?> applicationClass) {
        run(applicationClass, () -> {});
    }

    /** As above, with additional preparation before injection. */
    public static void run(Class<?> applicationClass, Runnable preparation) {
        Objects.requireNonNull(applicationClass, "applicationClass");
        Objects.requireNonNull(preparation, "preparation");
        Environment.configureApplication(applicationClass);
        run(() -> {
            IGuiceContext.registerModule(applicationClass);
            preparation.run();
        });
    }

    /**
     * Runs preparation and injection within GUICEDEE_STARTUP_TIMEOUT_SECONDS (default 300).
     * Failure has GUICEDEE_FAILED_STARTUP_CLEANUP_SECONDS (default 45) to stop the process,
     * including cleanup and JVM shutdown hooks. This method is for main entry points only.
     */
    public static void run(Runnable preparation) {
        Objects.requireNonNull(preparation);
        long applicationStarted = StartupDiagnostics.begin();
        var context = new AtomicReference<IGuiceContext>();
        var phase = new AtomicReference<>("deadline configuration");
        Thread startup = null;
        int cleanupSeconds = 45;
        String failedPhase = null;
        try {
            cleanupSeconds = seconds("GUICEDEE_FAILED_STARTUP_CLEANUP_SECONDS", 45, 120);
            int startupSeconds = seconds("GUICEDEE_STARTUP_TIMEOUT_SECONDS", 300, 7200);
            var ready = new CompletableFuture<Void>();
            // Preserve normal non-daemon inheritance for resources created by startup hooks.
            startup = Thread.ofPlatform()
                    .daemon(false)
                    .name("guicedee-application-startup")
                    .uncaughtExceptionHandler((thread, failure) -> ready.completeExceptionally(failure))
                    .start(() -> initialize(preparation, context, phase, ready));
            ready.get(startupSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            failedPhase = "interrupted startup";
        } catch (TimeoutException expired) {
            failedPhase = "startup deadline exceeded";
        } catch (ExecutionException | RuntimeException failed) {
            failedPhase = phase.get();
        }

        if (failedPhase == null) {
            recordStartupOutcome(context.get(), applicationStarted, true);
        } else {
            stopFailedStartup(startup, context.get(), failedPhase, cleanupSeconds, applicationStarted);
        }
    }

    private static void initialize(Runnable preparation, AtomicReference<IGuiceContext> context,
            AtomicReference<String> phase, CompletableFuture<Void> ready) {
        phase.set("context discovery");
        var active = StartupDiagnostics.measure("context-discovery", IGuiceContext::instance);
        context.set(active);
        phase.set("application preparation");
        StartupDiagnostics.measure("application-preparation", () -> {
            preparation.run();
            return null;
        });
        phase.set("injector initialization");
        active.inject();
        phase.set("asynchronous startup");
        active.getLoadingFinished().onComplete(result -> {
            if (result.succeeded()) ready.complete(null);
            else ready.completeExceptionally(result.cause());
        });
    }

    private static void recordStartupOutcome(IGuiceContext context, long started, boolean succeeded) {
        StartupDiagnostics.end("application-startup", started, succeeded);
        if (context instanceof GuiceContext active) active.writeStartupDiagnostics();
    }

    private static void stopFailedStartup(Thread startup, IGuiceContext context, String phase, int cleanupSeconds,
            long started) {
        // A stuck cleanup hook or JVM shutdown hook must not leave a failed process serving traffic.
        Thread.ofPlatform().daemon().name("guicedee-failed-startup-deadline").start(() -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(cleanupSeconds);
            long remaining;
            while ((remaining = deadline - System.nanoTime()) > 0) {
                LockSupport.parkNanos(remaining);
                Thread.interrupted(); // Clear the interrupt so the watchdog can park until its deadline.
            }
            Runtime.getRuntime().halt(1);
        });
        boolean interrupted = Thread.interrupted();
        try {
            recordStartupOutcome(context, started, false);
            LogManager.getLogger(GuiceApplication.class)
                    .error("Application startup failed during {}; shutting down", phase);
            if (startup != null) startup.interrupt();
            if (context != null) context.destroy();
        } catch (RuntimeException failedCleanup) {
            LogManager.getLogger(GuiceApplication.class).error("Application startup cleanup failed");
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
            System.exit(1);
        }
    }

    private static int seconds(String name, int fallback, int maximum) {
        try {
            String value = Environment.getSystemPropertyOrEnvironment(name, Integer.toString(fallback));
            if (!value.matches("[1-9]\\d{0,3}")) throw new IllegalArgumentException();
            int seconds = Integer.parseInt(value);
            if (seconds > maximum) throw new IllegalArgumentException();
            return seconds;
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Invalid application startup deadline");
        }
    }
}
