package com.fileshare.ui.fx;

import com.fileshare.contracts.model.FileMetadata;
import com.fileshare.contracts.model.TransferDirection;
import com.fileshare.contracts.model.TransferSession;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MainControllerTest {
    @Test
    void identifiesSingleAdapterAndAvoidsGuessingBetweenRoutes() {
        assertEquals("IPv4  Unavailable", MainController.addressLabel(List.of()));
        String wifi = "192.168.1.10 (wifi)";
        assertEquals("IPv4  " + wifi, MainController.addressLabel(List.of(wifi)));
        assertEquals("IPv4  2 addresses · Hover for details",
                MainController.addressLabel(List.of("10.0.0.1 (vpn)", wifi)));
    }

    @Test
    void showsProgressEvenWithoutPeerDetails() {
        var file = new FileMetadata("id", "demo.txt", 200, "0".repeat(64));
        var session = new TransferSession(file, null, TransferDirection.DOWNLOAD);
        session.progress().add(50);
        String row = MainController.transferSummary(session);
        assertTrue(row.contains("demo.txt"));
        assertTrue(row.contains("DOWNLOAD"));
        assertTrue(row.contains("Unknown device"));
        assertTrue(row.contains("25%"));
    }
}
