
package com.fileshare.app;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

class GuiStartupLifecycleTest {

    @Test
    void missingContextDoesNotPreventErrorHandling() {
        IOException startupFailure =
            new IOException("Context creation failed");

        assertDoesNotThrow(() ->
            Main.closeAfterStartupFailure(null, startupFailure)
        );

        assertEquals(0, startupFailure.getSuppressed().length);
    }

    @Test
    void contextIsClosedAfterStartupFailure() {
        AtomicBoolean closed = new AtomicBoolean(false);

        AutoCloseable context = () -> closed.set(true);

        IOException startupFailure =
            new IOException("Port already in use");

        Main.closeAfterStartupFailure(context, startupFailure);

        assertTrue(closed.get());
    }

    @Test
    void cleanupFailureDoesNotReplaceStartupFailure() {
        IOException startupFailure =
            new IOException("Port already in use");

        IOException cleanupFailure =
            new IOException("Cleanup failed");

        AutoCloseable context = () -> {
            throw cleanupFailure;
        };

        Main.closeAfterStartupFailure(context, startupFailure);

        assertEquals("Port already in use",
            startupFailure.getMessage());

        assertEquals(1, startupFailure.getSuppressed().length);

        assertSame(cleanupFailure,
            startupFailure.getSuppressed()[0]);
    }

    @Test
    void shutdownContinuesAfterAServiceFails() {
        List<String> stopped = new ArrayList<>();

        RuntimeException engineFailure =
            new IllegalStateException("Engine stop failed");

        RuntimeException transportFailure =
            new IllegalStateException("Transport stop failed");

        RuntimeException failure =
            AppContext.attemptShutdown(() -> {
                stopped.add("engine");
                throw engineFailure;
            }, null);

        failure = AppContext.attemptShutdown(
            () -> stopped.add("discovery"), failure
        );

        failure = AppContext.attemptShutdown(() -> {
            stopped.add("transport");
            throw transportFailure;
        }, failure);

        failure = AppContext.attemptShutdown(
            () -> stopped.add("executor"), failure
        );

        assertEquals(
            List.of("engine", "discovery", "transport", "executor"),
            stopped
        );

        assertSame(engineFailure, failure);
        assertEquals(1, failure.getSuppressed().length);
        assertSame(transportFailure, failure.getSuppressed()[0]);
    }

    @Test
    void mockContextCanStartAndStopTenTimes() {
        Properties options = new Properties();

        options.setProperty("backend.discovery", "mock");
        options.setProperty("backend.transport", "loopback");
        options.setProperty("backend.files", "stub");
        options.setProperty("backend.engine", "simulated");
        options.setProperty("simulated.step_ms", "0");

        for (int attempt = 0; attempt < 10; attempt++) {
            assertDoesNotThrow(() -> {
                try (AppContext context =
                         PipelineFactory.create(options)) {
                    context.start();
                }
            });
        }
    }
}
