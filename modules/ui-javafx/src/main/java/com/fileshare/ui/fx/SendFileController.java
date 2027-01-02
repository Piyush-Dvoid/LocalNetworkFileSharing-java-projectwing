package com.fileshare.ui.fx;

import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import com.fileshare.contracts.model.TransferStatus;
import com.fileshare.contracts.port.TransferListener;
import com.fileshare.contracts.port.UiServices;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.concurrent.Service;
import javafx.concurrent.Task;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.stage.FileChooser;
import javafx.stage.Window;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/** Start sends on a JavaFX worker. The engine owns the resulting upload. */
final class SendFileController {
    private final UiServices services;
    private final Runnable refresh;
    private final Label feedback = new Label();
    private final PendingUploads pending = new PendingUploads();
    private Window owner;
    private boolean stopped;
    private Peer selected;
    private Path file;

    private final Service<TransferSession> preparation = new Service<>() {
        @Override protected Task<TransferSession> createTask() {
            Peer peer = selected;
            Path path = file;
            return new Task<>() {
                @Override protected TransferSession call() throws IOException {
                    Peer current = services.peers().find(peer.peerId())
                            .orElseThrow(() -> new IOException("The selected device is no longer available."));
                    if (!online(current)) throw new IOException("The selected device is offline.");
                    if (isCancelled()) return null;
                    return services.engine().send(current, path);
                }
            };
        }
    };

    private final TransferListener listener = session -> {
        if (session.direction() == TransferDirection.UPLOAD && session.status().isTerminal()) {
            Platform.runLater(() -> finished(session));
        }
    };

    SendFileController(UiServices services, Runnable refresh) {
        this.services = services;
        this.refresh = refresh;
        feedback.setMaxWidth(Double.MAX_VALUE);
        feedback.visibleProperty().bind(feedback.textProperty().isNotEmpty());
        feedback.managedProperty().bind(feedback.visibleProperty());
        preparation.setOnSucceeded(event -> {
            if (stopped) return;
            TransferSession session = preparation.getValue();
            pending.track(session);
            feedback.setText(MainController.transferSummary(session));
            if (session.status().isTerminal()) finished(session);
            else refresh.run();
        });
        preparation.setOnFailed(event -> {
            if (stopped) return;
            feedback.setText("");
            showError("The transfer could not be started", preparation.getException().getMessage());
        });
        services.transfers().addListener(listener);
    }

    static boolean online(Peer peer) {
        return peer != null && peer.status() == PeerStatus.ONLINE;
    }

    Button button(ReadOnlyObjectProperty<Peer> selection) {
        Button button = new Button("Send file...");
        button.disableProperty().bind(Bindings.createBooleanBinding(
                () -> !online(selection.get()) || preparation.isRunning(), selection, preparation.runningProperty()));
        button.setOnAction(event -> {
            Peer peer = selection.get();
            if (stopped || !online(peer)) return;
            Window window = button.getScene().getWindow();
            FileChooser chooser = new FileChooser();
            chooser.setTitle("Send file to " + peer.deviceName());
            File chosen = chooser.showOpenDialog(window);
            if (chosen != null) send(peer, chosen.toPath(), window);
        });
        return button;
    }

    void send(Peer peer, Path path, Window window) {
        if (stopped || preparation.isRunning() || !online(peer)) return;
        owner = window;
        selected = peer;
        file = path;
        feedback.setText("Preparing...   ·   " + path.getFileName() + "   ·   " + peer.deviceName());
        preparation.restart();
    }

    Label feedback() { return feedback; }

    void snapshotDisplayed() {
        if (!preparation.isRunning()) feedback.setText("");
    }

    private void finished(TransferSession session) {
        if (stopped || !pending.consume(session)) return;
        refresh.run();
        if (session.status() == TransferStatus.FAILED || session.status() == TransferStatus.REJECTED) {
            showError("Could not send " + session.file().fileName(), session.message().orElse(null));
        }
    }

    private void showError(String heading, String message) {
        if (owner == null || !owner.isShowing()) return;
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.initOwner(owner);
        alert.setTitle("Could not send file");
        alert.setHeaderText(heading);
        alert.setContentText(message == null || message.isBlank()
                ? "Please check the file and device, then try again." : message);
        alert.show();
    }

    void stop() {
        stopped = true;
        services.transfers().removeListener(listener);
        preparation.cancel();
    }

    // Both send() and the store can report the same terminal state. Consume each ID once on the FX thread.
    static final class PendingUploads {
        private final Set<String> ids = new HashSet<>();
        void track(TransferSession session) { ids.add(session.transferId()); }
        boolean consume(TransferSession session) {
            return session.status().isTerminal() && ids.remove(session.transferId());
        }
    }
}
