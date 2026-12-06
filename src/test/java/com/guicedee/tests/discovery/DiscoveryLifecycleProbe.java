package com.guicedee.tests.discovery;

import com.google.inject.Inject;
import com.google.inject.name.Named;
import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.client.utils.Discovery;
import com.guicedee.guicedinjection.GuiceContext;
import com.guicedee.tests.StartupReadinessHooks;
import com.guicedee.vertx.VertxEventDefinition;
import com.guicedee.vertx.VertxEventPublisher;
import com.guicedee.vertx.spi.VerticleBuilder;
import com.guicedee.vertx.spi.VerticleStartup;
import com.guicedee.vertx.spi.VertxEventRegistry;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Real framework lifecycle in a fresh JVM; no manually constructed registry or scanner. */
public class DiscoveryLifecycleProbe {
    public static void main(String[] args) throws Exception {
        for (String optionalConfigType : List.of(
                "io.smallrye.config.SmallRyeConfig",
                "org.eclipse.microprofile.config.Config",
                "com.guicedee.microprofile.config.MicroProfileConfigContext",
                "tools.jackson.databind.ObjectMapper",
                "tools.jackson.core.JsonFactory",
                "com.fasterxml.jackson.core.JsonFactory",
                "com.fasterxml.jackson.annotation.JsonAutoDetect",
                "com.guicedee.modules.services.jsonrepresentation.IJsonRepresentation")) {
            try {
                Class.forName(optionalConfigType, false, DiscoveryLifecycleProbe.class.getClassLoader());
                throw new AssertionError("Core pulled in an optional implementation: " + optionalConfigType);
            } catch (ClassNotFoundException expected) {
            }
        }
        System.setProperty("GUICEDEE_DISCOVERY_FIXTURE", "true");
        boolean failure = args[0].equals("failure") || args[0].equals("missing");
        boolean readiness = args[0].startsWith("readiness");
        boolean spi = readiness || args[0].equals("failure") || args[0].equals("spi");
        System.setProperty("GUICEDEE_READINESS_FIXTURE", String.valueOf(readiness));
        System.setProperty("GUICEDEE_DISCOVERY_MODE", spi ? "spi" : "scan");
        System.setProperty("GUICEDEE_DISCOVERY_FAIL", String.valueOf(args[0].equals("failure")));
        var context = GuiceContext.instance();
        // The classpath test artifact also registers unrelated legacy configurator fixtures.
        var configurators = new LinkedHashSet<>(context.loadIGuiceConfigs());
        configurators.removeIf(
                configurator -> configurator.getClass().getPackageName().equals("com.guicedee.tests"));
        com.guicedee.client.IGuiceContext.getAllLoadedServices()
                .put(com.guicedee.client.services.lifecycle.IGuiceConfigurator.class, configurators);
        // Explicit SPI mode must override even legacy scan configuration supplied by a module.
        context.getConfig().setServiceLoadWithClassPath(true);
        // Other tests contain deliberately failing unregistered lifecycle fixtures.
        if (!failure && !args[0].equals("spi")) context.getConfig().setServiceLoadWithClassPath(false);
        if (args[0].equals("registered"))
            com.guicedee.client.IGuiceContext.registerModule(DiscoveryLifecycleProbe.class);
        if (args[0].equals("inclusions")) {
            System.setProperty("GUICEDEE_TEST_MODULE_INCLUSION", "true");
            System.setProperty("GUICEDEE_SCAN_INCLUDE_MODULES", "com.guicedee.client");
        }
        if (args[0].equals("missing")) com.guicedee.client.IGuiceContext.registerModule("missing.application.module");
        try {
            if (failure) {
                try {
                    context.inject();
                    throw new AssertionError("Broken discovery provider was accepted");
                } catch (RuntimeException expected) {
                    var trace = new java.io.StringWriter();
                    expected.printStackTrace(new java.io.PrintWriter(trace));
                    if (!trace.toString()
                            .contains(args[0].equals("missing") ? "No scan sources matched" : "fixture-index-failure"))
                        throw expected;
                    if (!context.getLoadingFinished().failed())
                        throw new AssertionError("Provider failure reported ready");
                }
            } else {
                var injector = context.inject();
                if (readiness) {
                    StartupReadinessHooks.awaitStarted();
                    if (context.getLoadingFinished().isComplete())
                        throw new AssertionError("Ready while startup hooks are pending");
                    StartupReadinessHooks.complete("global");
                    StartupReadinessHooks.complete("first");
                    if (context.getLoadingFinished().isComplete())
                        throw new AssertionError("One hook completed another hook's work");
                    if (args[0].equals("readiness-failure")) {
                        StartupReadinessHooks.fail("second");
                        try {
                            context.getLoadingFinished()
                                    .toCompletionStage()
                                    .toCompletableFuture()
                                    .get(15, TimeUnit.SECONDS);
                            throw new AssertionError("Failed async hook reported ready");
                        } catch (java.util.concurrent.ExecutionException expected) {
                            if (!expected.getCause().getMessage().contains("fixture-async-startup-failure"))
                                throw expected;
                        }
                        System.out.println("DISCOVERY_OK " + args[0]);
                        return;
                    }
                    StartupReadinessHooks.complete("second");
                }
                context.getLoadingFinished()
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(15, TimeUnit.SECONDS);
                var vertx = injector.getInstance(Vertx.class);
                String classReply = vertx.eventBus()
                        .<String>request("spi.class", "ping")
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(5, TimeUnit.SECONDS)
                        .body();
                if (!classReply.equals("class:ping")) throw new AssertionError(classReply);
                String methodReply = injector.getInstance(Publishers.class)
                        .publisher
                        .<String>request("ping")
                        .toCompletionStage()
                        .toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                if (!methodReply.equals("method:ping")) throw new AssertionError(methodReply);
                if (!VerticleBuilder.getVerticlePackages().containsKey(ClassConsumer.class.getPackageName()))
                    throw new AssertionError("Package-level verticle was not discovered");
                if (!VerticleBuilder.getVerticleAnnotation(ClassConsumer.class)
                        .orElseThrow()
                        .value()
                        .equals("spi-fixture")) throw new AssertionError("Scanner replaced explicit package metadata");
                if (Collections.frequency(Discovery.annotatedClasses(VertxEventDefinition.class), ClassConsumer.class)
                        != 1) throw new AssertionError("SPI and scanner produced duplicate classes");
                if (!VertxEventRegistry.getRegisteredAddresses().containsAll(List.of("spi.class", "spi.method")))
                    throw new AssertionError("Readiness preceded event registration");
                if (spi) {
                    if (context.getScanner() != null) throw new AssertionError("SPI mode created ClassGraph");
                    try {
                        context.getScanResult();
                        throw new AssertionError("Raw scan permitted in SPI mode");
                    } catch (IllegalStateException expected) {
                    }
                    if (VertxEventRegistry.getRegisteredAddresses().contains("scan.only"))
                        throw new AssertionError("SPI mode discovered an unregistered class");
                } else {
                    if (context.getScanner() == null) throw new AssertionError("Scanner fallback was not exercised");
                    var modules = context.getScanResult().getModuleReferences().stream()
                            .map(reference -> reference.descriptor().name()).collect(java.util.stream.Collectors.toSet());
                    var expected = args[0].equals("inclusions")
                            ? Set.of("guice.injection.tests", "com.guicedee.client")
                            : Set.of("guice.injection.tests");
                    if (!modules.equals(expected)) throw new AssertionError("Unexpected module scan: " + modules);
                    String scannedReply = vertx.eventBus()
                            .<String>request("scan.only", "ping")
                            .toCompletionStage()
                            .toCompletableFuture()
                            .get(5, TimeUnit.SECONDS)
                            .body();
                    if (!scannedReply.equals("scan:ping"))
                        throw new AssertionError("Unregistered application discovery lost");
                }
            }
            System.out.println("DISCOVERY_OK " + args[0]);
        } finally {
            context.destroy();
        }
    }

    public static class ModuleInclusions implements
            com.guicedee.client.services.config.IGuiceScanModuleInclusions<ModuleInclusions> {
        public Set<String> includeModules() {
            return Boolean.getBoolean("GUICEDEE_TEST_MODULE_INCLUSION") ? Set.of("guice.injection.tests") : Set.of();
        }
    }

    public static class FirstStartup implements VerticleStartup<FirstStartup> {
        public void start(Promise<Void> promise, Vertx vertx, AbstractVerticle verticle, String assignedPackage) {
            StartupReadinessHooks.start("first", promise);
        }
    }

    public static class SecondStartup implements VerticleStartup<SecondStartup> {
        public void start(Promise<Void> promise, Vertx vertx, AbstractVerticle verticle, String assignedPackage) {
            StartupReadinessHooks.start("second", promise);
        }
    }

    public static class Index implements IGuiceDiscovery<Index> {
        public Collection<Class<?>> classes() {
            if (!Boolean.getBoolean("GUICEDEE_DISCOVERY_FIXTURE")) return List.of();
            if (Boolean.getBoolean("GUICEDEE_DISCOVERY_FAIL")) throw new IllegalStateException("fixture-index-failure");
            return List.of(ClassConsumer.class, MethodConsumer.class, Publishers.class, ClassConsumer.class);
        }

        public Collection<Package> packages() {
            return Boolean.getBoolean("GUICEDEE_DISCOVERY_FIXTURE")
                    ? List.of(ClassConsumer.class.getPackage())
                    : List.of();
        }
    }

    @VertxEventDefinition("spi.class")
    public static class ClassConsumer {
        public String consume(Message<String> message) {
            return "class:" + message.body();
        }
    }

    public static class MethodConsumer {
        @VertxEventDefinition("spi.method")
        public String consume(String body) {
            return "method:" + body;
        }
    }

    public static class ScanOnlyConsumer {
        @VertxEventDefinition("scan.only")
        public String consume(String body) {
            return "scan:" + body;
        }
    }

    public static class Publishers {
        @Inject
        @Named("spi.method")
        public VertxEventPublisher<String> publisher;
    }
}
