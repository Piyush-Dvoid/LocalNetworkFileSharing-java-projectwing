package com.fileshare.ui.fx;

import com.fileshare.contracts.port.UiServices;
import com.fileshare.contracts.model.Peer;
import com.fileshare.contracts.model.TransferSession;
import javafx.concurrent.ScheduledService;
import javafx.concurrent.Task;
import javafx.scene.control.Tooltip;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.scene.Parent;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.SplitPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.Duration;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;

/**
 * Coordinates the main dashboard.
 * RULES: no network or disk work on the JavaFX thread; update the UI from workers only through Platform.runLater or
 * JavaFX properties; use ONLY the {@link UiServices} (never another module's classes).
 */
public class MainController {

    private final UiServices services;
    private final DeviceController devices;
    private final SendFileController sender;
    private final ObservableList<String> transfers = FXCollections.observableArrayList();
    private final Label status = new Label();
    private final Label address = new Label("IPv4  Checking…");
    private final Tooltip interfaces = new Tooltip();
    private final ScheduledService<Snapshot> refresh = new ScheduledService<>() {
        @Override
        protected Task<Snapshot> createTask() {
            return new Task<>() {
                @Override
                protected Snapshot call() {
                    return snapshot(services);
                }
            };
        }
    };

    public MainController(UiServices services) {
        this.services = services;
        sender = new SendFileController(services, refresh::restart);
        devices = new DeviceController(services.peers(), services.config().tcpPort());
    }

    public Parent createView() {
        BorderPane dashboard = new BorderPane();
        dashboard.getStyleClass().add("dashboard");
        dashboard.setPadding(new Insets(20));
        dashboard.setTop(createHeader());
        dashboard.setCenter(createContent());
        dashboard.setBottom(createStatusBar());

        status.setText("Refreshing…");
        refresh.setPeriod(Duration.seconds(1));
        refresh.setRestartOnFailure(true);
        refresh.setMaximumCumulativePeriod(Duration.seconds(10));
        refresh.setOnSucceeded(event -> display(refresh.getValue()));
        refresh.setOnFailed(event -> status.setText("Refresh failed · Retrying…"));
        refresh.start();
        return dashboard;
    }

    public void stop() {
        refresh.setOnSucceeded(null);
        refresh.setOnFailed(null);
        refresh.cancel();
        sender.stop();
        devices.stop();
    }

    private void display(Snapshot snapshot) {
        sender.snapshotDisplayed();
        if (!transfers.equals(snapshot.transfers())) transfers.setAll(snapshot.transfers());
        address.setText(addressLabel(snapshot.addresses()));
        interfaces.setText(String.join("\n", snapshot.addresses()));
        address.setTooltip(snapshot.addresses().isEmpty() ? null : interfaces);
        status.setText(devices.count() + " devices   ·   " + transfers.size() + " active transfers");
    }

    private Parent createHeader() {
        Label title = new Label("Local Network File Sharing");
        title.getStyleClass().add("app-title");

        Label device = new Label(services.config().deviceName());
        device.getStyleClass().add("device-name");
        device.setTooltip(new Tooltip(device.getText()));
        Label ports = new Label("UDP  " + services.config().discoveryPort()
                + "     TCP  " + services.config().tcpPort());
        address.getStyleClass().add("device-detail");
        ports.getStyleClass().add("device-detail");

        VBox details = new VBox(4, device, address, ports);
        details.setMaxWidth(320);
        details.getStyleClass().add("device-details");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox header = new HBox(20, title, spacer, details);
        header.getStyleClass().add("dashboard-header");
        BorderPane.setMargin(header, new Insets(0, 0, 18, 0));
        return header;
    }

    private Parent createContent() {
        ListView<String> transferList = new ListView<>(transfers);
        transferList.getStyleClass().add("dashboard-list");
        transferList.setPlaceholder(new Label("No active transfers"));

        VBox peerPanel = createPanel("Devices", devices.createView());
        VBox transferPanel = createPanel("Active transfers", transferList);
        peerPanel.getChildren().add(sender.button(devices.selection()));
        transferPanel.getChildren().add(1, sender.feedback());
        SplitPane content = new SplitPane(peerPanel, transferPanel);
        content.setOrientation(Orientation.HORIZONTAL);
        content.setDividerPositions(0.48);
        content.getStyleClass().add("dashboard-content");
        BorderPane.setMargin(content, new Insets(0, 0, 16, 0));
        return content;
    }

    private VBox createPanel(String title, Region list) {
        Label heading = new Label(title);
        heading.getStyleClass().add("section-title");

        VBox panel = new VBox(10, heading, list);
        panel.setMinWidth(220);
        panel.getStyleClass().add("dashboard-panel");
        VBox.setVgrow(list, Priority.ALWAYS);
        return panel;
    }

    private HBox createStatusBar() {
        status.getStyleClass().add("status-text");
        HBox bar = new HBox(status);
        bar.getStyleClass().add("status-bar");
        return bar;
    }

    record Snapshot(List<String> transfers, List<String> addresses) {}

    static Snapshot snapshot(UiServices services) {
        List<String> active = services.transfers().active().stream()
                .map(MainController::transferSummary).toList();
        return new Snapshot(active, localAddresses());
    }

    // The contracts expose no selected route. Identify adapters without guessing which one is in use.
    private static List<String> localAddresses() {
        List<String> addresses = new ArrayList<>();
        try {
            for (NetworkInterface adapter : NetworkInterface.networkInterfaces().toList()) {
                if (!adapter.isUp() || adapter.isLoopback() || adapter.isPointToPoint()
                        || adapter.isVirtual()) continue;
                adapter.inetAddresses()
                        .filter(ip -> ip instanceof Inet4Address && !ip.isLoopbackAddress()
                                && !ip.isLinkLocalAddress() && !ip.isAnyLocalAddress())
                        .forEach(ip -> addresses.add(ip.getHostAddress() + " (" + adapter.getName() + ")"));
            }
        } catch (SocketException | SecurityException unavailable) {
            return List.of();
        }
        return List.copyOf(addresses);
    }

    static String addressLabel(List<String> addresses) {
        return switch (addresses.size()) {
            case 0 -> "IPv4  Unavailable";
            case 1 -> "IPv4  " + addresses.getFirst();
            default -> "IPv4  " + addresses.size() + " addresses · Hover for details";
        };
    }

    static String transferSummary(TransferSession transfer) {
        double percentage = transfer.progress().progressSnapshot().percentage();
        String peerName = transfer.peer().map(Peer::deviceName).orElse("Unknown device");
        return String.format("%s   ·   %s   ·   %s   ·   %s   ·   %.0f%%",
                transfer.file().fileName(), transfer.direction(), peerName, transfer.message().filter("Preparing/Hashing"::equals)
                        .orElse(transfer.status().name()), percentage);
    }
}
