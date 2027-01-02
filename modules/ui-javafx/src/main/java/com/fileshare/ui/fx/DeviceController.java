package com.fileshare.ui.fx;

import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.PeerStatus;
import com.fileshare.contracts.port.PeerDirectory;
import com.fileshare.contracts.port.PeerDirectoryListener;
import javafx.application.Platform;
import javafx.collections.ObservableList;
import javafx.concurrent.Service;
import javafx.concurrent.Task;
import javafx.css.PseudoClass;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

/** Displays directory changes on the JavaFX thread and keeps selection by peer ID. */
final class DeviceController {
    private static final PseudoClass OFFLINE = PseudoClass.getPseudoClass("offline");
    private final PeerDirectory directory;
    private final int defaultPort;
    private final ListView<Peer> list = new ListView<>();
    private final AtomicBoolean refreshQueued = new AtomicBoolean();
    private final PeerDirectoryListener listener = event -> queueRefresh();
    private boolean stopped;
    private boolean dirty;
    private Service<List<Peer>> loading;
    private Service<Void> adding;

    DeviceController(PeerDirectory directory, int defaultPort) {
        this.directory = Objects.requireNonNull(directory);
        this.defaultPort = defaultPort;
    }

    VBox createView() {
        list.getStyleClass().addAll("dashboard-list", "peer-list");
        list.setPlaceholder(new Label("No devices discovered yet"));
        list.setCellFactory(view -> new ListCell<>() {
            @Override protected void updateItem(Peer peer, boolean empty) {
                super.updateItem(peer, empty);
                boolean present = !empty && peer != null;
                pseudoClassStateChanged(OFFLINE, present && peer.status() == PeerStatus.OFFLINE);
                setText(present ? peer.deviceName() + "   ·   " + peer.address().getHostAddress()
                        + "   ·   Port " + peer.tcpPort() + "   ·   " + peer.status() : null);
            }
        });
        Button add = new Button("Add peer manually");
        add.setOnAction(event -> showManualDialog(add));
        VBox content = new VBox(10, list, add);
        VBox.setVgrow(list, Priority.ALWAYS);
        directory.addListener(listener);
        queueRefresh();
        return content;
    }

    // Only the queue flag is shared with discovery threads. Other state belongs to JavaFX.
    private void queueRefresh() {
        if (!refreshQueued.compareAndSet(false, true)) return;
        Platform.runLater(() -> {
            refreshQueued.set(false);
            if (stopped) return;
            if (loading != null) {
                dirty = true;
                return;
            }
            loading = worker(() -> List.copyOf(directory.snapshot()));
            loading.setOnSucceeded(event -> finishRefresh(loading.getValue()));
            loading.setOnFailed(event -> finishRefresh(null));
            loading.start();
        });
    }

    // Use the same JavaFX-managed worker lifecycle as the dashboard.
    private static <T> Service<T> worker(Callable<T> operation) {
        return new Service<>() {
            @Override protected Task<T> createTask() {
                return new Task<>() {
                    @Override protected T call() throws Exception {
                        return operation.call();
                    }
                };
            }
        };
    }

    private void finishRefresh(List<Peer> current) {
        loading = null;
        if (stopped) return;
        if (current == null) {
            list.setPlaceholder(new Label("Could not load devices"));
        } else {
            list.setPlaceholder(new Label("No devices discovered yet"));
            Peer selected = list.getSelectionModel().getSelectedItem();
            int index = reconcile(list.getItems(), current, selected);
            if (index < 0) list.getSelectionModel().clearSelection();
            else list.getSelectionModel().clearAndSelect(index);
        }
        if (dirty) {
            dirty = false;
            queueRefresh();
        }
    }

    static int reconcile(ObservableList<Peer> items, List<Peer> current, Peer selected) {
        if (!sameDisplay(items, current)) items.setAll(current);
        if (selected != null) {
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).peerId().equals(selected.peerId())) return i;
            }
        }
        return -1;
    }

    private static boolean sameDisplay(List<Peer> left, List<Peer> right) {
        if (left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) {
            Peer a = left.get(i), b = right.get(i);
            if (!a.withLastSeen(b.lastSeen()).equals(b)) return false;
        }
        return true;
    }

    private void showManualDialog(Button owner) {
        Dialog<Void> dialog = new Dialog<>();
        dialog.initOwner(owner.getScene().getWindow());
        dialog.setTitle("Add peer manually");
        dialog.setHeaderText("Enter the device IP address and TCP port");
        TextField address = new TextField();
        address.setPromptText("192.168.1.20");
        TextField port = new TextField(Integer.toString(defaultPort));
        TextField name = new TextField();
        name.setPromptText("Optional");
        Label error = new Label();
        error.setWrapText(true);
        error.getStyleClass().add("peer-error");
        GridPane form = new GridPane();
        form.setHgap(10);
        form.setVgap(8);
        form.setPadding(new Insets(12, 0, 0, 0));
        form.addRow(0, new Label("IP address"), address);
        form.addRow(1, new Label("TCP port"), port);
        form.addRow(2, new Label("Device name"), name);
        form.add(error, 1, 3);
        dialog.getDialogPane().setContent(form);
        ButtonType addType = new ButtonType("Add", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(addType, ButtonType.CANCEL);
        Button submit = (Button) dialog.getDialogPane().lookupButton(addType);
        submit.addEventFilter(ActionEvent.ACTION, event -> {
            event.consume();
            if (adding != null || stopped) return;
            String host = address.getText().trim();
            String number = port.getText().trim();
            String display = name.getText().trim();
            error.setText("");
            submit.setDisable(true);
            form.setDisable(true);
            adding = worker(() -> {
                Peer peer = manualPeer(host, number, display, directory.snapshot());
                if (!Thread.currentThread().isInterrupted()) directory.upsert(peer);
                return null;
            });
            adding.setOnSucceeded(done -> {
                adding = null;
                dialog.close();
            });
            adding.setOnFailed(done -> {
                Throwable failure = adding.getException();
                adding = null;
                submit.setDisable(false);
                form.setDisable(false);
                error.setText(failure instanceof IllegalArgumentException
                        ? failure.getMessage() : "Could not add device. Try again.");
            });
            adding.start();
        });
        dialog.setOnHidden(event -> {
            if (adding != null) {
                adding.cancel();
                adding = null;
            }
        });
        dialog.showAndWait();
    }

    static Peer manualPeer(String host, String port, String name, List<Peer> existing) {
        if (!port.matches("[0-9]{1,5}")) {
            throw new IllegalArgumentException("Enter a TCP port between 1 and 65535.");
        }
        Peer peer = Peer.manual(host, Integer.parseInt(port), name.isBlank() ? host : name);
        if (existing.stream().anyMatch(p -> p.address().equals(peer.address()) && p.tcpPort() == peer.tcpPort())) {
            throw new IllegalArgumentException("This address and port are already in the list.");
        }
        return peer;
    }

    void stop() {
        stopped = true;
        directory.removeListener(listener);
        if (loading != null) loading.cancel();
        if (adding != null) adding.cancel();
    }

    javafx.beans.property.ReadOnlyObjectProperty<Peer> selection() {
        return list.getSelectionModel().selectedItemProperty();
    }

    int count() { return list.getItems().size(); }
}
