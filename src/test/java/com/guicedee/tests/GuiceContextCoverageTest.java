package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.guicedinjection.GuiceContext;
import com.guicedee.guicedinjection.GuiceContext.ConsoleLayoutOption;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.ConsoleAppender;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.Test;

class GuiceContextCoverageTest {
    @Test
    void validatesLogLevelNamesAndUpdatesTheCurrentLogger() {
        Level previous = GuiceContext.getDefaultLogLevel();
        try {
            GuiceContext.setDefaultLogLevel("dEbUg");
            assertLogLevel(Level.DEBUG);
            GuiceContext.setDefaultLogLevel("unrecognized-level");
            assertLogLevel(Level.DEBUG);
            GuiceContext.setDefaultLogLevel((String) null);
            GuiceContext.setDefaultLogLevel((Level) null);
            assertLogLevel(Level.DEBUG);
            GuiceContext.setDefaultLogLevel(Level.ERROR);
            assertLogLevel(Level.ERROR);
        } finally {
            GuiceContext.setDefaultLogLevel(previous);
        }
    }

    @Test
    void switchesTheConsoleLayoutOnBothStreams() {
        GuiceContext.instance();
        var configuration = ((LoggerContext) LogManager.getContext(false)).getConfiguration();
        try {
            GuiceContext.setConsoleLayout(ConsoleLayoutOption.FIXED);
            var stdout = assertInstanceOf(ConsoleAppender.class, configuration.getAppender("Stdout"));
            var stderr = assertInstanceOf(ConsoleAppender.class, configuration.getAppender("Stderr"));
            assertEquals(ConsoleAppender.Target.SYSTEM_OUT, stdout.getTarget());
            assertEquals(ConsoleAppender.Target.SYSTEM_ERR, stderr.getTarget());
            var fixed = assertInstanceOf(PatternLayout.class, stdout.getLayout());
            assertTrue(fixed.getConversionPattern().contains("%-20.20t"));
            assertSame(fixed, stderr.getLayout());

            GuiceContext.setConsoleLayout(ConsoleLayoutOption.HIGHLIGHT);
            var current = assertInstanceOf(ConsoleAppender.class, configuration.getAppender("Stdout"));
            var highlight = assertInstanceOf(PatternLayout.class, current.getLayout());
            assertTrue(highlight.getConversionPattern().contains("%highlight"));
            assertFalse(stdout.isStarted());
            assertFalse(stderr.isStarted());

            GuiceContext.setConsoleLayout(ConsoleLayoutOption.JSON);
            var json = configuration.getAppender("Stdout").getLayout();
            assertEquals("application/json", json.getContentType().split(";")[0]);
            assertSame(json, configuration.getAppender("Stderr").getLayout());
        } finally {
            GuiceContext.setConsoleLayout(ConsoleLayoutOption.CURRENT);
        }
    }

    @Test
    void rejectsRawScanInSpiModeWithoutStartingTheInjector() {
        String mode = "GUICEDEE_DISCOVERY_MODE";
        String previous = System.setProperty(mode, "spi");
        try {
            var context = GuiceContext.instance();
            assertTrue(context.existingInjector().isEmpty());
            var failure = assertThrows(IllegalStateException.class, context::getScanResult);
            assertTrue(failure.getMessage().contains("SPI-only mode"));
            assertTrue(context.existingInjector().isEmpty());
        } finally {
            if (previous == null) {
                System.clearProperty(mode);
            } else {
                System.setProperty(mode, previous);
            }
        }
    }

    private static void assertLogLevel(Level expected) {
        assertEquals(expected, GuiceContext.getDefaultLogLevel());
        var context = (LoggerContext) LogManager.getContext(false);
        assertEquals(expected, context.getConfiguration().getRootLogger().getLevel());
    }
}
