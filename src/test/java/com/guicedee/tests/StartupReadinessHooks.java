package com.guicedee.tests;

import com.guicedee.vertx.spi.VerticleStartup;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Controlled asynchronous hooks: no timers or sleeps are needed to expose early readiness. */
public final class StartupReadinessHooks {
    private static final CountDownLatch started = new CountDownLatch(3);
    private static final ConcurrentHashMap<String, Promise<Void>> pending = new ConcurrentHashMap<>();

    public static void start(String name, Promise<Void> promise) {
        if (!Boolean.getBoolean("GUICEDEE_READINESS_FIXTURE")) {
            promise.complete();
            return;
        }
        if (pending.putIfAbsent(name, promise) != null) throw new AssertionError("Duplicate hook: " + name);
        started.countDown();
    }

    public static void awaitStarted() throws InterruptedException {
        if (!started.await(10, TimeUnit.SECONDS))
            throw new AssertionError("Missing startup hooks: " + pending.keySet());
    }

    public static void complete(String name) {
        pending.get(name).complete();
    }

    public static void fail(String name) {
        pending.get(name).fail("fixture-async-startup-failure");
    }

    public static class Global implements VerticleStartup<Global> {
        public void start(Promise<Void> promise, Vertx vertx, AbstractVerticle verticle, String assignedPackage) {
            if (!assignedPackage.isEmpty()) throw new AssertionError("Global hook assigned to " + assignedPackage);
            StartupReadinessHooks.start("global", promise);
        }
    }
}
