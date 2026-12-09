package com.guicedee.tests;

import com.google.inject.AbstractModule;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Scopes;
import com.google.inject.name.Names;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.IGuiceConfig;
import com.guicedee.client.services.lifecycle.*;
import com.guicedee.guicedinjection.GuiceApplication;
import com.guicedee.guicedinjection.GuiceConfig;
import com.guicedee.guicedinjection.GuiceContext;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Disposable same-JVM destroy / re-initialize contract fixture (issue GuicedInjection#7).
 *
 * <p>Runs in a fresh JVM on the module path so the real JVM shutdown hook and the real service
 * discovery entry point ({@code IGuiceContext.getContext()}) are exercised. Configuration "A" and
 * "B" are different configurators, Guice modules, pre/post startup hooks and pre-destroy hooks
 * seeded through the framework's service cache (no application or external resources involved).
 * Every deterministic lifecycle step is appended to {@link #life} and echoed as {@code EV ...}.
 */
public final class LifecycleResetProbe {
    /** Deterministic lifecycle events (written from the thread that drives the lifecycle step). */
    static final List<String> life = new CopyOnWriteArrayList<>();
    /** Events written from asynchronous startup callbacks. */
    static final List<String> async = new CopyOnWriteArrayList<>();

    static final Map<String, CompletableFuture<Boolean>> gates = new ConcurrentHashMap<>();
    static final AtomicInteger ids = new AtomicInteger();
    static volatile Vertx vertx;
    static volatile boolean blockModule;

    static void ev(String text) {
        life.add(text);
        System.out.println("EV " + text);
    }

    static void aev(String text) {
        async.add(text);
        System.out.println("AEV " + text);
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static CompletableFuture<Boolean> gate(String key) {
        return gates.computeIfAbsent(key, k -> new CompletableFuture<>());
    }

    /** Completes both post-startup groups of a configuration. */
    static void open(String label) {
        gate(label + "1").complete(true);
        gate(label + "2").complete(true);
    }

    static void await(String what, java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("Timed out waiting for " + what);
            Thread.sleep(10);
        }
    }

    static void settle() throws InterruptedException {
        Thread.sleep(400);
    }

    static boolean has(List<String> events, String text) {
        return events.contains(text);
    }

    // ------------------------------------------------------------------ entry point

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        try {
            Class.forName("com.guicedee.client.scopes.CallScoper");
            vertx = Vertx.vertx();
            try {
                switch (mode) {
                    case "swap" -> swap();
                    case "cycles" -> cycles();
                    case "stale-startup" -> staleStartup();
                    case "destroy-first" -> destroyFirst();
                    case "teardown-first" -> teardownFirst();
                    case "teardown-started" -> teardownStarted();
                    case "inject-storm" -> injectStorm();
                    case "hook-failure" -> hookFailure();
                    case "retry-sync" -> retrySync();
                    case "retry-async" -> retryAsync();
                    case "destroy-during-startup" -> destroyDuringStartup();
                    case "caller-registrations" -> callerRegistrations();
                    case "exit-owner" -> exitOwner();
                    case "exit-teardown" -> exitTeardown();
                    default -> throw new IllegalArgumentException(mode);
                }
            } finally {
                vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            }
            System.out.println("PROBE_OK " + mode);
        } catch (Throwable failure) {
            failure.printStackTrace(System.out);
            System.out.flush();
            Runtime.getRuntime().halt(2);
        }
    }

    // ------------------------------------------------------------------ scenarios

    /** Config A -> readiness -> DI -> destroy -> config B, through GuiceApplication.run and inject(). */
    static void swap() throws Exception {
        open("A");
        // Public entry point #1: main-style bootstrap; context obtained through SPI discovery.
        GuiceApplication.run(() -> seed("A", new Hook("A", "late", 30, Behaviour.LOOKUP), new Hook("A", "early", 10, Behaviour.LOOKUP)));

        var ctx = IGuiceContext.getContext();
        Injector injA = ctx.inject();
        check(ctx.inject() == injA, "inject() must be stable within a generation");
        Svc svcA = IGuiceContext.get(Svc.class);
        check(svcA == IGuiceContext.get(Svc.class) && svcA == injA.getInstance(Svc.class), "A singleton unstable");
        check(label(injA).equals("A"), "A label");
        var config = (GuiceConfig<?>) ctx.getConfig();
        check(config.isFieldInfo() && !config.isMethodInfo(), "Config A not applied");
        var readyA = ctx.getLoadingFinished();
        check(readyA.succeeded(), "A not ready after GuiceApplication.run");

        ctx.destroy();
        ev("returned:A");
        check(ctx.existingInjector().isEmpty(), "Injector retained");
        check(IGuiceContext.getAllLoadedServices().isEmpty(), "Service cache retained");
        check(!config.isFieldInfo() && !config.isMethodInfo(), "Config A leaked past destroy");
        check(readyA.succeeded(), "Stale readiness handle changed");

        // Public entry point #2: inject() with config B whose readiness is gated.
        gate("B2").complete(true);
        seed("B", new Hook("B", "b-second", 6, Behaviour.LOOKUP), new Hook("B", "b-first", 5, Behaviour.LOOKUP));
        Injector injB = ctx.inject();
        check(injB != injA, "B reused A's injector");
        Svc svcB = IGuiceContext.get(Svc.class);
        check(svcB != svcA && svcB.id != svcA.id, "B reused A's singleton");
        check(label(injB).equals("B") && label(IGuiceContext.getContext().inject()).equals("B"), "B label");
        check(config.isMethodInfo() && !config.isFieldInfo(), "Config B not applied alone");
        var readyB = ctx.getLoadingFinished();
        await("B post-load", () -> has(async, "subscribed:B1"));
        check(!readyB.isComplete(), "B readiness inherited A's completed state");
        check(readyA.succeeded(), "A readiness changed by B");

        // Stale handles: A's injector is its own closed world; it cannot reach B.
        check(injA.getInstance(Svc.class) == svcA, "A singleton changed");
        check(label(injA).equals("A"), "A injector now resolves B");
        check(IGuiceContext.get(Svc.class) == svcB && ctx.inject() == injB, "B changed by stale handle use");
        check(!life.contains("destroy:B:b-first"), "B hooks ran early");
        check(!readyB.isComplete(), "B readiness changed by stale handle use");

        gate("B1").complete(true);
        readyB.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        ctx.destroy();
        ctx.destroy();
        ev("returned:B");
        check(readyA.succeeded() && readyB.succeeded(), "Completed readiness handles must stay completed");

        List<String> expected = List.of(
                "cfg:A", "module:A", "destroy:A:early", "destroy-end:A:early", "destroy:A:late", "destroy-end:A:late", "returned:A",
                "cfg:B", "module:B", "destroy:B:b-first", "destroy-end:B:b-first", "destroy:B:b-second", "destroy-end:B:b-second", "returned:B");
        check(life.equals(expected), "Wrong lifecycle sequence: " + life);
    }

    /** Alternating A/B generations: nothing leaks, every hook runs once per generation, in order. */
    static void cycles() throws Exception {
        var ctx = IGuiceContext.getContext();
        var injectors = Collections.newSetFromMap(new IdentityHashMap<Injector, Boolean>());
        var singletons = Collections.newSetFromMap(new IdentityHashMap<Svc, Boolean>());
        var readiness = new ArrayList<io.vertx.core.Future<Void>>();
        for (int cycle = 0; cycle < 6; cycle++) {
            String label = cycle % 2 == 0 ? "A" : "B";
            String key = label + cycle;
            gates.clear();
            seed(label, new Hook(label + cycle, "h2", 2, Behaviour.LOOKUP), new Hook(label + cycle, "h1", 1, Behaviour.LOOKUP));
            // The generation's own post-startup completes on gate "<label>1".
            open(label);
            Injector injector = ctx.inject();
            check(injectors.add(injector), "Injector reused in cycle " + cycle);
            Svc svc = IGuiceContext.get(Svc.class);
            check(singletons.add(svc), "Singleton reused in cycle " + cycle);
            check(label(injector).equals(label), "Wrong generation in cycle " + cycle);
            ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            readiness.add(ctx.getLoadingFinished());
            ctx.destroy();
            ctx.destroy();
            check(ctx.existingInjector().isEmpty(), "Injector retained in cycle " + cycle);
            for (var earlier : readiness) check(earlier.succeeded(), "Earlier readiness changed in cycle " + cycle);
        }
        for (int cycle = 0; cycle < 6; cycle++) {
            String label = cycle % 2 == 0 ? "A" : "B";
            check(Collections.frequency(life, "destroy:" + label + cycle + ":h1") == 1, "h1 count cycle " + cycle);
            check(Collections.frequency(life, "destroy:" + label + cycle + ":h2") == 1, "h2 count cycle " + cycle);
            check(life.indexOf("destroy:" + label + cycle + ":h1") < life.indexOf("destroy:" + label + cycle + ":h2"), "order cycle " + cycle);
        }
        check(Collections.frequency(life, "module:A") == 3 && Collections.frequency(life, "module:B") == 3, "Module configure counts");
    }

    /** Destroy while A's startup is pending; A's late completion must not touch B. */
    static void staleStartup() throws Exception {
        var ctx = IGuiceContext.getContext();
        seed("A", new Hook("A", "h", 1, Behaviour.LOOKUP));
        Injector injA = ctx.inject();
        var readyA = ctx.getLoadingFinished();
        await("A post-subscribe", () -> has(async, "subscribed:A1"));
        check(!readyA.isComplete(), "A ready early");

        ctx.destroy();
        check(readyA.failed() && String.valueOf(readyA.cause()).contains("stopping"), "A readiness must fail on destroy: " + readyA.cause());

        gate("B2").complete(true);
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        Injector injB = ctx.inject();
        var readyB = ctx.getLoadingFinished();
        await("B post-subscribe", () -> has(async, "subscribed:B1"));
        check(injB != injA && !readyB.isComplete(), "B must start fresh and pending");

        gate("A1").complete(true); // A's superseded startup finishes late
        settle();
        check(!has(async, "subscribed:A2") && !has(async, "post-load:A2"), "A's later startup group ran after destroy: " + async);
        check(!readyB.isComplete(), "A's late completion completed B's readiness");
        check(ctx.inject() == injB && !life.contains("destroy:B:h"), "A's late completion disturbed B");
        check(readyA.failed(), "A readiness changed after late completion");

        gate("B1").complete(true);
        readyB.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:h") == 1 && Collections.frequency(life, "destroy:B:h") == 1, "hook counts " + life);
    }

    /** Destroy before any setup, repeated, then a normal setup. */
    static void destroyFirst() throws Exception {
        var ctx = IGuiceContext.getContext();
        seed("A", new Hook("A", "h", 1, Behaviour.LOOKUP));
        ctx.destroy();
        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:h") == 1, "destroy before setup ran its hook " + life);
        check(ctx.existingInjector().isEmpty() && IGuiceContext.getAllLoadedServices().isEmpty(), "state after early destroy");
        try {
            IGuiceContext.get(Svc.class);
            throw new AssertionError("Lookup restarted a destroyed context");
        } catch (IllegalStateException expected) {
        }
        check(!life.contains("cfg:A"), "destroy before setup started A");

        open("B");
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        Injector injB = ctx.inject();
        check(label(injB).equals("B") && !life.contains("module:A"), "B setup after early destroy");
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:h") == 1 && Collections.frequency(life, "destroy:B:h") == 1, "counts " + life);
    }

    /** Setup requested while a destroy-before-setup teardown is still running. */
    static void teardownFirst() throws Exception {
        var ctx = IGuiceContext.getContext();
        seed("A", new Hook("A", "block", 1, Behaviour.BLOCK));
        var destroyer = Thread.ofPlatform().name("destroyer").start(ctx::destroy);
        await("hook entered", () -> life.contains("destroy:A:block"));

        long started = System.nanoTime();
        try {
            ctx.inject();
            throw new AssertionError("Setup accepted during teardown");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains("stopped"), "Wrong refusal " + expected.getMessage());
        }
        check(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 2, "Setup during teardown must fail fast, not wait");
        check(ctx.existingInjector().isEmpty() && !life.contains("cfg:A"), "Setup during teardown created state");
        check(destroyer.isAlive(), "Teardown finished early");

        gate("hook:A:block").complete(true);
        destroyer.join(10_000);
        check(!destroyer.isAlive(), "Teardown never completed");

        open("B");
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        Injector injB = ctx.inject();
        check(label(injB).equals("B"), "Setup after teardown completed");
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:block") == 1 && Collections.frequency(life, "destroy:B:h") == 1, "counts " + life);
    }

    /** A started generation is torn down by a slow hook while other threads destroy and call inject(). */
    static void teardownStarted() throws Exception {
        var ctx = IGuiceContext.getContext();
        open("A");
        seed("A", new Hook("A", "block", 1, Behaviour.BLOCK), new Hook("A", "after", 2, Behaviour.LOOKUP));
        Injector injA = ctx.inject();
        Svc svcA = IGuiceContext.get(Svc.class);
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

        var first = Thread.ofPlatform().name("destroyer-0").start(ctx::destroy);
        await("hook entered", () -> life.contains("destroy:A:block"));
        var waiters = new ArrayList<Thread>();
        for (int i = 1; i <= 8; i++) {
            int index = i;
            waiters.add(Thread.ofPlatform().name("destroyer-" + i).start(() -> {
                ctx.destroy();
                ev("destroyer-returned:" + index);
            }));
        }
        // The departing injector stays available to hooks (and, deliberately, to any inject() call).
        check(ctx.inject() == injA && IGuiceContext.get(Svc.class) == svcA, "Departing injector unavailable to teardown work");

        waiters.get(0).interrupt(); // join() is not interruptible
        Thread.sleep(1200); // no timeout: waiters stay blocked while the hook is slow
        for (var waiter : waiters) check(waiter.isAlive(), "Concurrent destroy returned before cleanup completed");
        check(first.isAlive(), "Owner returned early");
        check(Collections.frequency(life, "destroy:A:block") == 1, "Hook entered twice");

        gate("hook:A:block").complete(true);
        first.join(10_000);
        for (var waiter : waiters) waiter.join(10_000);
        check(!first.isAlive() && waiters.stream().noneMatch(Thread::isAlive), "Destroy callers never completed");
        int ended = life.indexOf("destroy-end:A:after");
        check(ended > life.indexOf("destroy-end:A:block"), "Hooks out of order " + life);
        for (int i = 1; i <= 8; i++)
            check(life.indexOf("destroyer-returned:" + i) > ended, "Destroyer " + i + " returned before completion " + life);
        check(ctx.existingInjector().isEmpty(), "Injector retained");
        check(Collections.frequency(life, "destroy:A:after") == 1, "Hook repeated");

        open("B");
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        Injector injB = ctx.inject();
        check(injB != injA && IGuiceContext.get(Svc.class) != svcA, "B reused A state");
    }

    /** Many threads set up simultaneously after a destroy: one injector, one configure. */
    static void injectStorm() throws Exception {
        var ctx = IGuiceContext.getContext();
        open("A");
        seed("A", new Hook("A", "h", 1, Behaviour.LOOKUP));
        Injector injA = ctx.inject();
        ctx.destroy();

        open("B");
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(8);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<Injector>>();
            for (int i = 0; i < 8; i++)
                futures.add(pool.submit(() -> {
                    start.await();
                    return ctx.inject();
                }));
            start.countDown();
            var distinct = Collections.newSetFromMap(new IdentityHashMap<Injector, Boolean>());
            for (var future : futures) distinct.add(future.get(20, TimeUnit.SECONDS));
            check(distinct.size() == 1 && !distinct.contains(injA), "Concurrent setup produced " + distinct.size() + " injectors");
        } finally {
            pool.shutdownNow();
        }
        check(Collections.frequency(life, "module:B") == 1 && Collections.frequency(life, "cfg:B") == 1, "B configured more than once " + life);
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        ctx.destroy();
    }

    /** Throwing hooks never stop the remaining hooks or a later generation. */
    static void hookFailure() throws Exception {
        var ctx = IGuiceContext.getContext();
        open("A");
        seed("A",
                new Hook("A", "h1-throws", 1, Behaviour.THROW),
                new Hook("A", "h2-error", 2, Behaviour.THROW_ERROR),
                new Hook("A", "h3-ok", 3, Behaviour.LOOKUP));
        Injector injA = ctx.inject();
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        ctx.destroy(); // must return normally
        ev("returned:A");
        check(life.indexOf("destroy:A:h3-ok") > life.indexOf("destroy:A:h2-error")
                        && life.indexOf("destroy:A:h2-error") > life.indexOf("destroy:A:h1-throws"),
                "Failing hooks changed ordering/continuation " + life);
        check(ctx.existingInjector().isEmpty() && IGuiceContext.getAllLoadedServices().isEmpty(), "Failing hooks left state");
        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:h1-throws") == 1, "Failed hook retried");

        open("B");
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        Injector injB = ctx.inject();
        check(injB != injA && label(injB).equals("B"), "B not fresh after failing hooks");
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:h1-throws") == 1 && Collections.frequency(life, "destroy:B:h") == 1, "counts " + life);
    }

    /** destroy() requested while the injector is still being built waits for it, then tears that generation down. */
    static void destroyDuringStartup() throws Exception {
        var ctx = IGuiceContext.getContext();
        blockModule = true;
        gate("B2").complete(true);
        gate("A2").complete(true);
        seed("A", new Hook("A", "h", 1, Behaviour.LOOKUP)); // A1 stays pending so readiness is deterministic
        var starter = Thread.ofPlatform().name("starter").start(() -> {
            try {
                ctx.inject();
            } catch (Throwable ignored) {
            }
        });
        await("module build entered", () -> life.contains("module:A"));
        var destroyer = Thread.ofPlatform().name("destroyer").start(ctx::destroy);
        Thread.sleep(600);
        check(destroyer.isAlive() && !life.contains("destroy:A:h"), "destroy() did not wait for the in-flight startup");
        gate("module:A").complete(true);
        starter.join(10_000);
        destroyer.join(10_000);
        check(!starter.isAlive() && !destroyer.isAlive(), "startup/destroy never completed");
        check(Collections.frequency(life, "destroy:A:h") == 1 && ctx.existingInjector().isEmpty(), "A not torn down once: " + life);
        check(ctx.getLoadingFinished().failed(), "Torn-down startup reported ready");

        blockModule = false;
        gate("B1").complete(true);
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        Injector injB = ctx.inject();
        check(label(injB).equals("B"), "B after destroy during startup");
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:h") == 1 && Collections.frequency(life, "destroy:B:h") == 1, "counts " + life);
    }

    /** Caller-owned registrations (IGuiceContext.registerModule) deliberately outlive destroy. */
    static void callerRegistrations() throws Exception {
        var ctx = IGuiceContext.getContext();
        var extra = new AbstractModule() {
            protected void configure() {
                bind(String.class).annotatedWith(Names.named("extra")).toInstance("registered-by-caller");
            }
        };
        IGuiceContext.registerModule(extra);
        open("A");
        seed("A", new Hook("A", "h", 1, Behaviour.LOOKUP));
        Injector injA = ctx.inject();
        check(injA.getInstance(Key.get(String.class, Names.named("extra"))).equals("registered-by-caller"), "Registration missing in A");
        ctx.destroy();
        check(IGuiceContext.modules.contains(extra), "destroy() must not drop caller-owned registrations");

        open("B");
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        Injector injB = ctx.inject();
        check(injB.getInstance(Key.get(String.class, Names.named("extra"))).equals("registered-by-caller"), "Registration not carried to B");
        ctx.destroy();

        IGuiceContext.modules.remove(extra); // the owner removes it: only then is B/C free of A's registration
        open("A");
        seed("A", new Hook("A", "h2", 1, Behaviour.LOOKUP));
        Injector injC = ctx.inject();
        check(injC.getExistingBinding(Key.get(String.class, Names.named("extra"))) == null, "Removed registration still active");
        ctx.destroy();
    }

    /** Partial startup failure inside injector creation, then retry with B and no explicit destroy. */
    static void retrySync() throws Exception {
        var ctx = IGuiceContext.getContext();
        seedWithPre("A", new Pre("A", "opens", 1, false), new Pre("A", "fails", 2, true));
        IGuiceContext.getAllLoadedServices().put(IGuicePreDestroy.class, Set.of(new Hook("A", "close", 1, Behaviour.LOOKUP)));
        try {
            ctx.inject();
            throw new AssertionError("Failed startup accepted");
        } catch (RuntimeException expected) {
        }
        var readyA = ctx.getLoadingFinished();
        check(readyA.failed(), "Failed startup reported ready");
        check(ctx.existingInjector().isEmpty(), "Failed startup retained an injector");
        check(life.indexOf("pre:A:opens") < life.indexOf("pre:A:fails") && Collections.frequency(life, "destroy:A:close") == 1,
                "Partial startup not cleaned exactly once " + life);
        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:close") == 1, "Cleanup repeated");

        open("B");
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        Injector injB = ctx.inject(); // retry: no explicit destroy needed after a failed startup
        check(label(injB).equals("B") && !life.contains("module:A"), "Retry reused failed generation");
        var readyB = ctx.getLoadingFinished();
        readyB.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        check(readyA.failed() && readyB.succeeded(), "Readiness generations mixed");
        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:close") == 1 && Collections.frequency(life, "destroy:B:h") == 1, "counts " + life);
    }

    /** Asynchronous post-startup failure: injector stays until the caller destroys, then B starts fresh. */
    static void retryAsync() throws Exception {
        var ctx = IGuiceContext.getContext();
        gate("A1").complete(true);
        gate("A2").completeExceptionally(new IllegalStateException("fixture-async-failure"));
        seed("A", new Hook("A", "h", 1, Behaviour.LOOKUP));
        Injector injA = ctx.inject();
        var readyA = ctx.getLoadingFinished();
        await("A readiness failure", readyA::failed);
        check(String.valueOf(readyA.cause()).contains("fixture-async-failure"), "Wrong failure " + readyA.cause());
        check(ctx.inject() == injA && !life.contains("destroy:A:h"), "Async failure must not silently restart or destroy");

        ctx.destroy();
        check(Collections.frequency(life, "destroy:A:h") == 1, "Cleanup after async failure");
        open("B");
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        Injector injB = ctx.inject();
        check(injB != injA && label(injB).equals("B"), "Retry reused failed generation");
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        check(readyA.failed(), "Stale readiness recovered");
        // Leave B running: the JVM shutdown hook owns its cleanup.
    }

    /** A destroyed, B left running: the single JVM hook destroys B only, once. */
    static void exitOwner() throws Exception {
        var ctx = IGuiceContext.getContext();
        open("A");
        seed("A", new Hook("A", "h", 1, Behaviour.LOOKUP));
        ctx.inject();
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        ctx.destroy();
        open("B");
        seed("B", new Hook("B", "h", 1, Behaviour.LOOKUP));
        ctx.inject();
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        check(Collections.frequency(life, "destroy:B:h") == 0, "B destroyed before exit");
    }

    /** JVM exit while a caller's destroy is still running: the hook waits for that cleanup, no repeat. */
    static void exitTeardown() throws Exception {
        var ctx = IGuiceContext.getContext();
        open("A");
        seed("A", new Hook("A", "block", 1, Behaviour.BLOCK));
        ctx.inject();
        ctx.getLoadingFinished().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        Thread.ofPlatform().daemon().name("caller-destroy").start(ctx::destroy);
        await("hook entered", () -> life.contains("destroy:A:block"));
        Thread.ofPlatform().daemon().name("release").start(() -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException ignored) {
            }
            gate("hook:A:block").complete(true);
        });
        // main returns now: JVM exit runs the hook, which must wait for and not repeat the cleanup.
    }

    // ------------------------------------------------------------------ fixtures

    static String label(Injector injector) {
        return injector.getInstance(Key.get(String.class, Names.named("label")));
    }

    static void seed(String label, Hook... hooks) {
        seedWithPre(label, new Pre[0], hooks);
    }

    static void seedWithPre(String label, Pre... pres) {
        seedWithPre(label, pres, new Hook[0]);
    }

    static void seedWithPre(String label, Pre[] pres, Hook... hooks) {
        var context = IGuiceContext.getContext();
        ((GuiceConfig<?>) context.getConfig()).setClasspathScanning(false).setServiceLoadWithClassPath(false);
        var cache = IGuiceContext.getAllLoadedServices();
        cache.put(IGuiceConfigurator.class, Set.of(new Cfg(label)));
        cache.put(IGuicePreStartup.class, new LinkedHashSet<>(List.of(pres)));
        cache.put(IGuiceModule.class, Set.of(new Mod(label)));
        cache.put(IGuicePostStartup.class, label.startsWith("A") ? new LinkedHashSet<>(List.of(new PostA1(), new PostA2())) : new LinkedHashSet<>(List.of(new PostB1(), new PostB2())));
        cache.put(IGuicePreDestroy.class, new LinkedHashSet<>(List.of(hooks)));
    }

    enum Behaviour {
        LOOKUP,
        BLOCK,
        THROW,
        THROW_ERROR
    }

    public static final class Cfg implements IGuiceConfigurator<Cfg> {
        final String label;

        Cfg(String label) {
            this.label = label;
        }

        public IGuiceConfig<?> configure(IGuiceConfig<?> config) {
            ev("cfg:" + label);
            var typed = (GuiceConfig<?>) config;
            if (label.startsWith("A")) typed.setFieldInfo(true);
            else typed.setMethodInfo(true);
            return config;
        }
    }

    public static final class Mod extends AbstractModule implements IGuiceModule<Mod> {
        final String label;

        Mod(String label) {
            this.label = label;
        }

        protected void configure() {
            ev("module:" + label);
            if (blockModule) {
                try {
                    gate("module:" + label).get(20, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            bind(Vertx.class).toInstance(vertx);
            bind(String.class).annotatedWith(Names.named("label")).toInstance(label.substring(0, 1));
            bind(Svc.class).in(Scopes.SINGLETON);
        }
    }

    public static final class Svc {
        final int id = ids.incrementAndGet();
    }

    public static final class Pre implements IGuicePreStartup<Pre> {
        final String label, name;
        final int order;
        final boolean fail;

        Pre(String label, String name, int order, boolean fail) {
            this.label = label;
            this.name = name;
            this.order = order;
            this.fail = fail;
        }

        public Integer sortOrder() {
            return order;
        }

        public List<Future<Boolean>> onStartup() {
            ev("pre:" + label + ":" + name);
            if (fail) throw new IllegalStateException("fixture-pre-failure");
            return List.of(Future.succeededFuture(true));
        }
    }

    abstract static class Post implements IGuicePostStartup<Post> {
        abstract String key();

        public List<Uni<Boolean>> postLoad() {
            aev("post-load:" + key());
            return List.of(Uni.createFrom()
                    .completionStage(gate(key()))
                    .onSubscription()
                    .invoke(() -> aev("subscribed:" + key())));
        }
    }

    public static final class PostA1 extends Post {
        public Integer sortOrder() {
            return 10;
        }

        String key() {
            return "A1";
        }
    }

    public static final class PostA2 extends Post {
        public Integer sortOrder() {
            return 20;
        }

        String key() {
            return "A2";
        }
    }

    public static final class PostB1 extends Post {
        public Integer sortOrder() {
            return 10;
        }

        String key() {
            return "B1";
        }
    }

    public static final class PostB2 extends Post {
        public Integer sortOrder() {
            return 20;
        }

        String key() {
            return "B2";
        }
    }

    public static final class Hook implements IGuicePreDestroy<Hook> {
        final String label, name;
        final int order;
        final Behaviour behaviour;

        Hook(String label, String name, int order, Behaviour behaviour) {
            this.label = label;
            this.name = name;
            this.order = order;
            this.behaviour = behaviour;
        }

        public Integer sortOrder() {
            return order;
        }

        public void onDestroy() {
            ev("destroy:" + label + ":" + name);
            try {
                switch (behaviour) {
                    case LOOKUP -> {
                        // A hook may use the injector that is being torn down.
                        if (GuiceContext.instance().existingInjector().isPresent()) {
                            if (IGuiceContext.get(Svc.class) == null) throw new AssertionError("no running dependency");
                        }
                    }
                    case BLOCK -> {
                        try {
                            if (!gate("hook:" + label + ":" + name).get(20, TimeUnit.SECONDS))
                                throw new AssertionError("hook gate");
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    case THROW -> throw new IllegalStateException("fixture-hook-failure");
                    case THROW_ERROR -> throw new AssertionError("fixture-hook-error");
                }
            } finally {
                ev("destroy-end:" + label + ":" + name);
            }
        }
    }
}
