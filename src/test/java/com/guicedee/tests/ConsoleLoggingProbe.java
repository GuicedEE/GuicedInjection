package com.guicedee.tests;

import com.guicedee.client.utils.LogUtils;
import com.guicedee.guicedinjection.GuiceContext;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.appender.ConsoleAppender;
import org.apache.logging.log4j.core.config.Property;

/** Fresh JVM fixture for console ownership, routing and thresholds. */
public final class ConsoleLoggingProbe {
    public static void main(String[] args) {
        String mode = args[0];
        var context = (LoggerContext) LogManager.getContext(false);
        var config = context.getConfiguration();
        var root = config.getRootLogger();
        if (mode.equals("standalone") || mode.equals("lookalike")) {
            root.getAppenders().keySet().forEach(root::removeAppender);
            root.setLevel(Level.TRACE);
            if (mode.equals("lookalike")) {
                for (var target : ConsoleAppender.Target.values()) {
                    String name = target == ConsoleAppender.Target.SYSTEM_OUT ? "Stdout" : "Stderr";
                    var appender = ConsoleAppender.newBuilder()
                            .setName(name)
                            .setTarget(target)
                            .build();
                    appender.start();
                    config.addAppender(appender);
                    root.addAppender(appender, Level.OFF, null);
                }
            }
            LogUtils.addHighlightedConsoleLogger(Level.WARN);
            LogUtils.addHighlightedConsoleLogger(Level.DEBUG);
            require(root.getAppenders().containsKey("ConsoleStdOutHighlight"), "standalone console was suppressed");
        } else {
            if (mode.equals("early")) LogUtils.addHighlightedConsoleLogger(Level.INFO);
            GuiceContext.getDefaultLogLevel();
            if (mode.equals("reconfigured")) GuiceContext.setConsoleLayout(GuiceContext.ConsoleLayoutOption.JSON);
            if (mode.equals("partial")) {
                root.removeAppender("Stderr");
                LogUtils.addHighlightedConsoleLogger(Level.WARN);
                require(root.getAppenders().containsKey("ConsoleStdOutHighlight"), "partial pair suppressed helper");
                LogManager.shutdown();
                return;
            }
            LogUtils.addHighlightedConsoleLogger(Level.INFO);
            LogUtils.addHighlightedConsoleLogger(Level.ERROR);
            LogUtils.addConsoleLogger(Level.DEBUG);
            require(
                    !root.getAppenders().containsKey("ConsoleStdOutHighlight")
                            && !root.getAppenders().containsKey("ConsoleStdOut"),
                    "standalone console survived managed pair");
        }
        var exported = new AtomicInteger();
        var exporter = new AbstractAppender("ProbeExport", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                exported.incrementAndGet();
            }
        };
        exporter.start();
        config.addAppender(exporter);
        root.addAppender(exporter, Level.ALL, null);
        context.updateLoggers();
        var logger = LogManager.getLogger("guicedee.console.probe");
        for (Level level : List.of(Level.TRACE, Level.DEBUG, Level.INFO, Level.WARN, Level.ERROR, Level.FATAL))
            logger.log(level, "CONSOLE_PROBE_" + level);
        require(exported.get() == 6, "separate appender lost or duplicated events");
        LogManager.shutdown();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
