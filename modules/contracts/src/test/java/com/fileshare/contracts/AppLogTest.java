package com.fileshare.contracts;

import com.fileshare.contracts.util.AppLog;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class AppLogTest {

    @Test
    void loggerUsesOwnerClassName() {
        assertEquals(AppLogTest.class.getName(), AppLog.get(AppLogTest.class).getName());
    }

    @Test
    void rejectsNullOwner() {
        assertThrows(NullPointerException.class, () -> AppLog.get(null));
    }

    @Test
    void formatsConsoleOutputWithContextAndException() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        PrintStream capture = new PrintStream(output, true, StandardCharsets.UTF_8);
        Logger logger = Logger.getLogger(AppLogTest.class.getName());

        Level originalLevel = logger.getLevel();
        boolean originalUseParentHandlers = logger.getUseParentHandlers();
        Handler[] originalHandlers = logger.getHandlers();

        try {
            for (Handler handler : originalHandlers) {
                logger.removeHandler(handler);
            }

            System.setErr(capture);
            logger = AppLog.get(AppLogTest.class);

            Exception cause = new IllegalStateException("root cause");
            Exception failure = new RuntimeException("test failure", cause);
            logger.log(Level.SEVERE, "sample operation", failure);

            for (Handler handler : logger.getHandlers()) {
                handler.flush();
            }

            String logged = output.toString(StandardCharsets.UTF_8);

            assertTrue(logged.matches("(?s).*\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}.*"));
            assertTrue(logged.contains("[SEVERE]"));
            assertTrue(logged.matches("(?s).*\\[thread-\\d+\\].*"));
            assertTrue(logged.contains("sample operation"));
            assertTrue(logged.contains("test failure"));
            assertTrue(logged.contains("Caused by:"));
            assertTrue(logged.contains("root cause"));
        } finally {
            for (Handler handler : logger.getHandlers()) {
                logger.removeHandler(handler);
                handler.close();
            }

            for (Handler handler : originalHandlers) {
                logger.addHandler(handler);
            }

            logger.setLevel(originalLevel);
            logger.setUseParentHandlers(originalUseParentHandlers);
            System.setErr(originalErr);
            capture.close();
        }
    }
}