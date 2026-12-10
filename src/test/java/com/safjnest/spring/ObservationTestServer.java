package com.safjnest.spring;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import jakarta.servlet.Servlet;

public final class ObservationTestServer implements AutoCloseable {

    private final Tomcat tomcat = new Tomcat();
    private final Path directory = Files.createTempDirectory("beebot-observation-test-");
    private final Context context;
    private final PrometheusMeterRegistry registry;

    public ObservationTestServer(PrometheusMeterRegistry registry) throws Exception {
        this.registry = registry;
        tomcat.setBaseDir(directory.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        context = tomcat.addContext("", directory.toString());
        if (registry != null)
            SpringServer.registerObservation(context, registry, tomcat.getConnector());
    }

    public Context context() {
        return context;
    }

    public void addServlet(String name, String mapping, Servlet servlet) {
        Tomcat.addServlet(context, name, servlet).setAsyncSupported(true);
        context.addServletMappingDecoded(mapping, name);
    }

    public void start() throws Exception {
        tomcat.start();
    }

    public URI uri(String path) {
        return URI.create("http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + path);
    }

    public static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + 3_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= end)
                throw new AssertionError("Expected observation was not recorded");
            Thread.sleep(5);
        }
    }

    @Override
    public void close() throws Exception {
        try {
            tomcat.stop();
        } finally {
            try {
                tomcat.destroy();
            } finally {
                if (registry != null)
                    registry.close();
            }
            try (Stream<Path> files = Files.walk(directory)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.delete(file);
            }
        }
    }
}
