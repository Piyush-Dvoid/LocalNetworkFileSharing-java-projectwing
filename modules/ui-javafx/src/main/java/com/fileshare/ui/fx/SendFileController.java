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
import java.util.List;
import java.util.Set;

/** Starts uploads on JavaFX workers and processes a selected batch sequentially. */
final class SendFileController {
    private final UiServices services;
    private final Runnable refresh;
    private final Label feedback = new Label();
    private final PendingUploads pending = new PendingUploads();
    private final UploadQueue queue = new UploadQueue();
    private Window owner;
    private boolean stopped;
    private boolean queueActive;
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
            showError("The transfer could not be started", preparation.getException().getMessage());
            startNext();
        });
        services.transfers().addListener(listener);
    }

    static boolean online(Peer peer) {
        return peer != null && peer.status() == PeerStatus.ONLINE;
    }

    Button button(ReadOnlyObjectProperty<Peer> selection) {
        Button button = new Button("Send file...");
        button.disableProperty().bind(Bindings.createBooleanBinding(
                () -> !online(selection.get()) || preparation.isRunning() || queueActive,
                selection, preparation.runningProperty()));
        button.setOnAction(event -> {
            Peer peer = selection.get();
            if (stopped || !online(peer) || queueActive) return;
            Window window = button.getScene().getWindow();
            FileChooser chooser = new FileChooser();
            chooser.setTitle("Send files to " + peer.deviceName());
            List<File> chosen = chooser.showOpenMultipleDialog(window);
            if (chosen != null && !chosen.isEmpty()) {
                List<Path> paths = chosen.stream().map(File::toPath).toList();
                sendFiles(peer, paths, window);
            }
        });
        return button;
    }

    void send(Peer peer, Path path, Window window) {
        if (path == null) return;
        sendFiles(peer, List.of(path), window);
    }

    void sendFiles(Peer peer, List<Path> paths, Window window) {
        if (stopped || queueActive || preparation.isRunning() || !online(peer)
                || paths == null || paths.isEmpty()) return;

        queue.clear();
        queue.addAll(paths);
        if (queue.isEmpty()) return;

        owner = window;
        selected = peer;
        queueActive = true;
        startNext();
    }

    private void startNext() {
        if (stopped || preparation.isRunning()) return;

        file = queue.pollNext();
        if (file == null) {
            queueActive = false;
            feedback.setText("Queue finished");
            return;
        }

        feedback.setText("Preparing... | " + file.getFileName()
                + " | " + selected.deviceName() + " | " + queue.size() + " remaining");
        preparation.restart();
    }

    Label feedback() { return feedback; }

    void snapshotDisplayed() {
        if (!preparation.isRunning() && !queueActive) feedback.setText("");
    }

    private void finished(TransferSession session) {
        if (stopped || !pending.consume(session)) return;
        refresh.run();
        if (session.status() == TransferStatus.FAILED || session.status() == TransferStatus.REJECTED) {
            showError("Could not send " + session.file().fileName(), session.message().orElse(null));
        }
        startNext();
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
        queue.clear();
        queueActive = false;
        services.transfers().removeListener(listener);
        preparation.cancel();
    }

    // The send result and store listener may report the same terminal state.
    static final class PendingUploads {
        private final Set<String> ids = new HashSet<>();

        void track(TransferSession session) {
            ids.add(session.transferId());
        }

        boolean consume(TransferSession session) {
            return session.status().isTerminal() && ids.remove(session.transferId());
        }
    }
}
