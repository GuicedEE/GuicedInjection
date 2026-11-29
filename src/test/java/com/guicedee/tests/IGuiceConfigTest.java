package com.guicedee.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.guicedee.client.*;
import com.guicedee.client.services.IGuiceConfig;
import com.guicedee.client.services.lifecycle.IGuiceConfigurator;
import com.guicedee.guicedinjection.GuiceConfig;
import com.guicedee.guicedinjection.GuiceContext;
import lombok.extern.log4j.Log4j2;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@Log4j2
public class IGuiceConfigTest implements IGuiceConfigurator<IGuiceConfigTest> {
    @BeforeEach
    public void setUp() {
        // Surefire gives this class a fresh JVM. A destroyed context cannot restart.
        // Lifecycle probes in this test module run in their own explicit harness.
        IGuiceContext.getAllLoadedServices()
                .put(com.guicedee.client.services.lifecycle.IGuicePostStartup.class, java.util.Set.of());
    }

    @Test
    public void testConfig() {
        // LogFactory.configureConsoleColourOutput(Level.FINE);
        GuiceContext.instance().loadIGuiceConfigs().add(new IGuiceConfigTest());
        IGuiceContext.getContext().inject();
        GuiceConfig config = IGuiceContext.get(GuiceConfig.class);
        config = GuiceContext.instance().getConfig();

        assertFalse(config.isServiceLoadWithClassPath());
        assertTrue(config.isAnnotationScanning());
        assertTrue(config.isFieldInfo());
        assertTrue(config.isIgnoreFieldVisibility());
        assertTrue(config.isIgnoreMethodVisibility());
        assertTrue(config.isMethodInfo());
        assertTrue(config.isIncludePackages());
        assertTrue(config.isFieldScanning());
    }

    @Override
    public IGuiceConfig configure(IGuiceConfig config) {
        config.setIgnoreMethodVisibility(true)
                .setExcludeModulesAndJars(true)
                .setExcludePaths(true)
                .setAllowPaths(true)
                .setIncludePackages(true)
                .setAnnotationScanning(true)
                .setPathScanning(true)
                .setClasspathScanning(true)
                .setFieldInfo(true)
                .setFieldScanning(true)
                .setIgnoreFieldVisibility(true)
                .setMethodInfo(true);
        return config;
    }
}
