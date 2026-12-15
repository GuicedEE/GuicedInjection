module guice.injection.tests {
    requires java.compiler;
    requires java.management;
    uses java.net.spi.URLStreamHandlerProvider;

    provides com.guicedee.client.services.IGuiceDiscovery with
            com.guicedee.tests.discovery.DiscoveryLifecycleProbe.Index;
    provides com.guicedee.vertx.spi.VerticleStartup with
            com.guicedee.tests.StartupReadinessHooks.Global,
            com.guicedee.tests.discovery.DiscoveryLifecycleProbe.FirstStartup,
            com.guicedee.tests.discovery.DiscoveryLifecycleProbe.SecondStartup;

    opens com.guicedee.tests.discovery to
            com.google.guice,
            com.guicedee.vertx;

    uses com.guicedee.client.services.config.IGuiceScanModuleInclusions;
    provides com.guicedee.client.services.config.IGuiceScanModuleInclusions with
            com.guicedee.tests.discovery.DiscoveryLifecycleProbe.ModuleInclusions;

    requires transitive com.guicedee.guicedinjection;
    requires static lombok;
    requires org.junit.jupiter.api;
    requires org.apache.logging.log4j;
    requires org.apache.logging.log4j.core;
    // requires org.slf4j;
    // requires org.apache.logging.log4j.slf4j2.impl;

    opens com.guicedee.tests to
            org.junit.platform.commons,
            com.google.guice,
            com.guicedee.guicedinjection;
}
