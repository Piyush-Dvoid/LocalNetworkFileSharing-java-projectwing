package com.fileshare.contracts.util;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Objects;
import java.util.logging.ConsoleHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Provides consistently configured loggers for application classes.
 */
public final class AppLog {

    private static final DateTimeFormatter TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT);

    private static final Formatter FORMATTER = new Formatter() {
        @Override
        public String format(LogRecord record) {
            String timestamp = Instant.ofEpochMilli(record.getMillis())
                    .atZone(ZoneId.systemDefault())
                    .format(TIMESTAMP_FORMAT);

            long threadId = record.getLongThreadID();

            StringBuilder output = new StringBuilder()
                    .append(timestamp)
                    .append(" [")
                    .append(record.getLevel().getName())
                    .append("] [")
                    .append("thread-").append(threadId)
                    .append("] ")
                    .append(formatMessage(record))
                    .append(System.lineSeparator());

            if (record.getThrown() != null) {
                StringWriter stackTrace = new StringWriter();
                record.getThrown().printStackTrace(new PrintWriter(stackTrace));
                output.append(stackTrace);
            }

            return output.toString();
        }
    };

    private AppLog() {
    }

    /**
     * Returns a configured logger associated with the given class.
     *
     * @param owner class requesting the logger
     * @return configured logger
     */
    public static Logger get(Class<?> owner) {
        Objects.requireNonNull(owner, "Owner class must not be null.");

        Logger logger = Logger.getLogger(owner.getName());

        synchronized (logger) {
            logger.setUseParentHandlers(false);
            logger.setLevel(Level.ALL);

            boolean consoleHandlerPresent = false;

            for (Handler handler : logger.getHandlers()) {
                if (handler instanceof ConsoleHandler) {
                    handler.setFormatter(FORMATTER);
                    handler.setLevel(Level.ALL);
                    consoleHandlerPresent = true;
                }
            }

            if (!consoleHandlerPresent) {
                ConsoleHandler handler = new ConsoleHandler();
                handler.setFormatter(FORMATTER);
                handler.setLevel(Level.ALL);
                logger.addHandler(handler);
            }
        }

        return logger;
    }
}