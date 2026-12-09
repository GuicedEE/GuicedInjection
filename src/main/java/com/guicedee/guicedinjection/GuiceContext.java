/*
 * Copyright (C) 2017 GedMarc
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.guicedee.guicedinjection;

import static com.guicedee.client.Environment.getSystemPropertyOrEnvironment;

import com.google.common.base.Stopwatch;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.guicedee.client.*;
import com.guicedee.client.services.*;
import com.guicedee.client.services.config.*;
import com.guicedee.client.services.lifecycle.*;
import com.guicedee.client.utils.LogUtils;
import io.github.classgraph.ClassGraph;
import io.github.classgraph.ResourceList;
import io.github.classgraph.ScanResult;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import io.vertx.core.CompositeFuture;
import io.vertx.core.Future;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.ConsoleAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.filter.LevelRangeFilter;
import org.apache.logging.log4j.core.layout.PatternLayout;

/**
 * Provides an interface for reflection and injection in one.
 * <p>
 * Use reflect() to access the class library, or inject() to get the injector for any instance
 *
 * <h2>Same-JVM destroy and re-initialize contract</h2>
 * The context is a JVM-wide singleton that can be destroyed and set up again any number of times
 * in one process ("generations": A, then B, ...). Setup is {@link #inject()} (or
 * {@link com.guicedee.guicedinjection.GuiceApplication#run(Runnable) GuiceApplication.run}); teardown is
 * {@link #destroy()}.
 * <p>
 * <b>Guaranteed</b> (verified by {@code LifecycleResetContractTest}):
 * <ul>
 *   <li><b>Fresh generation.</b> After {@code destroy()} returns, {@link #existingInjector()} is empty and
 *       the service cache, discovery state and {@link #getConfig() configuration} are reset. The next
 *       {@code inject()} creates a new {@link Injector}, new singletons and a new readiness
 *       ({@link #getLoadingFinished()}) that is not completed until that generation's post-startup
 *       hooks complete. Configurators, Guice modules, pre/post-startup and pre-destroy hooks are
 *       rediscovered; only generation B's are active. Configuration applied by caller code before
 *       {@code inject()} must be applied again for each generation.</li>
 *   <li><b>Stale handles.</b> An {@link Injector} or readiness {@link Future} obtained from generation A
 *       keeps describing A: a completed A readiness stays completed, a pending A readiness fails with
 *       "Guice context is stopping", and a late completion of A's asynchronous startup cannot complete or
 *       fail B's readiness, start A's later startup groups, or run B's hooks. A's injector still
 *       resolves A's own objects (it is not invalidated) but never B's. {@code destroy()} itself takes no
 *       generation token and always acts on the current generation.</li>
 *   <li><b>Exactly-once, ordered cleanup.</b> Each generation's {@link IGuicePreDestroy} hooks run exactly
 *       once, ascending by {@code shutdownSortOrder()} then by class name; a hook that throws is logged
 *       and the remaining hooks still run. Concurrent and repeated {@code destroy()} callers block
 *       until the one running cleanup has finished, and then return; a hook calling {@code destroy()}
 *       on the thread that runs the cleanup returns immediately. {@code destroy()} before any setup is
 *       safe and idempotent (it runs the discovered hooks once against a context that never started).</li>
 *   <li><b>Failure and retry.</b> A synchronous startup failure (pre-startup hook, Guice module, injector
 *       creation) cleans the partial startup once, fails readiness and leaves the context ready for a
 *       new {@code inject()} without an explicit {@code destroy()}. An asynchronous post-startup failure
 *       fails readiness but leaves the injector running; call {@code destroy()} before retrying.</li>
 *   <li><b>JVM shutdown hook.</b> One hook is registered by the first successful injector creation in the
 *       process and is never re-registered. At JVM exit it destroys the current generation (if any) once,
 *       waiting for a cleanup already in progress; generations destroyed earlier are not repeated.
 *       Setup is refused once JVM shutdown has begun.</li>
 *   <li><b>Concurrent setup.</b> Simultaneous {@code inject()} calls on a stopped context produce one
 *       generation.</li>
 * </ul>
 * <b>Deliberately unsupported</b> concurrency behaviour:
 * <ul>
 *   <li><b>Setup during teardown is not queued.</b> While a cleanup is running, {@code inject()} and
 *       {@code IGuiceContext.get(..)} from other threads return the departing injector (hooks need it); when
 *       cleanup started before any setup, {@code inject()} fails fast with {@link IllegalStateException}
 *       and lookups are refused. Neither waits for teardown nor schedules a restart: callers that need a
 *       new generation must wait for {@code destroy()} to return before calling {@code inject()}.</li>
 *   <li><b>No destroy timeout.</b> A pre-destroy hook that never returns blocks {@code destroy()}, every
 *       concurrent {@code destroy()} caller (waiting is not interruptible) and the JVM shutdown hook; the
 *       context cannot be re-initialized until it returns. Hooks must bound their own work.
 *       {@link GuiceApplication#run(Runnable)} bounds only failed-startup cleanup.</li>
 *   <li><b>{@code destroy()} during startup</b> waits for the synchronous part of an in-flight
 *       {@code inject()} (injector creation) and then tears that generation down. Calling
 *       {@code destroy()} or {@code inject()} from inside a pre-startup hook or module is not supported.</li>
 *   <li><b>Caller-owned registrations</b> made through {@code IGuiceContext.registerModule(..)}, the
 *       {@code IGuiceContext.modules} list and registered scan modules are owned by the caller and
 *       deliberately survive {@code destroy()}; remove them before the next generation if they must not apply.</li>
 *   <li>Several contexts in one JVM and per-generation injectors in parallel are not supported: there is one
 *       active generation at a time.</li>
 * </ul>
 *
 * @param <J> The type of the GuiceContext
 * @author GedMarc
 * @version 1.0
 * @since Nov 14, 2016
 */
@SuppressWarnings("MissingClassJavaDoc")
public class GuiceContext<J extends GuiceContext<J>> implements IGuiceContext {
    /**
     * This particular instance of the class
     */
    private static final GuiceContext<?> instance = new GuiceContext<>();
    /**
     * The configuration object
     */
    private static final GuiceConfig<?> config = new GuiceConfig<>();
    /**
     * The building injector
     */
    public static volatile boolean buildingInjector = false;

    private static Logger log;
    /**
     * Default/root logging level used for the Log4j2 root logger. Can be overridden statically via
     * {@link #setDefaultLogLevel(org.apache.logging.log4j.Level)} or {@link #setDefaultLogLevel(String)}
     * before GuiceContext is initialized. Changing it at runtime will immediately update the root logger level.
     */
    private static volatile Level defaultLogLevel = Level.INFO;
    /**
     * If this context is configured
     */
    private static boolean configured;

    static {
        try {
            // Retrieve the existing configuration from Log4j2
            System.setProperty("java.util.logging.manager", "org.apache.logging.log4j.jul.LogManager");
            System.setProperty(
                    "vertx.logger-delegate-factory-class-name", "io.vertx.core.logging.Log4j2LogDelegateFactory");
            LoggerContext context = (LoggerContext) LogManager.getContext(false); // Don't reinitialize
            Configuration config = context.getConfiguration();

            config.getRootLogger().removeAppender("Console");
            config.getRootLogger().removeAppender("DefaultConsole");
            config.getRootLogger().removeAppender("DefaultConsole-2");

            // Apply logger overrides in one configuration update.
            Configurator.setLevel(Map.ofEntries(
                    Map.entry("bitronix.tm", org.apache.logging.log4j.Level.INFO),
                    Map.entry("org.apache.logging.log4j.jul", Level.ERROR),
                    Map.entry("org.apache.logging.log4j", Level.ERROR),
                    Map.entry("io.vertx.ext.web.handler.sockjs.impl", Level.ERROR),
                    Map.entry("io.vertx.core.net.impl.VertxConnection", Level.ERROR),
                    Map.entry("io.swagger.v3.core", Level.ERROR),
                    Map.entry("io.swagger.v3.rest", Level.ERROR),
                    Map.entry("org.ehcache.core", Level.ERROR),
                    Map.entry("org.ehcache", Level.ERROR),
                    Map.entry("org.hibernate", org.apache.logging.log4j.Level.ERROR),
                    Map.entry("com.hazelcast", org.apache.logging.log4j.Level.INFO),
                    Map.entry("com.hazelcast.cache.impl ", org.apache.logging.log4j.Level.ERROR),
                    Map.entry("com.hazelcast.system.logo", org.apache.logging.log4j.Level.ERROR),
                    Map.entry(
                            "com.hazelcast.internal.server.tcp.TcpServerConnection",
                            org.apache.logging.log4j.Level.ERROR),
                    Map.entry("io.netty", org.apache.logging.log4j.Level.ERROR),
                    Map.entry("com.mchange", org.apache.logging.log4j.Level.ERROR),
                    Map.entry("com.zandero", org.apache.logging.log4j.Level.ERROR),
                    Map.entry("com.google", org.apache.logging.log4j.Level.ERROR),
                    Map.entry("org.mongodb.driver", Level.ERROR),
                    Map.entry("com.mongodb.reactivestreams.client", Level.ERROR),
                    Map.entry("com.mongodb.reactivestreams", Level.ERROR),
                    Map.entry("jakarta.xml.bind", Level.ERROR),
                    Map.entry("org.glassfish.jaxb.runtime.v2", Level.ERROR),
                    Map.entry("jdk.event.security", org.apache.logging.log4j.Level.ERROR),
                    Map.entry("org.apache.commons.beanutils", org.apache.logging.log4j.Level.ERROR)));

            // Determine desired default/root logging level from system properties or environment before applying
            String lvl = getSystemPropertyOrEnvironment(
                    java.util.List.of("guicedee.log.level", "GUICEDEE_LOG_LEVEL", "LOG_LEVEL"), null);
            if (lvl.isBlank()) {
                // Fallback toggles
                String debugToggle = getSystemPropertyOrEnvironment(java.util.List.of("guicedee.debug", "DEBUG"), null);
                String traceToggle = getSystemPropertyOrEnvironment(java.util.List.of("guicedee.trace", "TRACE"), null);
                if (traceToggle != null && traceToggle.equalsIgnoreCase("true")) {
                    defaultLogLevel = Level.TRACE;
                } else if (debugToggle != null && debugToggle.equalsIgnoreCase("true")) {
                    defaultLogLevel = Level.DEBUG;
                }
            } else {
                try {
                    setDefaultLogLevel(lvl);
                } catch (IllegalArgumentException ignored) {
                    // If invalid level provided, keep existing default
                }
            }

            // Apply the configured default root logging level
            config.getRootLogger().setLevel(defaultLogLevel);

            // Determine cloud environment and choose console layout
            boolean isCloud = Boolean.parseBoolean(getSystemPropertyOrEnvironment("CLOUD", "false"));
            ConsoleLayoutOption layoutOption = isCloud ? ConsoleLayoutOption.JSON : ConsoleLayoutOption.HIGHLIGHT;

            // Build default layout based on environment
            org.apache.logging.log4j.core.Layout<?> layout = buildConsoleLayout(layoutOption, config);

            // Create the Stdout appender for DEBUG, INFO, TRACE
            ConsoleAppender stdoutAppender = ConsoleAppender.newBuilder()
                    .setName("Stdout")
                    .setTarget(ConsoleAppender.Target.SYSTEM_OUT)
                    .setLayout((org.apache.logging.log4j.core.Layout<?>) layout)
                    .setFilter(LevelRangeFilter.createFilter(
                            Level.INFO, Level.TRACE, Filter.Result.ACCEPT, Filter.Result.DENY))
                    .build();
            stdoutAppender.start();

            // Create the Stderr appender for WARN, ERROR, FATAL
            ConsoleAppender stderrAppender = ConsoleAppender.newBuilder()
                    .setName("Stderr")
                    .setTarget(ConsoleAppender.Target.SYSTEM_ERR)
                    .setLayout((org.apache.logging.log4j.core.Layout<?>) layout)
                    .setFilter(LevelRangeFilter.createFilter(
                            Level.FATAL, Level.WARN, Filter.Result.ACCEPT, Filter.Result.DENY))
                    .build();
            stderrAppender.start();

            // Add appenders to the existing configuration
            config.addAppender(stdoutAppender);
            config.addAppender(stderrAppender);

            // Associate the appenders with the root logger
            LoggerConfig rootLoggerConfig = config.getRootLogger();
            rootLoggerConfig.addAppender(stdoutAppender, org.apache.logging.log4j.Level.TRACE, null);
            rootLoggerConfig.addAppender(stderrAppender, org.apache.logging.log4j.Level.WARN, null);
            LogUtils.registerManagedConsole(config, stdoutAppender, stderrAppender);

            // One console pair only: highlighting is a layout, not a second destination.
            if (!isCloud) {
                LogUtils.addFileRollingLogger("system", "");
            }

            ServiceLoader<Log4JConfigurator> log4JConfigurators = ServiceLoader.load(Log4JConfigurator.class);
            for (Log4JConfigurator log4jConfigurator : log4JConfigurators) {
                log4jConfigurator.configure(config);
            }

            // Safeguard: ensure root level and console appenders remain as intended after external configurators
            rootLoggerConfig.setLevel(defaultLogLevel);

            org.apache.logging.log4j.core.Appender stdOut = config.getAppender("Stdout");
            if (stdOut == null) {
                ConsoleAppender newStdout = ConsoleAppender.newBuilder()
                        .setName("Stdout")
                        .setTarget(ConsoleAppender.Target.SYSTEM_OUT)
                        .setLayout((org.apache.logging.log4j.core.Layout<?>) layout)
                        .setFilter(LevelRangeFilter.createFilter(
                                Level.INFO, Level.TRACE, Filter.Result.ACCEPT, Filter.Result.DENY))
                        .build();
                newStdout.start();
                config.addAppender(newStdout);
                stdOut = newStdout;
                stdoutAppender = newStdout;
            }

            org.apache.logging.log4j.core.Appender stdErr = config.getAppender("Stderr");
            if (stdErr == null) {
                ConsoleAppender newStderr = ConsoleAppender.newBuilder()
                        .setName("Stderr")
                        .setTarget(ConsoleAppender.Target.SYSTEM_ERR)
                        .setLayout((org.apache.logging.log4j.core.Layout<?>) layout)
                        .setFilter(LevelRangeFilter.createFilter(
                                Level.FATAL, Level.WARN, Filter.Result.ACCEPT, Filter.Result.DENY))
                        .build();
                newStderr.start();
                config.addAppender(newStderr);
                stdErr = newStderr;
                stderrAppender = newStderr;
            }

            if (!rootLoggerConfig.getAppenders().containsKey("Stdout")) {
                rootLoggerConfig.addAppender(stdOut, org.apache.logging.log4j.Level.TRACE, null);
            }
            if (!rootLoggerConfig.getAppenders().containsKey("Stderr")) {
                rootLoggerConfig.addAppender(stdErr, org.apache.logging.log4j.Level.WARN, null);
            }

            LogUtils.registerManagedConsole(config, stdoutAppender, stderrAppender);
            // Update the context with the modified configuration
            context.updateLoggers();

            log = context.getLogger(GuiceContext.class.getCanonicalName());
        } catch (Exception e) {
            e.printStackTrace(System.err);
        }
    }

    // Asynchronous callbacks keep the lifecycle they belong to across destroy/restart.
    private static final class Lifecycle {
        final CompletableFuture<Void> ready = new CompletableFuture<>();
        final CompletableFuture<Void> stopped = new CompletableFuture<>();
        volatile boolean stopping;
        Thread shutdownOwner;
    }

    private volatile Lifecycle lifecycle = new Lifecycle();
    private boolean shutdownHookInstalled;
    private boolean jvmStopping;
    /**
     * The physical injector for the JVM container
     */
    private volatile Injector injector;
    /**
     * The actual scanner
     */
    private ClassGraph scanner;
    /**
     * The scan result built from everything - the core scanner.
     */
    private ScanResult scanResult;
    /**
     * If the scan should run async
     */
    private boolean async = true;

    /**
     * Creates a new Guice context. Not necessary
     */
    private GuiceContext() {}

    /**
     * Applies the given console layout option to the default console appenders (Stdout and Stderr).
     * Can be called at any time to switch layouts dynamically.
     *
     * @param option The desired console layout option.
     */
    public static void setConsoleLayout(ConsoleLayoutOption option) {
        LoggerContext context = (LoggerContext) LogManager.getContext(false);
        Configuration config = context.getConfiguration();

        // Build the requested layout
        org.apache.logging.log4j.core.Layout<?> layout = buildConsoleLayout(option, config);

        // Remove existing console appenders if present
        LoggerConfig root = config.getRootLogger();
        org.apache.logging.log4j.core.Appender oldOut = config.getAppender("Stdout");
        org.apache.logging.log4j.core.Appender oldErr = config.getAppender("Stderr");
        if (oldOut != null) {
            root.removeAppender("Stdout");
            oldOut.stop();
            config.getAppenders().remove("Stdout");
        }
        if (oldErr != null) {
            root.removeAppender("Stderr");
            oldErr.stop();
            config.getAppenders().remove("Stderr");
        }

        // Recreate appenders with new layout
        ConsoleAppender stdoutAppender = ConsoleAppender.newBuilder()
                .setName("Stdout")
                .setTarget(ConsoleAppender.Target.SYSTEM_OUT)
                .setLayout(layout)
                .setFilter(LevelRangeFilter.createFilter(
                        Level.INFO, Level.TRACE, Filter.Result.ACCEPT, Filter.Result.DENY))
                .build();
        stdoutAppender.start();

        ConsoleAppender stderrAppender = ConsoleAppender.newBuilder()
                .setName("Stderr")
                .setTarget(ConsoleAppender.Target.SYSTEM_ERR)
                .setLayout(layout)
                .setFilter(LevelRangeFilter.createFilter(
                        Level.FATAL, Level.WARN, Filter.Result.ACCEPT, Filter.Result.DENY))
                .build();
        stderrAppender.start();

        config.addAppender(stdoutAppender);
        config.addAppender(stderrAppender);
        root.addAppender(stdoutAppender, org.apache.logging.log4j.Level.TRACE, null);
        root.addAppender(stderrAppender, org.apache.logging.log4j.Level.WARN, null);
        LogUtils.registerManagedConsole(config, stdoutAppender, stderrAppender);

        context.updateLoggers();
    }

    /**
     * Returns the current configured default/root logging level.
     *
     * @return the active default/root Log4j2 level
     */
    public static Level getDefaultLogLevel() {
        return defaultLogLevel;
    }

    /**
     * Sets the default/root logging level to use for Log4j2. If called before the class is initialized,
     * the level will be applied during static initialization. If called after, it will immediately update
     * the current root logger level and refresh loggers.
     *
     * @param level the Log4j2 Level to set on the root logger (non-null)
     */
    public static void setDefaultLogLevel(Level level) {
        if (level == null) {
            return;
        }
        defaultLogLevel = level;
        // Apply immediately if Log4j2 is already initialized
        LoggerContext context = (LoggerContext) LogManager.getContext(false);
        Configuration config = context.getConfiguration();
        config.getRootLogger().setLevel(level);
        context.updateLoggers();
    }

    /**
     * Convenience overload to set the default/root logging level by name, e.g. "INFO", "DEBUG", "WARN".
     * If the name is not recognized, the request is ignored.
     *
     * @param levelName the desired level name
     */
    public static void setDefaultLogLevel(String levelName) {
        if (levelName == null) {
            return;
        }
        Level level = Level.getLevel(levelName.toUpperCase(Locale.ROOT));
        if (level == null) {
            // Fallback using toLevel which accepts custom strings and defaults to existing value
            level = Level.toLevel(levelName, defaultLogLevel);
        }
        setDefaultLogLevel(level);
    }

    /**
     * Builds a Log4j2 console layout based on the given option.
     *
     * @param option the desired console layout option
     * @param config the Log4j2 configuration
     * @return the built layout
     */
    private static org.apache.logging.log4j.core.Layout<?> buildConsoleLayout(
            ConsoleLayoutOption option, Configuration config) {
        switch (option) {
            case FIXED:
                // Fixed-width fields (logger, thread, level) except the message
                return PatternLayout.newBuilder()
                        .withDisableAnsi(false)
                        .withNoConsoleNoAnsi(true)
                        .withConfiguration(config)
                        .withPattern("[%d{yyyy-MM-dd HH:mm:ss.SSS}] [%-40.40c{1.}] [%-20.20t] [%-5level] - %msg%n")
                        .build();
            case HIGHLIGHT:
                // Highlight level and add some subtle coloring to logger/thread
                return PatternLayout.newBuilder()
                        .withDisableAnsi(false)
                        .withNoConsoleNoAnsi(true)
                        .withConfiguration(config)
                        .withPattern("[%d{yyyy-MM-dd HH:mm:ss.SSS}] [%style{%-40.40c{1.}}{cyan}]"
                                + " [%style{%-20.20t}{magenta}] [%highlight{%-5level}] - %msg%n")
                        .build();
            case JSON:
                // JSON formatted logs
                return com.guicedee.client.utils.LogUtils.jsonLayout(config);
            case CURRENT:
            default:
                return PatternLayout.newBuilder()
                        .withDisableAnsi(false)
                        .withNoConsoleNoAnsi(true)
                        .withConfiguration(config)
                        .withPattern(com.guicedee.client.utils.LogUtils.getPattern())
                        .build();
        }
    }

    /**
     * Returns the Java version as an int value.
     *
     * @return the Java version as an int value (8, 9, etc.)
     * @since 12130
     */
    private static int getJavaVersion() {
        String version = getSystemPropertyOrEnvironment("java.version", "25");
        if (version.startsWith("1.")) {
            version = version.substring(2);
        }
        // Allow these formats:
        // 1.8.0_72-ea
        // 9-ea
        // 9
        // 9.0.1
        int dotPos = version.indexOf('.');
        int dashPos = version.indexOf('-');
        String value = version.substring(0, dotPos > -1 ? dotPos : dashPos > -1 ? dashPos : version.length());
        return Integer.parseInt(value);
    }

    /**
     * Returns the actual context instance, provides access to methods existing a bit deeper
     *
     * @return The singleton instance of this
     */
    public static GuiceContext<?> instance() {
        return GuiceContext.instance;
    }

    /** Returns the already-created injector without starting application services. */
    @Override
    public Optional<Injector> existingInjector() {
        return Optional.ofNullable(injector);
    }

    /**
     * Returns the global injector, creating it and starting lifecycle work when needed.
     * Await {@link #getLoadingFinished()} to observe asynchronous startup success or failure.
     * <p>
     * After {@link #destroy()} this starts a new generation with a new injector, singletons and readiness.
     * It is refused with {@link IllegalStateException} when a cleanup that started before any setup is
     * still running, and when the JVM is shutting down. While a cleanup of a started generation is running
     * it returns the departing injector and does not restart; wait for {@code destroy()} to return first.
     * Concurrent callers on a stopped context share one new generation. See the class documentation.
     *
     * @return the injector of the current generation
     * @throws RuntimeException if startup fails; the partial startup has then already been cleaned up
     */
    public Injector inject() {
        Injector active = injector;
        return active != null ? active : start(true);
    }

    @Override
    public Injector injectorForLookup() {
        Injector active = injector;
        if (active != null) return active;
        if (buildingInjector) throw new IllegalStateException("Injector lookup during startup");
        return start(false);
    }

    private synchronized Injector start(boolean allowRestart) {
        if (injector != null) return injector;
        if (jvmStopping) throw new IllegalStateException("JVM shutdown is in progress");
        if (buildingInjector) throw new IllegalStateException("Recursive injector creation during startup");
        if (lifecycle.stopping) {
            if (!allowRestart || !lifecycle.stopped.isDone()) throw new IllegalStateException("Guice context is stopped");
            lifecycle = new Lifecycle();
        }
        Lifecycle current = lifecycle;
        try {
            GuiceContext.buildingInjector = true;
            LocalDateTime start = LocalDateTime.now();
            log.info("🚀 Starting up Guice Context and initializing dependency injection framework");
            StartupDiagnostics.measure("configuration", () -> {
                loadConfiguration();
                return null;
            });
            if (GuiceContext.instance().getConfig().isPathScanning()
                    || GuiceContext.instance().getConfig().isClasspathScanning()) {
                StartupDiagnostics.measure("discovery", () -> {
                    loadScanner();
                    return null;
                });
            }
            StartupDiagnostics.measure("pre-startup", () -> {
                loadPreStartups();
                return null;
            });

            List<com.google.inject.Module> cModules = new ArrayList<>(modules);
            Set<? extends IGuiceModule> iGuiceModules =
                    StartupDiagnostics.measure("guice-module-discovery", this::loadIGuiceModules);
            cModules.addAll(
                    iGuiceModules.stream().filter(IGuiceModule::enabled).toList());
            if (StartupDiagnostics.enabled()) cModules.add(StartupDiagnostics.provisionModule());

            // cModules.add(new GuiceInjectorModule());
            log.debug("📋 Dependency injection modules prepared for initialization: {} modules", cModules.size());
            if (log.isTraceEnabled()) {
                log.trace("🔍 Detailed module list: {}", Arrays.toString(cModules.toArray()));
            }

            log.info("🔧 Creating Guice injector with {} modules", cModules.size());
            GuiceContext.instance().injector =
                    StartupDiagnostics.measure("guice-create-injector", () -> Guice.createInjector(cModules));
            log.debug("✅ Guice injector created successfully");
            GuiceContext.buildingInjector = false;
            GuiceContext.instance().loadPreDestroyServices();
            log.debug("🛡️ Pre-destroy services registered for shutdown handling");
            GuiceContext.instance()
                    .loadPostStartups(current)
                    .onItem()
                    .invoke((handler) -> {
                        LocalDateTime end = LocalDateTime.now();
                        log.info(
                                "🎉 Dependency injection system initialized successfully in {}ms - All services"
                                        + " loaded and ready",
                                ChronoUnit.MILLIS.between(start, end));
                    })
                    .subscribe()
                    .with(
                            a -> {
                                log.trace("Subscription for post startups completed - " + a);
                            },
                            failure -> {
                                current.ready.completeExceptionally(failure);
                                log.error("Post-startup initialization failed", failure);
                            });
            if (!shutdownHookInstalled) {
                Thread hook = new Thread(this::stopOnJvmExit, "guicedee-shutdown");
                hook.setContextClassLoader(GuiceContext.class.getClassLoader());
                Runtime.getRuntime().addShutdownHook(hook);
                shutdownHookInstalled = true;
            }
        } catch (Throwable e) {
            GuiceContext.buildingInjector = false;
            log.error(
                    "💥 Critical failure during dependency injection system initialization: {}", e.getMessage(), e);
            current.ready.completeExceptionally(e);
            try {
                destroy();
            } catch (Throwable cleanup) {
                e.addSuppressed(cleanup);
            }
            throw new RuntimeException("Unable to boot Guice Injector", e);
        }
        return injector;
    }

    private void stopOnJvmExit() {
        synchronized (this) {
            jvmStopping = true;
        }
        destroy();
    }

    void writeStartupDiagnostics() {
        StartupDiagnostics.write(injector, scanResult, IGuiceContext.registerModuleForScanning);
    }

    /**
     * Exactly-once cleanup for the current injector lifecycle (generation).
     * <p>
     * Runs the pre-destroy hooks in {@code shutdownSortOrder()} then class-name order, isolating hook
     * failures, then releases the scan state and resets the service cache and configuration. Always acts on
     * the current generation. Concurrent and repeated callers block (uninterruptibly) until the running
     * cleanup completes and then return without repeating it; a hook that re-enters on the cleanup thread
     * returns immediately. A pending readiness of the generation fails. Safe before any setup and after a
     * failed startup. There is deliberately no timeout: a hook that never returns blocks this method, all
     * concurrent callers and the JVM shutdown hook. A new generation can start only after this returns.
     * See the class documentation for the full contract.
     */
    @SuppressWarnings("unused")
    public void destroy() {
        Lifecycle current = lifecycle;
        boolean alreadyStopping;
        synchronized (this) {
            alreadyStopping = current.stopping;
            if (!alreadyStopping) {
                current.shutdownOwner = Thread.currentThread();
                current.stopping = true;
            } else if (current.shutdownOwner == Thread.currentThread()) {
                return;
            }
        }
        if (alreadyStopping) {
            current.stopped.join();
            return;
        }
        current.ready.completeExceptionally(new IllegalStateException("Guice context is stopping"));
        try {
            log.info("🛑 Starting Guice Context shutdown and resource cleanup");
            Stopwatch shutdownStopwatch = Stopwatch.createStarted();

            try {
                Set<IGuicePreDestroy> destroyers = loadPreDestroyServices();
                log.debug("🗑️ Executing {} pre-destroy services for cleanup", destroyers.size());

                int successCount = 0;
                int failureCount = 0;

                for (IGuicePreDestroy destroyer : destroyers) {
                    String destroyerName = destroyer.getClass().getCanonicalName();
                    log.debug("🗑️ Running pre-destroy service: {}", destroyerName);

                    try {
                        destroyer.onDestroy();
                        successCount++;
                        log.debug("✅ Successfully executed pre-destroy service: {}", destroyerName);
                    } catch (Throwable T) {
                        failureCount++;
                        log.error("❌ Failed to run destroyer '{}': {}", destroyerName, T.getMessage(), T);
                    }
                }

                log.info(
                        "📊 Pre-destroy services execution completed - Success: {}, Failed: {}",
                        successCount,
                        failureCount);

            } catch (Throwable T) {
                log.error("💥 Failed to run destroyers: {}", T.getMessage(), T);
            }

            log.debug("🧹 Cleaning up scanner resources");
            if (GuiceContext.instance().scanResult != null) {
                GuiceContext.instance().scanResult.close();
                log.debug("✅ Scan result resources released");
            }

            shutdownStopwatch.stop();
            log.info("🎉 Guice Context shutdown completed in {}ms", shutdownStopwatch.elapsed(TimeUnit.MILLISECONDS));
        } finally {
            synchronized (this) {
                scanResult = null;
                scanner = null;
                injector = null;
                configured = false;
                config.reset();
                IGuiceContext.getAllLoadedServices().clear();
                IGuiceContext.loaderClasses.clear();
                IGuiceContext.scanRoots.clear();
                com.guicedee.client.utils.Discovery.clearRegistration();
                com.guicedee.client.utils.JsonRepresentation.clearProvider();
                current.shutdownOwner = null;
                current.stopped.complete(null);
            }
        }
    }

    /**
     * Returns the current scan result
     *
     * @return The physical Scan Result from the complete class scanner
     */
    public ScanResult getScanResult() {
        if (com.guicedee.client.utils.Discovery.mode().equals("spi")) {
            throw new IllegalStateException(
                    "Raw ClassGraph discovery requested in SPI-only mode; migrate this consumer to Discovery or enable"
                            + " scan mode");
        }
        if (scanResult == null) {
            loadScanner();
        }
        return scanResult;
    }

    /**
     * Sets the current scan result
     *
     * @param scanResult The physical Scan Result from the complete class scanner
     */
    @SuppressWarnings("unused")
    public void setScanResult(ScanResult scanResult) {
        GuiceContext.instance().scanResult = scanResult;
    }

    /**
     * Loads the IGuiceConfigurator
     */
    private void loadConfiguration() {
        if (!configured) {
            log.debug("🚀 Initializing Guice configuration");
            Stopwatch configStopwatch = Stopwatch.createStarted();

            // Load all configurators
            Set<IGuiceConfigurator> guiceConfigurators = loadIGuiceConfigs();
            log.debug("📋 Found {} IGuiceConfigurator implementations", guiceConfigurators.size());

            if (log.isTraceEnabled()) {
                log.trace(
                        "🔍 Configuration initialization starting with default settings: {}",
                        GuiceContext.config.toString());
            }

            // Apply each configurator
            int configCount = 0;
            for (IGuiceConfigurator guiceConfigurator : guiceConfigurators) {
                String configuratorName = guiceConfigurator.getClass().getCanonicalName();
                log.trace("🔧 Applying configurator [{}]", configuratorName);

                try {
                    guiceConfigurator.configure(GuiceContext.config);
                    configCount++;

                    if (log.isTraceEnabled()) {
                        log.trace("✅ Successfully applied configurator: {}", configuratorName);
                    }
                } catch (Exception e) {
                    log.error("❌ Failed to apply configurator '{}': {}", configuratorName, e.getMessage(), e);
                }
            }

            // Log final configuration
            configStopwatch.stop();
            log.info(
                    "✅ Guice configuration completed in {}ms with {} configurators applied",
                    configStopwatch.elapsed(TimeUnit.MILLISECONDS),
                    configCount);
            log.trace("📝 Final configuration: {}", GuiceContext.config.toString());

            configured = true;
        } else {
            log.trace("📋 Using existing Guice configuration");
        }
    }

    /**
     * Returns a future that completes when post-startup services finish.
     * <p>
     * The future belongs to one generation. The first {@code inject()} after a {@link #destroy()} (or after
     * a failed startup) starts a new generation with a new, pending future; between {@code destroy()} and that
     * call this still returns the destroyed generation's final state. A handle taken from an earlier generation
     * is never changed by a later one. It fails if the generation's startup fails or the generation is
     * destroyed before startup finished.
     *
     * @return a future completed when startup has fully finished
     */
    public Future<Void> getLoadingFinished() {
        return Future.fromCompletionStage(lifecycle.ready);
    }

    /**
     * Starts up Guice and the scanner
     */
    private void loadScanner() {
        if (com.guicedee.client.utils.Discovery.mode().equals("spi")) return;
        if (scanner == null) {
            log.info("🚀 Initializing ClassGraph scanner for dependency discovery");
            scanner = new ClassGraph();
            Stopwatch stopwatch = Stopwatch.createStarted();
            log.trace("📋 Loading classpath scanner configuration");
            loadConfiguration();

            // Configure the scanner with appropriate settings
            log.trace("🔧 Configuring scanner with inclusion/exclusion rules");
            scanner = StartupDiagnostics.measure("scan-configuration", () -> configureScanner(scanner));

            try {
                // Start the actual scanning process
                log.debug("🔍 Beginning classpath scan" + (async ? " with parallel processing" : ""));
                if (async) {
                    int processors = Integer.parseInt(getSystemPropertyOrEnvironment(
                            "GUICEDEE_SCAN_THREADS",
                            Integer.toString(Runtime.getRuntime().availableProcessors())));
                    if (processors < 1) throw new IllegalArgumentException("GUICEDEE_SCAN_THREADS must be positive");
                    log.debug("📊 Using {} processor threads for parallel scanning", processors);
                    scanResult = StartupDiagnostics.measure("classgraph-scan", () -> scanner.scan(processors));
                } else {
                    scanResult = StartupDiagnostics.measure("classgraph-scan", () -> scanner.scan());
                }

                // Log scan completion
                stopwatch.stop();
                long scanTime = stopwatch.elapsed(TimeUnit.MILLISECONDS);
                log.info("✅ Classpath scan completed successfully in {}ms", scanTime);
                log.debug(
                        "Discovery sources: {} modules, {} locations",
                        scanResult.getModuleReferences().size(),
                        scanResult.getClasspathURIs().size());
                if (scanResult.getModuleReferences().isEmpty()
                        && scanResult.getClasspathURIs().isEmpty())
                    throw new IllegalStateException(
                            "No scan sources matched; check registered module names and layers");
                if (log.isTraceEnabled()) {
                    log.trace(
                            "🔍 Scan details - Async: {}, Thread count: {}",
                            async,
                            async ? Runtime.getRuntime().availableProcessors() : 1);
                }

                // Process file scans
                stopwatch.reset();
                stopwatch.start();
                log.debug("📋 Processing file-based resources from scan results");
                long resourceProcessingStarted = StartupDiagnostics.begin();

                Map<String, ResourceList.ByteArrayConsumer> fileScans = quickScanFiles();
                int resourceCount = 0;

                for (String key : fileScans.keySet()) {
                    if (log.isTraceEnabled()) {
                        log.trace("🔍 Processing resources with name: {}", key);
                    }
                    scanResult.getResourcesWithLeafName(key).forEachByteArrayIgnoringIOException(fileScans.get(key));
                    resourceCount++;
                }

                // Process pattern-based scans
                log.debug("🔍 Processing pattern-matched resources from scan results");
                Map<Pattern, ResourceList.ByteArrayConsumer> patternScans = quickScanFilesPattern();
                int patternCount = 0;

                for (Pattern pattern : patternScans.keySet()) {
                    if (log.isTraceEnabled()) {
                        log.trace("🔍 Processing resources matching pattern: {}", pattern.pattern());
                    }
                    scanResult
                            .getResourcesMatchingPattern(pattern)
                            .forEachByteArrayIgnoringIOException(patternScans.get(pattern));
                    patternCount++;
                }

                stopwatch.stop();
                StartupDiagnostics.end("scan-resource-processing", resourceProcessingStarted, true);
                log.debug(
                        "📊 Resource processing completed - Processed {} named resources and {} pattern-matched"
                                + " resources in {}ms",
                        resourceCount,
                        patternCount,
                        stopwatch.elapsed(TimeUnit.MILLISECONDS));

            } catch (Exception mpe) {
                log.error("❌ Failed to run scanner: {}", mpe.getMessage(), mpe);
                log.debug("🔍 Scanner failure context - Async: {}, Config: {}", async, GuiceContext.config.toString());
                throw new IllegalStateException("Unable to complete application discovery", mpe);
            }

            if (log.isTraceEnabled()) {
                log.trace("📋 ClassGraph scanner initialization complete");
            }
        } else {
            log.debug("📋 Using existing ClassGraph scanner instance");
        }
    }

    /**
     * Configures the scanner from its setup with all inclusion/exclusion rules
     * and scanning options based on the GuiceContext configuration.
     *
     * @param graph The ClassGraph to apply the configuration to
     * @return the configured ClassGraph instance
     */
    private ClassGraph configureScanner(ClassGraph graph) {
        log.trace("🔧 Beginning ClassGraph scanner configuration");
        graph = ScanScope.configure(
                graph, getModulesInclusionsList(), IGuiceContext.scanModules, config.isExcludeParentModules());
        int configurationCount = 0;
        if (config.isAllowPaths()) {
            String[] paths = getPathsList();
            if (paths.length != 0) {
                log.trace("🔍 Configuring accepted paths: {} paths", paths.length);
                graph = graph.acceptPaths(paths);
                configurationCount++;
                if (log.isTraceEnabled()) {
                    log.trace("📋 Accepted paths: {}", Arrays.toString(paths));
                }
            }
        }
        if (GuiceContext.config.isExcludePaths()) {
            String[] blacklistList = getPathsBlacklistList();
            if (blacklistList.length != 0) {
                graph = graph.rejectPaths(blacklistList);
            }
        }

        String scanPackages = getSystemPropertyOrEnvironment("GUICEDEE_SCAN_PACKAGES", "");
        if (!scanPackages.isBlank()) {
            graph.acceptPackages(Arrays.stream(scanPackages.split(","))
                    .map(String::trim)
                    .filter(value -> !value.isEmpty())
                    .toArray(String[]::new));
        }

        if (GuiceContext.config.isIncludePackages()) {
            String[] packages = getPackagesList();
            if (packages.length != 0) {
                graph = graph.acceptPackages(packages);
            }
        }
        if (GuiceContext.config.isRejectPackages()) {
            String[] packages = getRejectedPackages();
            if (packages.length != 0) {
                graph = graph.rejectPackages(packages);
            }
        }
        if (GuiceContext.config.isFieldInfo()) {
            graph = graph.enableClassInfo();
            graph = graph.enableFieldInfo();
        }
        if (GuiceContext.config.isAnnotationScanning()) {
            graph = graph.enableClassInfo();
            graph = graph.enableAnnotationInfo();
        }
        if (GuiceContext.config.isMethodInfo()) {
            graph = graph.enableClassInfo();
            graph = graph.enableMethodInfo();
        }
        if (GuiceContext.config.isIgnoreFieldVisibility()) {
            graph = graph.enableClassInfo();
            graph = graph.enableFieldInfo();
            graph = graph.ignoreFieldVisibility();
        }
        if (GuiceContext.config.isIgnoreMethodVisibility()) {
            graph = graph.enableClassInfo();
            graph = graph.enableMethodInfo();
            graph = graph.ignoreMethodVisibility();
        }
        if (GuiceContext.config.isClasspathScanning()) {
            graph = graph.enableClassInfo();
        }
        if (GuiceContext.config.isVerbose()) {
            graph = graph.verbose();
        }
        if (GuiceContext.config.isIgnoreClassVisibility()) {
            graph = graph.enableClassInfo();
            graph = graph.ignoreClassVisibility();
        }
        return graph;
    }

    /**
     * Returns a complete list of packages to include in scanning.
     *
     * @return an array of package names to scan
     */
    private String[] getPackagesList() {
        Set<String> strings = new LinkedHashSet<>();
        Set<IPackageContentsScanner> exclusions =
                getLoader(IPackageContentsScanner.class, true, ServiceLoader.load(IPackageContentsScanner.class));
        if (exclusions.iterator().hasNext()) {
            for (IPackageContentsScanner exclusion : exclusions) {
                log.trace(
                        "Loading IPackageContentsScanner - {}",
                        exclusion.getClass().getCanonicalName());
                Set<String> searches = exclusion.searchFor();
                strings.addAll(searches);
            }
            log.debug("IPackageScanningContentsScanner - {}", strings.toString());
        }
        return strings.toArray(new String[0]);
    }

    /**
     * Returns a complete list of packages to reject from scanning.
     *
     * @return an array of package names to exclude
     */
    private String[] getRejectedPackages() {
        Set<String> strings = new LinkedHashSet<>();
        Set<IPackageRejectListScanner> exclusions =
                getLoader(IPackageRejectListScanner.class, true, ServiceLoader.load(IPackageRejectListScanner.class));
        if (exclusions.iterator().hasNext()) {
            for (IPackageRejectListScanner exclusion : exclusions) {
                log.debug(
                        "📦 Loading IPackageContentsScanner - {}",
                        exclusion.getClass().getCanonicalName());
                Set<String> searches = exclusion.exclude();
                strings.addAll(searches);
            }
            log.trace("IPackageScanningContentsScanner - {}", strings.toString());
        }
        return strings.toArray(new String[0]);
    }

    /**
     * Returns a complete list of allowed paths for scanning.
     *
     * @return an array of path strings to include
     */
    private String[] getPathsList() {
        Set<String> strings = new TreeSet<>();
        Set<IPathContentsScanner> exclusions =
                getLoader(IPathContentsScanner.class, true, ServiceLoader.load(IPathContentsScanner.class));
        if (exclusions.iterator().hasNext()) {
            for (IPathContentsScanner exclusion : exclusions) {
                log.debug(
                        "Loading IPathScanningContentsScanner - {}",
                        exclusion.getClass().getCanonicalName());
                Set<String> searches = exclusion.searchFor();
                strings.addAll(searches);
            }
            log.trace("IPathScanningContentsScanner - {}", strings.toString());
        }
        return strings.toArray(new String[0]);
    }

    /**
     * Returns a complete list of paths to reject from scanning.
     *
     * @return an array of path strings to exclude
     */
    private String[] getPathsBlacklistList() {
        Set<String> strings = new TreeSet<>();
        Set<IPathContentsRejectListScanner> exclusions = loadPathRejectScanners();
        if (exclusions.iterator().hasNext()) {
            for (IPathContentsRejectListScanner exclusion : exclusions) {
                log.debug(
                        "Loading IPathContentsRejectListScanner - {}",
                        exclusion.getClass().getCanonicalName());
                Set<String> searches = exclusion.searchFor();
                strings.addAll(searches);
            }
            log.trace("IPathContentsRejectListScanner - {}", strings.toString());
        }
        return strings.toArray(new String[0]);
    }

    private Set<String> getModulesInclusionsList() {
        Set<String> names = new TreeSet<>(registerModuleForScanning);
        for (IGuiceScanModuleInclusions<?> provider : loadModuleInclusionScanners())
            names.addAll(provider.includeModules());
        String configured = getSystemPropertyOrEnvironment("GUICEDEE_SCAN_INCLUDE_MODULES", "");
        Arrays.stream(configured.split(",")).map(String::trim).filter(name -> !name.isEmpty()).forEach(names::add);
        return names;
    }

    /** Loads registered module inclusion providers without starting the scanner. */
    public Set<IGuiceScanModuleInclusions> loadModuleInclusionScanners() {
        return getLoader(IGuiceScanModuleInclusions.class, true, ServiceLoader.load(IGuiceScanModuleInclusions.class));
    }

    /**
     * Collects file-name-based resource scan handlers from registered scanners.
     *
     * @return a map of file names to byte-array consumers
     */
    private Map<String, ResourceList.ByteArrayConsumer> quickScanFiles() {
        Map<String, ResourceList.ByteArrayConsumer> fileScans = new HashMap<>();
        Set<IFileContentsScanner> fileScanners =
                getLoader(IFileContentsScanner.class, true, ServiceLoader.load(IFileContentsScanner.class));

        try {
            for (IFileContentsScanner fileScanner : fileScanners) {
                log.debug(
                        "Loading IFileContentsScanner - {}",
                        fileScanner.getClass().getCanonicalName());
                fileScans.putAll(fileScanner.onMatch());
            }
        } catch (Throwable e) {
            log.error("❌ Failed to scan for files: {}", e.getMessage(), e);
        }
        return fileScans;
    }

    /**
     * Collects pattern-based resource scan handlers from registered scanners.
     *
     * @return a map of patterns to byte-array consumers
     */
    private Map<Pattern, ResourceList.ByteArrayConsumer> quickScanFilesPattern() {
        Map<Pattern, ResourceList.ByteArrayConsumer> fileScans = new HashMap<>();
        Set<IFileContentsPatternScanner> fileScanners = getLoader(
                IFileContentsPatternScanner.class, true, ServiceLoader.load(IFileContentsPatternScanner.class));
        for (IFileContentsPatternScanner fileScanner : fileScanners) {
            log.debug(
                    "Loading IFileContentsPatternScanner - {}",
                    fileScanner.getClass().getCanonicalName());
            fileScans.putAll(fileScanner.onMatch());
        }
        return fileScans;
    }

    /**
     * Loads and caches a set of service implementations without injection.
     *
     * @param loaderType    the service type class
     * @param <T>           the service type
     * @param dontInject    ignored, kept for API compatibility
     * @param serviceLoader the service loader to use
     * @return a cached set of service implementations
     */
    @SuppressWarnings("unchecked")
    public <T extends IDefaultService<T>> Set<T> getLoader(
            Class<T> loaderType, @SuppressWarnings("unused") boolean dontInject, ServiceLoader<T> serviceLoader) {
        if (!IGuiceContext.getAllLoadedServices().containsKey(loaderType)) {
            Set<T> loader = IGuiceContext.loaderToSetNoInjection(serviceLoader);
            IGuiceContext.getAllLoadedServices().put(loaderType, loader);
        }
        return (Set<T>) IGuiceContext.getAllLoadedServices().get(loaderType);
    }

    /**
     * Loads and caches a sorted set of service implementations, using injection when available.
     *
     * @param loaderType    the service type class
     * @param <T>           the service type (must be {@link Comparable})
     * @param serviceLoader the service loader to use
     * @return a cached set of service implementations
     */
    @SuppressWarnings("unchecked")
    public <T extends IDefaultService<T>> Set<T> getLoader(Class<T> loaderType, ServiceLoader<T> serviceLoader) {
        if (!IGuiceContext.getAllLoadedServices().containsKey(loaderType)) {
            Set<T> loader;
            if (GuiceContext.buildingInjector || injector == null) {
                loader = IGuiceContext.loaderToSetNoInjection(serviceLoader);
            } else {
                loader = IGuiceContext.loaderToSet(serviceLoader);
            }
            IGuiceContext.getAllLoadedServices().put(loaderType, loader);
        }
        return (Set<T>) IGuiceContext.getAllLoadedServices().get(loaderType);
    }

    /**
     * Indicates whether the injector is currently being constructed.
     *
     * @return {@code true} while the injector is building
     */
    @Override
    public boolean isBuildingInjector() {
        return buildingInjector;
    }

    /**
     * Returns the current classpath scanner
     *
     * @return Default processors count
     */
    @SuppressWarnings("unused")
    public ClassGraph getScanner() {
        return scanner;
    }

    /**
     * Sets the classpath scanner
     *
     * @param scanner Sets the scanner to a specific instance
     */
    @SuppressWarnings("unused")
    public static void setScanner(ClassGraph scanner) {
        GuiceContext.instance().scanner = scanner;
    }

    /**
     * Initializes and executes post-startup services in order of their priority (sortOrder).
     *
     * @return a {@link Uni} that completes when all post-startup services have finished
     */
    private Uni<Boolean> loadPostStartups(Lifecycle current) {
        log.debug("🚀 Initializing post-startup services");
        Stopwatch totalStopwatch = Stopwatch.createStarted();
        long postStartupStarted = StartupDiagnostics.begin();

        io.vertx.core.Vertx vertx = IGuiceContext.get(io.vertx.core.Vertx.class);
        Set<IGuicePostStartup<?>> startupSet = loadPostStartupServices().stream()
                .map(a -> (IGuicePostStartup<?>) a)
                .collect(Collectors.toSet());

        TreeMap<Integer, List<IGuicePostStartup<?>>> groupedStartups = startupSet.stream()
                .collect(Collectors.groupingBy(IGuicePostStartup::sortOrder, TreeMap::new, Collectors.toList()));
        Set<IGuicePostStartup<?>> sortedStartups = new LinkedHashSet<>();

        return Multi.createFrom()
                .iterable(groupedStartups.entrySet())
                .onItem()
                .transformToUniAndConcatenate(entry -> {
                    if (current.stopping)
                        return Uni.createFrom().failure(new IllegalStateException("Guice context is stopping"));
                    int sortOrder = entry.getKey();
                    List<IGuicePostStartup<?>> group = entry.getValue();
                    // group.sort(Comparator.comparing(IGuicePostStartup::sortOrder));
                    List<Uni<Boolean>> startupsInGroup = new ArrayList<>();
                    for (IGuicePostStartup<?> startup : group) {
                        log.debug(
                                "🔄 Preparing post-startup service: {} with sort order: {}",
                                startup.getClass().getSimpleName(),
                                sortOrder);
                        IGuicePostStartup<?> instance = IGuiceContext.get(startup.getClass());
                        if (sortedStartups.add(instance)) {
                            List<Uni<Boolean>> postLoadResults = StartupDiagnostics.measure(
                                    "post-hook-prepare:" + instance.getClass().getName(), instance::postLoad);
                            if (postLoadResults != null) {
                                for (Uni<Boolean> postLoadResult : postLoadResults) {
                                    Uni<Boolean> onContext = Uni.createFrom().<Boolean>emitter(em -> {
                                        long hookStarted = StartupDiagnostics.begin();
                                        vertx.runOnContext(v -> {
                                            try {
                                                if (current.stopping)
                                                    throw new IllegalStateException("Guice context is stopping");
                                                postLoadResult
                                                        .invoke(a -> log.trace("✅ Completed postload : "
                                                                + startup.getClass()
                                                                        .getCanonicalName()))
                                                        .onItem()
                                                        .transform(a -> true)
                                                        .subscribe()
                                                        .with(
                                                                result -> {
                                                                    StartupDiagnostics.end(
                                                                            "post-hook-complete:"
                                                                                    + startup.getClass()
                                                                                            .getName(),
                                                                            hookStarted,
                                                                            true);
                                                                    em.complete(result);
                                                                },
                                                                failure -> {
                                                                    StartupDiagnostics.end(
                                                                            "post-hook-complete:"
                                                                                    + startup.getClass()
                                                                                            .getName(),
                                                                            hookStarted,
                                                                            false);
                                                                    em.fail(failure);
                                                                });
                                            } catch (Throwable failure) {
                                                StartupDiagnostics.end(
                                                        "post-hook-complete:"
                                                                + startup.getClass()
                                                                        .getName(),
                                                        hookStarted,
                                                        false);
                                                em.fail(failure);
                                            }
                                        });
                                    });
                                    startupsInGroup.add(onContext);
                                }
                            }
                        }
                    }
                    if (startupsInGroup.isEmpty()) {
                        return Uni.createFrom().item(true);
                    }
                    log.debug("⏳ Awaiting {} post-startup unis in group [{}]", startupsInGroup.size(), sortOrder);
                    return Uni.join()
                            .all(startupsInGroup)
                            .andFailFast()
                            .onItem()
                            .invoke(results -> log.debug(
                                    "✅ Post-startup group [{}] completed - {} services", sortOrder, results.size()))
                            .onItem()
                            .transform(results -> true);
                })
                .collect()
                .asList()
                .replaceWith(true)
                .onItem()
                .invoke(ignored -> {
                    if (current.stopping) throw new IllegalStateException("Guice context is stopping");
                    StartupDiagnostics.end("post-startup", postStartupStarted, true);
                    current.ready.complete(null);
                })
                .onFailure()
                .invoke(failure -> {
                    StartupDiagnostics.end("post-startup", postStartupStarted, false);
                    current.ready.completeExceptionally(failure);
                })
                .eventually(() -> {
                    totalStopwatch.stop();
                    log.info(
                            "🎉 Post-startup initialization setup completed in {}ms",
                            totalStopwatch.elapsed(TimeUnit.MILLISECONDS));
                });
    }

    /**
     * Returns the Guice Config Instance
     *
     * @return The singleton Guice Config instance. Also available with @Inject
     */
    public GuiceConfig<?> getConfig() {
        return GuiceContext.config;
    }

    /**
     * Loads the service lists of post startup's for manual additions
     *
     * @return The list of guice post startups
     */
    public Set<IGuicePostStartup<?>> loadPostStartupServices() {
        return new TreeSet<>(getLoader(IGuicePostStartup.class, ServiceLoader.load(IGuicePostStartup.class)));
    }

    /**
     * Loads the service list of path reject scanners.
     *
     * @return the set of path reject scanners
     */
    public Set<IPathContentsRejectListScanner> loadPathRejectScanners() {
        return getLoader(
                IPathContentsRejectListScanner.class, true, ServiceLoader.load(IPathContentsRejectListScanner.class));
    }

    /**
     * Loads the service list of pre-startup services.
     *
     * @return the set of pre-startup services
     */
    public Set<IGuicePreStartup> loadPreStartupServices() {
        return new TreeSet<>(getLoader(IGuicePreStartup.class, true, ServiceLoader.load(IGuicePreStartup.class)));
    }

    /**
     * Loads the service list of pre-destroy services.
     *
     * @return the set of pre-destroy services
     */
    public Set<IGuicePreDestroy> loadPreDestroyServices() {
        // IDefaultService.compareTo is not a valid equality comparator for equal priorities.
        // Use an explicit total ordering and retain every distinct provider.
        Set<IGuicePreDestroy> hooks =
                getLoader(IGuicePreDestroy.class, true, ServiceLoader.load(IGuicePreDestroy.class));
        return hooks.stream()
                .sorted(Comparator.comparingInt((IGuicePreDestroy hook) -> hook.shutdownSortOrder())
                        .thenComparing(hook -> hook.getClass().getName()))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * Loads the service list of Guice modules.
     *
     * @return the set of Guice modules
     */
    public Set<IGuiceModule> loadIGuiceModules() {
        return new TreeSet<>(getLoader(IGuiceModule.class, true, ServiceLoader.load(IGuiceModule.class)));
    }

    /**
     * Loads the service lists of guice configurators (before pre-startup) for manual additions
     *
     * @return The list of guice configs
     */
    public Set<IGuiceConfigurator> loadIGuiceConfigs() {
        return getLoader(IGuiceConfigurator.class, true, ServiceLoader.load(IGuiceConfigurator.class));
    }

    /**
     * Method loadPreStartups gets the pre startups and loads them up
     */
    private void loadPreStartups() {
        log.info("🚀 Initializing pre-startup services");
        Stopwatch totalStopwatch = Stopwatch.createStarted();

        // Load all pre-startup services
        Set<IGuicePreStartup<?>> preStartups = (Set) loadPreStartupServices();
        log.debug("📋 Found {} pre-startup service implementations", preStartups.size());

        if (preStartups.isEmpty()) {
            log.debug("ℹ️ No pre-startup services found, skipping initialization phase");
            return;
        }

        // Group pre-startups by sort order for sequential execution
        Map<Integer, List<IGuicePreStartup<?>>> groupedStartups = preStartups.stream()
                .collect(Collectors.groupingBy(IGuicePreStartup::sortOrder, TreeMap::new, Collectors.toList()));

        log.debug("🔢 Pre-startup services grouped into {} priority levels", groupedStartups.size());

        if (log.isTraceEnabled()) {
            groupedStartups.forEach(
                    (order, services) -> log.trace("🔍 Priority level [{}] has {} services", order, services.size()));
        }

        // Execute each group in order
        int successCount = 0;
        int failureCount = 0;

        for (Map.Entry<Integer, List<IGuicePreStartup<?>>> entry : groupedStartups.entrySet()) {
            Integer key = entry.getKey();
            List<IGuicePreStartup<?>> value = entry.getValue();

            log.debug("🔄 Executing pre-startup group with priority [{}] - {} services", key, value.size());
            Stopwatch groupStopwatch = Stopwatch.createStarted();

            List<Future<Boolean>> groupFutures = new ArrayList<>();
            // Track futures to their originating service for better diagnostics
            Map<Future<?>, String> futureServiceNames = new IdentityHashMap<>();
            for (IGuicePreStartup<?> iGuicePreStartup : value) {
                String serviceName = iGuicePreStartup.getClass().getSimpleName();
                log.debug("🚀 Starting pre-startup service [{}] with priority [{}]", serviceName, key);

                try {
                    long hookStarted = StartupDiagnostics.begin();
                    List<Future<Boolean>> serviceFutures = StartupDiagnostics.measure(
                            "pre-hook-prepare:" + iGuicePreStartup.getClass().getName(), iGuicePreStartup::onStartup);
                    // Remember each future's source service and attach completion logging
                    for (Future<Boolean> f : serviceFutures) {
                        futureServiceNames.put(f, serviceName);
                        f.onComplete(ar -> {
                            StartupDiagnostics.end(
                                    "pre-hook-complete:"
                                            + iGuicePreStartup.getClass().getName(),
                                    hookStarted,
                                    ar.succeeded());
                            if (ar.succeeded()) {
                                log.debug("✅ Pre-startup future for service [{}] completed successfully", serviceName);
                            } else {
                                Throwable cause = ar.cause();
                                String msg = (cause != null ? cause.getMessage() : "unknown error");
                                log.error("❌ Pre-startup future for service [{}] failed: {}", serviceName, msg, cause);
                            }
                        });
                    }
                    groupFutures.addAll(serviceFutures);

                    if (log.isTraceEnabled()) {
                        log.trace("📊 Service [{}] returned {} futures to await", serviceName, serviceFutures.size());
                    }
                } catch (Exception e) {
                    log.error("❌ Failed to execute pre-startup service [{}]: {}", serviceName, e.getMessage(), e);
                    throw new IllegalStateException("Pre-startup service failed: " + serviceName, e);
                }
            }

            // Wait for all futures in this group to complete
            try {
                log.debug("⏳ Waiting for {} futures in priority group [{}]", groupFutures.size(), key);
                Future<CompositeFuture> compositeFuture = Future.all(groupFutures);
                compositeFuture.await(
                        Long.parseLong(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                                "GUICEDEE_STARTUP_TIMEOUT_SECONDS", "60")),
                        TimeUnit.SECONDS);

                if (compositeFuture.succeeded()) {
                    successCount += groupFutures.size();
                    groupStopwatch.stop();
                    log.debug(
                            "✅ Pre-startup group [{}] completed successfully in {}ms",
                            key,
                            groupStopwatch.elapsed(TimeUnit.MILLISECONDS));
                } else {
                    failureCount += (groupFutures.size() - successCount);
                    log.warn(
                            "⚠️ Some pre-startup operations in group [{}] failed: {}",
                            key,
                            compositeFuture.cause().getMessage());
                    throw new IllegalStateException("Pre-startup group failed: " + key, compositeFuture.cause());
                }
            } catch (TimeoutException e) {
                failureCount += (groupFutures.size() - successCount);
                log.error("⏱️ Timeout waiting for pre-startup group [{}] after 10 seconds: {}", key, e.getMessage(), e);
                // Log which futures are still pending to identify slow services
                long pendingCount =
                        groupFutures.stream().filter(f -> !f.isComplete()).count();
                if (pendingCount > 0) {
                    log.error(
                            "🐢 {} pre-startup futures still pending in group [{}] after timeout:", pendingCount, key);
                    for (Future<Boolean> f : groupFutures) {
                        if (!f.isComplete()) {
                            String svc = futureServiceNames.getOrDefault(f, "<unknown-service>");
                            log.error("   • Pending future from service [{}] -> {}", svc, f);
                        }
                    }
                    log.error(
                            "💡 Tip: enable TRACE logging to see detailed start/completion of each future, or increase"
                                    + " the timeout if expected.");
                }
                throw new IllegalStateException("Pre-startup group timed out: " + key, e);
            }
        }

        // Log summary
        totalStopwatch.stop();
        log.info(
                "🎉 Pre-startup initialization completed in {}ms - Success: {}, Failed: {}",
                totalStopwatch.elapsed(TimeUnit.MILLISECONDS),
                successCount,
                failureCount);
    }

    /**
     * Returns whether the classpath scanner runs asynchronously.
     *
     * @return {@code true} when scanning uses parallel execution
     */
    public boolean isAsync() {
        return async;
    }

    /**
     * Sets whether the scanner must run asynchronously.
     *
     * @param async {@code true} to enable parallel scanning
     */
    public void setAsync(boolean async) {
        this.async = async;
    }

    /**
     * Console layout options for the default console appenders.
     */
    public enum ConsoleLayoutOption {
        /**
         * The current layout
         */
        CURRENT,
        /**
         * Fixed layout
         */
        FIXED,
        /**
         * Highlighted layout
         */
        HIGHLIGHT,
        /**
         * JSON layout
         */
        JSON
    }
}
