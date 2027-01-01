
package com.fileshare.ui.fx;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.stage.Stage;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * JavaFX entry point.
 * Builds the main window using the supplied UiServices.
 */
public class FileShareFxApp extends Application {

    @Override
    public void start(Stage stage) {
        Platform.setImplicitExit(true);

        Throwable startupError = FxLauncher.startupError();

        if (startupError != null) {
            try {
                Alert alert = new Alert(Alert.AlertType.ERROR);

                alert.setTitle("Startup failed");
                alert.setHeaderText(
                    "Local Network File Sharing could not start"
                );
                alert.setContentText(startupMessage(startupError));

                alert.showAndWait();
            } finally {
                Platform.exit();
            }

            return;
        }

        MainController main =
            new MainController(FxLauncher.services());

        stage.setTitle("Local Network File Sharing");
        stage.setScene(new Scene(main.createView(), 900, 600));
        stage.show();
    }
    
    static String startupMessage(Throwable error) {
        Set<Throwable> visited = Collections.newSetFromMap(
            new IdentityHashMap<>()
        );

        Throwable cause = error;
        visited.add(cause);

        String message = error.getMessage();

        while (cause.getCause() != null
                && visited.add(cause.getCause())) {

            cause = cause.getCause();

            String detail = cause.getMessage();

            if (detail != null && !detail.isBlank()) {
                if (message == null || message.isBlank()) {
                    message = detail;
                } else if (!message.contains(detail)) {
                    message += "\n" + detail;
                }
            }
        }

        return message == null || message.isBlank()
            ? cause.getClass().getSimpleName()
            : message;
    }
}
