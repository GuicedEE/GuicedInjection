package com.guicedee.guicedinjection.implementations;

import com.guicedee.client.Environment;
import com.guicedee.client.services.config.IGuiceScanJarExclusions;
import com.guicedee.client.services.config.IGuiceScanModuleExclusions;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Infrastructure engines that do not supply application discovery metadata.
 * Annotation APIs, Guiced modules, persistence, REST and extension libraries remain scanned.
 * Exclusion affects ClassGraph only, not class loading or Java ServiceLoader.
 */
public class GuiceDefaultModuleExclusions
        implements IGuiceScanModuleExclusions<GuiceDefaultModuleExclusions>,
                IGuiceScanJarExclusions<GuiceDefaultModuleExclusions> {
    private static final List<Library> LIBRARIES = List.of(
            new Library("com.google.guice", "guice"),
            new Library("com.google.common", "guava"),
            new Library("com.google.common.util.concurrent.internal", "failureaccess"),
            new Library("org.objectweb.asm", "asm"),
            new Library("org.apache.commons.lang3", "commons-lang3"),
            new Library("commons.math3", "commons-math3"),
            new Library("org.apache.logging.log4j", "log4j-api"),
            new Library("org.apache.logging.log4j.core", "log4j-core"),
            new Library("org.apache.logging.log4j.jul", "log4j-jul"),
            new Library("org.apache.logging.log4j.slf4j2.impl", "log4j-slf4j2-impl"),
            new Library("org.apache.logging.log4j.layout.template.json", "log4j-layout-template-json"),
            new Library("org.slf4j", "slf4j-api"),
            new Library("io.github.classgraph", "classgraph"),
            new Library("io.github.classgraph.classpath", "classgraph-classpath"),
            new Library("io.github.classgraph.vfs", "classgraph-vfs"),
            new Library("io.github.classgraph.base", "classgraph-base"),
            new Library("tools.jackson.core", "jackson-core"),
            new Library("tools.jackson.databind", "jackson-databind"),
            new Library("io.vertx.core", "vertx-core"),
            new Library("io.vertx.core.logging", "vertx-core-logging"),
            new Library("io.netty.common", "netty-common"),
            new Library("io.netty.buffer", "netty-buffer"),
            new Library("io.netty.transport", "netty-transport"),
            new Library("io.netty.handler", "netty-handler"),
            new Library("io.netty.transport.unix.common", "netty-transport-native-unix-common"),
            new Library("io.netty.codec", "netty-codec-base"),
            new Library("io.netty.handler.proxy", "netty-handler-proxy"),
            new Library("io.netty.codec.socks", "netty-codec-socks"),
            new Library("io.netty.codec.http", "netty-codec-http"),
            new Library("io.netty.codec.compression", "netty-codec-compression"),
            new Library("io.netty.codec.http2", "netty-codec-http2"),
            new Library("io.netty.codec.classes.quic", "netty-codec-classes-quic"),
            new Library("io.netty.codec.http3", "netty-codec-http3"),
            new Library("io.netty.resolver", "netty-resolver"),
            new Library("io.netty.resolver.dns", "netty-resolver-dns"),
            new Library("io.netty.codec.dns", "netty-codec-dns"),
            new Library("io.netty.tcnative.classes.openssl", "netty-tcnative-classes"));

    private static boolean enabled() {
        return Boolean.parseBoolean(
                Environment.getSystemPropertyOrEnvironment("GUICEDEE_SCAN_DEFAULT_EXCLUSIONS", "true"));
    }

    private static Set<String> restored(String property) {
        return new LinkedHashSet<>(Arrays.stream(
                        Environment.getSystemPropertyOrEnvironment(property, "").split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList());
    }

    /** Exact module names. Reinclude by listing names in GUICEDEE_SCAN_INCLUDE_MODULES. */
    @Override
    public Set<String> excludeModules() {
        Set<String> excluded = new LinkedHashSet<>();
        if (enabled()) LIBRARIES.forEach(library -> excluded.add(library.module()));
        excluded.removeAll(restored("GUICEDEE_SCAN_INCLUDE_MODULES"));
        return excluded;
    }

    /** Versioned artifact patterns. Reinclude by artifact ID in GUICEDEE_SCAN_INCLUDE_ARTIFACTS. */
    @Override
    public Set<String> excludeJars() {
        Set<String> excluded = new LinkedHashSet<>();
        Set<String> included = restored("GUICEDEE_SCAN_INCLUDE_ARTIFACTS");
        if (enabled())
            LIBRARIES.stream()
                    .filter(library -> !included.contains(library.artifact()))
                    .forEach(library -> {
                        // A numeric version prefix avoids swallowing sibling artifacts and application JARs.
                        for (int digit = 0; digit <= 9; digit++)
                            excluded.add(library.artifact() + "-" + digit + "*.jar");
                    });
        return excluded;
    }

    private record Library(String module, String artifact) {}
}
