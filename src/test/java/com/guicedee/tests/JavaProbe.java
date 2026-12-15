package com.guicedee.tests;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

final class JavaProbe {
    private JavaProbe() {}

    static ProcessBuilder process(List<String> command) {
        var arguments = new ArrayList<>(command);
        // Probe JVMs inherit the JaCoCo destination explicitly because their working directories differ.
        ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(arg -> arg.startsWith("-javaagent:") && arg.contains("org.jacoco.agent-"))
                .findFirst()
                .ifPresent(agent -> arguments.add(1, agent));
        return new ProcessBuilder(arguments);
    }
}
