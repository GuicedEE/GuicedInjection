package com.guicedee.tests;

import com.guicedee.guicedinjection.GuiceContext;
import org.apache.logging.log4j.LogManager;

/** Standalone JPMS probe for the native console path. Run with CLOUD=true. */
public final class NativeCloudLoggingProbe {
    public static void main(String[] args) {
        GuiceContext.getDefaultLogLevel();
        var logger = LogManager.getLogger("guicedee.cloud.native.probe");
        logger.info("native-cloud-info");
        logger.error("native-cloud-error");
        LogManager.shutdown();
    }
}
