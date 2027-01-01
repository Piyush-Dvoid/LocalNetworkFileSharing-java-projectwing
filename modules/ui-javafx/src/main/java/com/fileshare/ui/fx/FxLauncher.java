
package com.fileshare.ui.fx;

import com.fileshare.contracts.port.UiServices;
import javafx.application.Application;

import java.util.Objects;

/**
 * Starts the JavaFX UI with the given services.
 * JavaFX instantiates the Application class itself.
 */
public final class FxLauncher {

    private static volatile UiServices services;
    private static volatile Throwable startupError;

    private FxLauncher() {}

    /**
     * Blocks until the window is closed.
     */
    public static void launch(
            UiServices uiServices,
            String... args) {

        services = Objects.requireNonNull(uiServices);
        startupError = null;

        try {
            Application.launch(FileShareFxApp.class, args);
        } finally {
            services = null;
            startupError = null;
        }
    }

    public static void showStartupError(Throwable error) {
        services = null;
        startupError = Objects.requireNonNull(error);

        try {
            Application.launch(FileShareFxApp.class);
        } finally {
            services = null;
            startupError = null;
        }
    }

    static UiServices services() {
        return services;
    }

    static Throwable startupError() {
        return startupError;
    }
}
